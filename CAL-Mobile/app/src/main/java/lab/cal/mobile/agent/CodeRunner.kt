package lab.cal.mobile.agent

import android.content.Context
import androidx.javascriptengine.IsolateStartupParameters
import androidx.javascriptengine.JavaScriptSandbox
import androidx.javascriptengine.MemoryLimitExceededException
import androidx.javascriptengine.SandboxDeadException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Executa o código que o modelo escreveu. Só JavaScript nesta versão. */
interface CodeRunner {
    val description: String
    suspend fun runJavaScript(code: String, timeoutMs: Long = 5_000): RunResult
}

/**
 * Executa em androidx.javascriptengine.JavaScriptSandbox: motor V8 num processo isolado, sem rede,
 * sem arquivos, sem DOM e sem acesso ao app, com limite de memória (quando o aparelho suporta) e
 * tempo limite. Exige um Android System WebView recente.
 */
class SandboxCodeRunner(context: Context) : CodeRunner {
    private val appContext = context.applicationContext
    private val mutex = Mutex()
    private var sandbox: JavaScriptSandbox? = null

    override val description = "JavaScriptSandbox do Android (V8 em processo isolado, sem rede e sem arquivos)"

    override suspend fun runJavaScript(code: String, timeoutMs: Long): RunResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!JavaScriptSandbox.isSupported()) {
                return@withLock RunResult.unavailable("este aparelho não oferece a sandbox de JavaScript (atualize o Android System WebView)")
            }
            val sb = try {
                sandbox ?: JavaScriptSandbox.createConnectedInstanceAsync(appContext).get(15, TimeUnit.SECONDS).also { sandbox = it }
            } catch (t: Throwable) {
                return@withLock RunResult.unavailable("não foi possível iniciar a sandbox: ${t.cause?.message ?: t.message}")
            }
            val params = IsolateStartupParameters()
            if (sb.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE)) params.maxHeapSizeBytes = 64L shl 20
            val isolate = try { sb.createIsolate(params) } catch (t: Throwable) {
                sandbox = null
                runCatching { sb.close() }
                return@withLock RunResult.unavailable("a sandbox não criou o ambiente de execução: ${t.message}")
            }
            val t0 = System.nanoTime()
            fun elapsed() = (System.nanoTime() - t0) / 1_000_000
            try {
                val json = isolate.evaluateJavaScriptAsync(JsHarness.wrap(code)).get(timeoutMs, TimeUnit.MILLISECONDS)
                JsHarness.parse(json, elapsed())
            } catch (e: TimeoutException) {
                // laço infinito: encerra a execução (ou o processo da sandbox, se o aparelho não sabe encerrar só o isolate)
                runCatching { isolate.close() }          // com ISOLATE_TERMINATION, encerra a execução presa
                if (!sb.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_TERMINATION)) {
                    runCatching { sb.close() }           // sem isso, fecha a sandbox inteira (o processo isolado é encerrado)
                    sandbox = null
                }
                RunResult(timedOut = true, durationMs = elapsed(),
                    error = "tempo esgotado (${timeoutMs / 1000} s): provável laço infinito ou recursão sem fim")
            } catch (e: ExecutionException) {
                when (val c = e.cause) {
                    is MemoryLimitExceededException -> RunResult(error = "memória da sandbox excedida (limite de 64 MB)", durationMs = elapsed())
                    is SandboxDeadException -> { sandbox = null; RunResult(error = "a sandbox foi encerrada durante a execução", durationMs = elapsed()) }
                    else -> RunResult(error = c?.message ?: e.message ?: "falha na execução", durationMs = elapsed())
                }
            } finally {
                runCatching { isolate.close() }
            }
        }
    }
}

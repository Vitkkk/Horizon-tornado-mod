package lab.cal.mobile

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import lab.cal.mobile.agent.CodeRunner
import lab.cal.mobile.agent.JsHarness
import lab.cal.mobile.agent.RunResult
import lab.cal.mobile.inference.BackendState
import lab.cal.mobile.inference.CALModelBackend
import lab.cal.mobile.inference.ChatTurn
import lab.cal.mobile.inference.GenerationEvent
import lab.cal.mobile.inference.GenerationRequest
import lab.cal.mobile.inference.GenerationStats
import lab.cal.mobile.inference.LoadConfig
import lab.cal.mobile.inference.ModelCapabilities
import lab.cal.mobile.inference.StopReason
import lab.cal.mobile.inference.toPlainText
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Executa o MESMO programa do JsHarness (usado pela JavaScriptSandbox no aparelho) com o Node do
 * host. Serve para testar de verdade o código que o modelo escreve, na JVM.
 */
class NodeCodeRunner(private val node: String = System.getenv("NODE_BIN") ?: "node") : CodeRunner {
    override val description = "Node.js do host (testes)"

    override suspend fun runJavaScript(code: String, timeoutMs: Long): RunResult = withContext(Dispatchers.IO) {
        val script = File.createTempFile("cal-agent", ".js").apply { writeText("process.stdout.write(" + JsHarness.wrap(code) + ");") }
        val out = File.createTempFile("cal-agent", ".out")
        val err = File.createTempFile("cal-agent", ".err")
        val t0 = System.nanoTime()
        try {
            val p = ProcessBuilder(node, "--max-old-space-size=64", script.absolutePath).redirectOutput(out).redirectError(err).start()
            val finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            val ms = (System.nanoTime() - t0) / 1_000_000
            if (!finished) {
                p.destroyForcibly()
                return@withContext RunResult(timedOut = true, durationMs = ms,
                    error = "tempo esgotado (${timeoutMs / 1000} s): provável laço infinito ou recursão sem fim")
            }
            if (p.exitValue() != 0) RunResult(error = err.readText().lines().firstOrNull { it.isNotBlank() } ?: "node saiu com código ${p.exitValue()}", durationMs = ms)
            else JsHarness.parse(out.readText(), ms)
        } finally {
            script.delete(); out.delete(); err.delete()
        }
    }

    companion object {
        fun available(): Boolean = runCatching {
            ProcessBuilder(System.getenv("NODE_BIN") ?: "node", "--version").start().waitFor(10, TimeUnit.SECONDS)
        }.getOrDefault(false)
    }
}

/** Backend FALSO com respostas roteirizadas em sequência (só para testar a orquestração). */
class SequenceBackend(private val replies: List<String>) : CALModelBackend {
    val requests = mutableListOf<GenerationRequest>()
    override val state: StateFlow<BackendState> = MutableStateFlow(BackendState.Unloaded)
    override fun capabilities() = ModelCapabilities.TEXT_ONLY
    override suspend fun load(config: LoadConfig) {}
    override suspend fun unload() {}
    override suspend fun countTokens(text: String) = text.length / 4 + 1
    override suspend fun countPromptTokens(turns: List<ChatTurn>) = turns.sumOf { it.toPlainText(capabilities()).length / 4 + 4 }
    override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
        val reply = replies[minOf(requests.size, replies.lastIndex)]
        requests += request
        emit(GenerationEvent.PromptProcessed(50, 0, 5))
        val chunks = reply.chunked(7)
        chunks.forEach { emit(GenerationEvent.Token(it)) }
        emit(GenerationEvent.Finished(GenerationStats(50, 10, chunks.size, 7, 30, 100.0, 50 + chunks.size, 4096, StopReason.END_OF_TURN)))
    }
}

/** Servidor HTTP/1.1 mínimo (só para testes locais): rota por prefixo -> (content-type, corpo). */
class MiniHttpServer(private val routes: Map<String, (String) -> Pair<String, ByteArray>>) : AutoCloseable {
    private val socket = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
    val port: Int get() = socket.localPort

    init {
        Thread {
            while (!socket.isClosed) {
                val c = runCatching { socket.accept() }.getOrNull() ?: break
                Thread { runCatching { handle(c) } }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    private fun handle(c: java.net.Socket) = c.use {
        val input = java.io.BufferedReader(java.io.InputStreamReader(c.getInputStream(), Charsets.ISO_8859_1))
        val requestLine = input.readLine() ?: return@use
        var contentLength = 0
        while (true) {
            val line = input.readLine()
            if (line.isNullOrEmpty()) break
            if (line.startsWith("Content-Length:", ignoreCase = true)) contentLength = line.substringAfter(':').trim().toInt()
        }
        if (contentLength > 0) input.read(CharArray(contentLength))
        val path = requestLine.split(" ").getOrElse(1) { "/" }
        val route = routes.entries.firstOrNull { path.startsWith(it.key) }
        val (code, ct, body) = if (route != null) route.value(path).let { Triple(200, it.first, it.second) }
            else Triple(404, "text/plain", "não encontrado".toByteArray())
        val out = c.getOutputStream()
        out.write("HTTP/1.1 $code X\r\nContent-Type: $ct\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    override fun close() = socket.close()
}

package lab.cal.mobile

import kotlinx.coroutines.runBlocking
import lab.cal.mobile.agent.AgentEvent
import lab.cal.mobile.agent.AgentLoop
import lab.cal.mobile.agent.Verification
import lab.cal.mobile.inference.LlamaBackend
import lab.cal.mobile.inference.LlamaNative
import lab.cal.mobile.inference.LoadConfig
import lab.cal.mobile.inference.SamplingParams
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Modo agente com um modelo REAL (mesmo JNI/llama.cpp do app, compilado para o host) e execução
 * REAL do código no Node (mesmo arnês da sandbox do aparelho). O resultado depende do modelo: o
 * teste exige que o laço funcione (gerar -> executar -> devolver erros), não que o modelo acerte.
 */
class AgentRealModelHostTest {
    private val lib = System.getProperty("cal.host.jni").orEmpty()
    private val gguf = System.getProperty("cal.test.gguf").orEmpty().split(":").firstOrNull { it.isNotBlank() && File(it).isFile }

    @Test
    fun realModelWritesCodeThatIsExecutedAndChecked() = runBlocking {
        assumeTrue(lib.isNotBlank() && File(lib).isFile && gguf != null && NodeCodeRunner.available())
        LlamaNative.ensureLoaded("")
        val backend = LlamaBackend(nativeLibDir = "")
        backend.load(LoadConfig(gguf!!, contextSize = 4096, threads = 4))
        val tasks = listOf(
            "Escreva uma função ehPalindromo(texto) que diz se um texto é palíndromo, ignorando espaços e maiúsculas.",
            "Escreva uma função somaPares(lista) que devolve a soma dos números pares de uma lista.",
        )
        for (task in tasks) {
            val t0 = System.currentTimeMillis()
            val out = AgentLoop(backend, NodeCodeRunner()).run(task, SamplingParams(), maxAttempts = 3, stepMaxTokens = 700) { ev ->
                if (ev is AgentEvent.Phase) println("  · ${ev.text}")
            }
            println("TAREFA: $task")
            out.steps.forEach { s ->
                val r = s.result
                println("  tentativa ${s.attempt}: " + when {
                    r == null -> s.note
                    r.error != null -> "erro: ${r.error}"
                    else -> "${r.passed} passaram, ${r.failed} falharam, ${r.assertions} asserções" +
                        r.tests.filter { !it.ok }.joinToString("") { " | ${it.name}: ${it.error}" }
                })
            }
            println("  RESULTADO: ${out.verification} em ${(System.currentTimeMillis() - t0) / 1000} s")
            println("  RESPOSTA FINAL:\n" + out.finalText.prependIndent("    "))
            assertTrue(out.steps.isNotEmpty())
            assertTrue(out.verification in setOf(Verification.PASSED, Verification.FAILED, Verification.NO_TESTS, Verification.NO_CODE))
            assertTrue(out.steps.any { it.result != null } || out.verification == Verification.NO_CODE)
        }
        backend.unload()
    }
}

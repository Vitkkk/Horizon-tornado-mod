package lab.cal.mobile

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import lab.cal.mobile.inference.ChatTurn
import lab.cal.mobile.inference.GenerationEvent
import lab.cal.mobile.inference.GenerationRequest
import lab.cal.mobile.inference.LlamaBackend
import lab.cal.mobile.inference.LlamaNative
import lab.cal.mobile.inference.LoadConfig
import lab.cal.mobile.inference.Role
import lab.cal.mobile.inference.SamplingParams
import lab.cal.mobile.inference.StopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Inferência REAL com o mesmo código JNI do app (app/src/main/cpp/cal_llama.cpp) compilado para o
 * host Linux e o mesmo llama.cpp fixado. Executado quando:
 *   CAL_HOST_JNI = caminho da libcal_llama.so do host
 *   CAL_TEST_GGUF = um ou mais .gguf separados por ':' (o 1º deve ser um modelo de chat)
 */
class NativeInferenceHostTest {
    private val lib = System.getProperty("cal.host.jni").orEmpty()
    private val ggufs = System.getProperty("cal.test.gguf").orEmpty().split(":").filter { it.isNotBlank() && File(it).isFile }

    private fun ready() {
        assumeTrue("CAL_HOST_JNI/CAL_TEST_GGUF não definidos", lib.isNotBlank() && File(lib).isFile && ggufs.isNotEmpty())
        LlamaNative.ensureLoaded("")
    }

    @Test
    fun invalidGgufIsRejectedCleanly() {
        ready()
        val bad = File.createTempFile("invalido", ".gguf").apply { writeBytes(ByteArray(4096) { (it * 31).toByte() }) }
        assertEquals(0L, LlamaNative.loadModel(bad.absolutePath, true))
        val err = LlamaNative.lastError()
        println("GGUF inválido -> erro: $err")
        assertTrue(err.isNotBlank())
        assertEquals(0L, LlamaNative.loadModel("/caminho/inexistente.gguf", true))
        bad.delete()
    }

    @Test
    fun loadTokenizeFormatStreamCancelReuseUnload() = runBlocking {
        ready()
        val backend = LlamaBackend(nativeLibDir = "")
        val path = ggufs.first()
        backend.load(LoadConfig(path, contextSize = 2048, threads = 4))
        val info = backend.loadedInfo!!
        println("modelo: ${info.desc} arch=${info.architecture} params=${info.nParams} ctx=${info.contextSize} template=${info.hasChatTemplate} load=${info.loadMillis}ms")
        assertEquals("qwen3", info.architecture)
        assertTrue(info.hasChatTemplate)

        // tokenizador real
        val n = backend.countTokens("Olá, mundo! Qual é a capital da França?")
        println("tokens da frase: $n")
        assertTrue(n in 5..30)

        // template de chat do próprio GGUF com enable_thinking=false (formato de treino do CAL 0.5)
        val turns = listOf(ChatTurn(Role.SYSTEM, "Responda em português, em uma frase."), ChatTurn(Role.USER, "Qual é a capital da França?"))
        val prompt = backend.formatPrompt(turns)
        println("prompt formatado:\n$prompt")
        assertTrue(prompt.contains("<|im_start|>user\nQual é a capital da França?<|im_end|>"))
        assertTrue(prompt.endsWith("<|im_start|>assistant\n<think>\n\n</think>\n\n"))

        // geração real em streaming (greedy)
        val greedy = SamplingParams(temperature = 0f, topK = 1, repeatPenalty = 1.0f)
        val events = backend.generate(GenerationRequest(turns, greedy, 48)).toList()
        val text = events.filterIsInstance<GenerationEvent.Token>().joinToString("") { it.text }
        val fin = events.filterIsInstance<GenerationEvent.Finished>().single().stats
        println("resposta: $text")
        println("stats: $fin")
        assertTrue(events.filterIsInstance<GenerationEvent.Token>().size >= 2)   // chegou em pedaços
        assertTrue(text.isNotBlank())
        assertTrue(fin.tokensPerSecond > 0)
        assertTrue(fin.ttftMs > 0)
        // a resposta terminou pelo token de fim de turno, registrado no fim da geração
        assertEquals(StopReason.END_OF_TURN, fin.stopReason)
        val ending = backend.lastEnding.value!!
        println("fim da resposta: ${ending.tail}")
        assertTrue(ending.tail.endsWith("⟨151645 <|im_end|>⟩"))

        // prompt de sistema vazio = sem turno de sistema
        val noSys = backend.formatPrompt(listOf(ChatTurn(Role.SYSTEM, ""), ChatTurn(Role.USER, "Oi")))
        assertTrue(noSys, noSys.startsWith("<|im_start|>user\nOi<|im_end|>"))

        // segundo turno: prefixo do KV cache reaproveitado
        val turns2 = turns + ChatTurn(Role.ASSISTANT, text) + ChatTurn(Role.USER, "E da Itália?")
        val ev2 = backend.generate(GenerationRequest(turns2, greedy, 32)).toList()
        val p2 = ev2.filterIsInstance<GenerationEvent.PromptProcessed>().single()
        println("turno 2: prompt=${p2.promptTokens} reaproveitados=${p2.reusedTokens} resposta=${ev2.filterIsInstance<GenerationEvent.Token>().joinToString("") { it.text }}")
        assertTrue(p2.reusedTokens > 10)

        // cancelamento: para de consumir depois de 3 pedaços e a sessão continua utilizável
        backend.generate(GenerationRequest(turns, SamplingParams(temperature = 0.8f, seed = 7), 200)).take(4).collect()
        val ev3 = backend.generate(GenerationRequest(turns, greedy, 8)).toList()
        val stop3 = ev3.filterIsInstance<GenerationEvent.Finished>().single().stats
        assertEquals(StopReason.MAX_TOKENS, stop3.stopReason)
        assertEquals(8, stop3.generatedTokens)

        backend.unload()
        assertTrue(backend.loadedInfo == null)
    }

    /** Os demais GGUFs da lista (ex.: o produzido pelo pipeline do CAL 0.5) carregam e geram. */
    @Test
    fun otherGgufsLoadAndGenerate() = runBlocking {
        ready()
        for (path in ggufs.drop(1)) {
            val backend = LlamaBackend(nativeLibDir = "")
            backend.load(LoadConfig(path, contextSize = 1024, threads = 4))
            val turns = listOf(ChatTurn(Role.USER, "Explique em uma frase o que é um algoritmo."))
            val ev = backend.generate(GenerationRequest(turns, SamplingParams(temperature = 0f, topK = 1, repeatPenalty = 1.1f), 24)).toList()
            val fin = ev.filterIsInstance<GenerationEvent.Finished>().single().stats
            println("${File(path).name}: ${backend.loadedInfo!!.desc} -> ${fin.generatedTokens} tokens a %.1f tok/s: %s".format(
                fin.tokensPerSecond, ev.filterIsInstance<GenerationEvent.Token>().joinToString("") { it.text }.replace("\n", "⏎")))
            assertTrue(fin.generatedTokens > 0)
            backend.unload()
        }
    }
}

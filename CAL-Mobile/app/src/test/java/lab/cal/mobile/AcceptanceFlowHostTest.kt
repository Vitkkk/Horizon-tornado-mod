package lab.cal.mobile

import android.app.ActivityManager
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.filter
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import lab.cal.mobile.inference.BackendState
import lab.cal.mobile.models.BuiltinModels
import lab.cal.mobile.storage.MessageRole
import lab.cal.mobile.storage.MessageStatus
import lab.cal.mobile.ui.CalViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

/**
 * Critério de aceitação executado na JVM: a interface Compose REAL do app (MainActivity, CalRoot,
 * ChatScreen, Room, DataStore) rodando no Robolectric, com inferência REAL pelo mesmo código JNI
 * (cal_llama.cpp + llama.cpp fixado) compilado para o host.
 *
 * Não é o aparelho Android: o Robolectric simula o framework e a RAM informada é configurada
 * no teste. Executado apenas quando CAL_HOST_JNI e CAL_TEST_GGUF estão definidos.
 */
@RunWith(AndroidJUnit4::class)
// tela parecida com a do REDMAGIC 9S Pro (1116 x 2480 px)
@Config(sdk = [34], qualifiers = "w411dp-h900dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AcceptanceFlowHostTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val lib = System.getProperty("cal.host.jni").orEmpty()
    private val gguf = System.getProperty("cal.test.gguf").orEmpty().split(":").firstOrNull { it.isNotBlank() && File(it).isFile }

    /** Avança o looper principal e o relógio do Compose até a condição valer. */
    private fun waitFor(what: String, timeoutMs: Long = 120_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (true) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            compose.waitForIdle()
            if (cond()) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50)); compose.waitForIdle(); return }
            check(System.currentTimeMillis() < end) { "tempo esgotado esperando: $what" }
            Thread.sleep(40)
        }
    }

    private fun textOf(substring: String): String =
        compose.onNodeWithText(substring, substring = true).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("")

    @Test
    fun installOpenImportAskNewChatReopenSwitchToBorn() {
        assumeTrue("CAL_HOST_JNI/CAL_TEST_GGUF não definidos", lib.isNotBlank() && File(lib).isFile && gguf != null)
        val app = ApplicationProvider.getApplicationContext<CalApplication>()
        // RAM informada pelo Android (simulada; no aparelho vem do ActivityManager real)
        shadowOf(app.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply {
            totalMem = 12L shl 30; availMem = 6L shl 30; threshold = 1L shl 30; lowMemory = false
        })
        val vm = ViewModelProvider(compose.activity)[CalViewModel::class.java]

        // 1) abrir: tela inicial
        // "CAL" também é o cabeçalho da gaveta (fechada, fora da tela); o título grande é o que está visível
        assertTrue(compose.onAllNodesWithText("CAL").fetchSemanticsNodes().any { it.boundsInRoot.left >= 0f })
        compose.onNodeWithText("What can I build for you?").assertExists()
        compose.onNodeWithText("importe o modelo em Modelos").assertExists()
        Shots.save(compose, compose.activity, "01_inicio")

        // 2) seletor: CAL 1.0 aparece desativado (não é fingido); escolher CAL 0.5 sem GGUF leva a Modelos
        compose.onNodeWithText("CAL 0.5").performClick()
        compose.onNodeWithText("CAL 1.0").assertIsNotEnabled()
        compose.onNodeWithText("Em desenvolvimento · indisponível").assertExists()
        compose.onAllNodesWithText("CAL 0.5").onLast().performClick()
        waitFor("tela Modelos") { compose.onAllNodesWithText("Importar GGUF", substring = true).fetchSemanticsNodes().isNotEmpty() }

        // 3) importar o GGUF quantizado (no aparelho o Uri vem do seletor do SAF aberto por esse botão)
        vm.importModel(Uri.fromFile(File(gguf!!)))
        waitFor("importação do GGUF", 300_000) { vm.modelOptions.value.first { it.id == BuiltinModels.CAL05 }.available }
        val entity = vm.modelOptions.value.first { it.id == BuiltinModels.CAL05 }.entity!!
        println("importado: ${entity.displayName} arch=${entity.architecture} quant=${entity.quantization} bytes=${entity.sizeBytes}")
        assertEquals("qwen3", entity.architecture)
        assertTrue(compose.onAllNodesWithText(entity.quantization, substring = true).fetchSemanticsNodes().isNotEmpty())
        Shots.save(compose, compose.activity, "02_modelos_importado")
        compose.onNodeWithContentDescription("Voltar").performClick()
        waitFor("voltar ao chat") { compose.onAllNodesWithText("What can I build for you?").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("CAL 0.5 não carregado (carrega ao enviar)").assertExists()

        // 4) pergunta nova -> resposta local em streaming
        val question = "Em uma frase curta: por que o céu parece azul durante o dia?"
        compose.onNode(hasSetTextAction() and hasText("Mensagem para CAL 0.5")).performTextInput(question)
        compose.onNodeWithContentDescription("Enviar").performClick()
        var sawStreaming = false
        waitFor("resposta do modelo", 600_000) {
            if (vm.stream.value.generating && vm.stream.value.text.isNotEmpty()) sawStreaming = true
            vm.messages.value.any { it.role == MessageRole.ASSISTANT && it.status == MessageStatus.DONE }
        }
        val answer = vm.messages.value.last { it.role == MessageRole.ASSISTANT }
        println("pergunta: $question")
        println("resposta (${answer.modelId}): ${answer.content}")
        println("stats: ${answer.statsJson}")
        assertTrue(sawStreaming)
        assertTrue(answer.content.isNotBlank())
        assertEquals(BuiltinModels.CAL05, answer.modelId)
        compose.onNodeWithText(answer.content.trim().take(20), substring = true).assertExists()
        val label = textOf("tok/s")
        val meter = textOf("Contexto:")
        println("rótulo: $label | medidor: $meter")
        assertFalse(meter.contains("–"))
        compose.onNodeWithText("CAL 0.5 carregado").assertExists()
        Shots.save(compose, compose.activity, "03_resposta_real")

        // 4b) interromper: resposta longa, toque em "Parar geração" depois dos primeiros tokens
        compose.onNode(hasSetTextAction() and hasText("Mensagem para CAL 0.5")).performTextInput(
            "Escreva um texto longo, com vários parágrafos, sobre a história da computação.")
        compose.onNodeWithContentDescription("Enviar").performClick()
        waitFor("primeiros tokens", 120_000) { vm.stream.value.generating && vm.stream.value.text.length > 30 }
        compose.onNodeWithContentDescription("Parar geração").performClick()
        waitFor("parada", 60_000) {
            !vm.stream.value.generating && vm.messages.value.lastOrNull { it.role == MessageRole.ASSISTANT }?.status == MessageStatus.CANCELLED
        }
        val cancelled = vm.messages.value.last { it.role == MessageRole.ASSISTANT }
        println("interrompida: ${cancelled.statsJson} :: ${cancelled.content.take(100).replace("\n", " ")}")
        assertTrue(cancelled.content.isNotBlank())
        assertTrue(compose.onAllNodesWithText("interrompida", substring = true).fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithContentDescription("Enviar").assertExists()      // pronto para a próxima mensagem
        Shots.save(compose, compose.activity, "04_interrompida")

        // 5) CAL Usage com números do tokenizador real
        compose.onNodeWithContentDescription("Conversas e menu").performClick()
        compose.onNodeWithText("CAL Usage").performClick()
        waitFor("tela de uso") { vm.latestUsage.value != null }
        val u = vm.latestUsage.value!!
        println("uso: entrada=${u.inputTokens} gerados=${u.outputTokens} tok/s=${u.tokensPerSecond} ttft=${u.ttftMs}ms contexto=${u.contextUsed}/${u.contextSize}")
        assertTrue(u.inputTokens > 0 && u.outputTokens > 0 && u.tokensPerSecond > 0)
        compose.onNodeWithText("Tokens gerados").assertExists()
        Shots.save(compose, compose.activity, "05_cal_usage")
        compose.onNodeWithContentDescription("Voltar").performClick()

        // 5b) Diagnóstico com o modelo carregado
        compose.onNodeWithContentDescription("Conversas e menu").performClick()
        compose.onAllNodesWithText("Diagnóstico").onFirst().performClick()
        waitFor("diagnóstico") { vm.device.value != null }
        compose.onNodeWithText("RAM total").assertExists()
        compose.onNodeWithText("Memória estimada do modelo (estimativa)").assertExists()
        compose.onNodeWithText("Fim da última resposta").assertExists()
        assertTrue(compose.onAllNodesWithText("interrompida").fetchSemanticsNodes().isNotEmpty())
        Shots.save(compose, compose.activity, "05b_diagnostico")
        compose.onNodeWithContentDescription("Voltar").performClick()

        // 6) nova conversa
        compose.onNodeWithText("Nova").performClick()
        waitFor("tela inicial") { vm.currentConversation.value == null }
        compose.onNodeWithText("What can I build for you?").assertExists()

        // 7) fechar e reabrir a Activity: o histórico continua lá
        compose.activityRule.scenario.recreate()
        waitFor("recriação") { true }
        val vm2 = ViewModelProvider(compose.activity)[CalViewModel::class.java]
        compose.onNodeWithContentDescription("Conversas e menu").performClick()
        waitFor("lista de conversas") { vm2.conversations.value.isNotEmpty() }
        Shots.save(compose, compose.activity, "06_gaveta_conversas")
        compose.onNode(hasScrollAction() and hasAnyDescendant(hasText("Pesquisar conversas"))).performScrollToNode(hasText(question.take(60), substring = true))
        compose.onNodeWithText(question.take(60), substring = true).performClick()
        waitFor("mensagens reabertas") { vm2.messages.value.size >= 2 }
        compose.onNodeWithText(answer.content.trim().take(20), substring = true).assertExists()

        // 8) trocar para o CAL BORN 0.1 (o filtro "CAL 0.5" da gaveta fechada fica fora da tela)
        compose.onAllNodesWithText("CAL 0.5").filter(SemanticsMatcher("na tela") { it.boundsInRoot.left >= 0f }).onFirst().performClick()
        compose.onNodeWithText("CAL BORN 0.1").performClick()
        waitFor("tela do BORN") { compose.onAllNodesWithText("CAL BORN 0.1 · experimental").fetchSemanticsNodes().isNotEmpty() }
        Shots.save(compose, compose.activity, "07_born")
        compose.onNodeWithContentDescription("Voltar").performClick()

        // 9) descarregar e liberar memória
        vm2.unloadModel()
        waitFor("descarregar") { vm2.backendState.value == BackendState.Unloaded && vm2.loadedModel.value == null }
        println("modelo descarregado; estado=${vm2.backendState.value}")
    }
}

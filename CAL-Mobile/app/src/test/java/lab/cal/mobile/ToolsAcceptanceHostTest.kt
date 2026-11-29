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
import androidx.compose.ui.test.performScrollToIndex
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
 * Ferramentas (agente + web) pela interface real. Fica numa classe própria (JVM própria): o
 * AndroidViewModelFactory guarda a primeira Application numa variável estática e, no Robolectric,
 * um segundo teste na mesma JVM receberia um ViewModel preso ao app do teste anterior.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w411dp-h900dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ToolsAcceptanceHostTest {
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

    /**
     * Ferramentas pela interface real: modo agente (código executado de verdade no Node, o mesmo
     * programa da sandbox do aparelho) com caixa de código e etapas; depois busca na web num servidor
     * local no formato SearXNG, com as fontes listadas na resposta.
     */
    @Test
    fun agentCodeBoxAndWebSourcesThroughTheUi() {
        assumeTrue("CAL_HOST_JNI/CAL_TEST_GGUF/node", lib.isNotBlank() && File(lib).isFile && gguf != null && NodeCodeRunner.available())
        val app = ApplicationProvider.getApplicationContext<CalApplication>()
        shadowOf(app.getSystemService(ActivityManager::class.java)).setMemoryInfo(ActivityManager.MemoryInfo().apply {
            totalMem = 12L shl 30; availMem = 6L shl 30; threshold = 1L shl 30; lowMemory = false
        })
        val vm = ViewModelProvider(compose.activity)[CalViewModel::class.java]
        val srv = FakeSearchServer()
        app.container.chat.codeRunner = NodeCodeRunner()
        app.container.chat.webSearch = srv.webSearch()
        vm.importModel(Uri.fromFile(File(gguf!!)))
        waitFor("importação do GGUF", 300_000) { vm.modelOptions.value.first { it.id == BuiltinModels.CAL05 }.available }

        // 🛠 agente
        compose.onNodeWithText("Agente").performClick()
        waitFor("agente ligado") { vm.settings.value.agentEnabled }
        compose.onNodeWithText("agente: até 3 tentativa(s) de corrigir o código").assertExists()
        Shots.save(compose, compose.activity, "09_botoes_web_agente")
        compose.onNode(hasSetTextAction() and hasText("Mensagem para CAL 0.5")).performTextInput(
            "Escreva uma função somaPares(lista) que devolve a soma dos números pares de uma lista.")
        compose.onNodeWithContentDescription("Enviar").performClick()
        val phases = mutableSetOf<String>()
        waitFor("resposta do agente", 900_000) {
            vm.stream.value.phase.takeIf { it.startsWith("agente") }?.let { phases += it }
            vm.messages.value.any { it.role == MessageRole.ASSISTANT && it.status == MessageStatus.DONE }
        }
        val agentMsg = vm.messages.value.last { it.role == MessageRole.ASSISTANT }
        println("fases do agente vistas na tela: $phases")
        println("resposta do agente:\n${agentMsg.content}")
        assertTrue(phases.any { it.contains("executando os testes") })
        assertTrue(agentMsg.agentJson != null)
        assertTrue(compose.onAllNodesWithText("Copiar").fetchSemanticsNodes().isNotEmpty())          // caixa de código
        assertTrue(agentMsg.content.contains("▶ Executando os testes"))                              // painel de execução no registro
        assertTrue(agentMsg.content.contains("### Resultado"))
        assertTrue(agentMsg.content.contains("Testado automaticamente") || agentMsg.content.contains("Não passou") ||
            agentMsg.content.contains("não tinha testes") || agentMsg.content.contains("Nenhum código"))
        assertTrue(compose.onAllNodesWithText("Resultado").fetchSemanticsNodes().isNotEmpty())        // o fim do registro está na tela
        Shots.save(compose, compose.activity, "10_agente_resultado")
        // início do registro: a pergunta, o plano e o código do modelo e o primeiro painel de execução
        compose.onNode(hasScrollAction() and hasAnyDescendant(hasText("Resultado"))).performScrollToIndex(0)
        Shots.save(compose, compose.activity, "11_agente_execucao")

        // 🌐 web
        compose.onNodeWithText("Agente").performClick()
        compose.onNodeWithText("Web").performClick()
        waitFor("web ligada") { vm.settings.value.webEnabled && !vm.settings.value.agentEnabled }
        compose.onNodeWithText("Nova").performClick()
        compose.onNode(hasSetTextAction() and hasText("Mensagem para CAL 0.5")).performTextInput("Como prevenir a dengue?")
        compose.onNodeWithContentDescription("Enviar").performClick()
        waitFor("resposta com web", 600_000) {
            vm.messages.value.any { it.role == MessageRole.ASSISTANT && it.status == MessageStatus.DONE && it.sourcesJson != null }
        }
        val webMsg = vm.messages.value.last { it.role == MessageRole.ASSISTANT }
        println("resposta com web: ${webMsg.content}")
        println("fontes: ${webMsg.sourcesJson}")
        assertEquals(1, srv.searches)
        compose.onNodeWithText("Fontes").assertExists()
        assertTrue(compose.onAllNodesWithText("gov.br", substring = true).fetchSemanticsNodes().isNotEmpty())
        Shots.save(compose, compose.activity, "12_web_fontes")
        srv.close()
        vm.unloadModel()
        waitFor("descarregar") { vm.backendState.value == BackendState.Unloaded }
    }
}

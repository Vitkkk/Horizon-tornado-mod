package lab.cal.mobile

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
import lab.cal.mobile.models.GgufReader
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Testes no aparelho (não executados no ambiente de desenvolvimento, que não tem emulador).
 * Para a inferência real:  adb push CAL-0.5-Q4_K_M.gguf /data/local/tmp/cal-test.gguf
 * e rode:  ./gradlew connectedDebugAndroidTest
 */
@RunWith(AndroidJUnit4::class)
class DeviceTests {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val testGguf = File("/data/local/tmp/cal-test.gguf")

    @Test
    fun homeScreenShowsCal() {
        compose.onNodeWithText("CAL").assertExists()
        compose.onNodeWithText("What can I build for you?").assertExists()
    }

    @Test
    fun nativeLibraryLoadsOffline() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        LlamaNative.ensureLoaded(ctx.applicationInfo.nativeLibraryDir)
        val info = LlamaNative.systemInfo()
        assertTrue(info, info.contains("CPU"))
    }

    @Test
    fun realGenerationOnDevice() = runBlocking {
        assumeTrue("envie um GGUF para ${testGguf.path}", testGguf.canRead())
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val local = File(ctx.cacheDir, "cal-test.gguf").apply { if (!exists()) testGguf.copyTo(this) }
        val meta = GgufReader.read(local)
        assertTrue(meta.architecture.isNotBlank())
        val backend = LlamaBackend(ctx.applicationInfo.nativeLibraryDir)
        backend.load(LoadConfig(local.absolutePath, contextSize = 2048, threads = 4))
        val ev = backend.generate(GenerationRequest(listOf(ChatTurn(Role.USER, "Explique em uma frase o que é um algoritmo.")),
            SamplingParams(temperature = 0f, topK = 1), 48)).toList()
        val fin = ev.filterIsInstance<GenerationEvent.Finished>().single().stats
        android.util.Log.i("CAL-test", "resposta=" + ev.filterIsInstance<GenerationEvent.Token>().joinToString("") { it.text } + " stats=$fin")
        assertTrue(fin.generatedTokens > 0)
        backend.unload()
    }
}

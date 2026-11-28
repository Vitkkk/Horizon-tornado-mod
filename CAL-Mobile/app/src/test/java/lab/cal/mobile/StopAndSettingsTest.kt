package lab.cal.mobile

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import lab.cal.mobile.inference.SamplingParams
import lab.cal.mobile.inference.StopStringFilter
import lab.cal.mobile.settings.SettingsStore
import lab.cal.mobile.settings.dataStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class StopStringFilterTest {
    private val stops = listOf("<|im_end|>", "<|im_start|>", "<|endoftext|>")

    private fun run(vararg pieces: String): Pair<String, Boolean> {
        val f = StopStringFilter(stops)
        val shown = StringBuilder()
        for (p in pieces) { shown.append(f.push(p)); if (f.stopped) break }
        shown.append(f.flush())
        return shown.toString() to f.stopped
    }

    @Test
    fun stopWrittenAsTextInPiecesIsCutAndNeverShown() {
        val (shown, stopped) = run("Paris", ".", "<", "|im", "_end", "|>", "\n<|im_start|>user")
        assertEquals("Paris.", shown)
        assertTrue(stopped)
    }

    @Test
    fun stopInsideOnePiece() {
        val (shown, stopped) = run("Fim da resposta.<|endoftext|>lixo")
        assertEquals("Fim da resposta.", shown)
        assertTrue(stopped)
    }

    @Test
    fun falseAlarmIsReleased() {
        // "<|" que não vira palavra de parada (ex.: código) aparece normalmente
        val (shown, stopped) = run("a ", "<", "|", "b", " c")
        assertEquals("a <|b c", shown)
        assertFalse(stopped)
        // e o que ficou retido no fim é liberado
        val (tail, _) = run("x <|im")
        assertEquals("x <|im", tail)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsMigrationTest {
    @Test
    fun oldDefaultRepeatPenaltyMovesToNewDefaultButUserChoicesStay() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val rep = floatPreferencesKey("repeat_penalty")
        // ajustes gravados pela 0.1 (sem versão), com o padrão antigo 1,1
        ctx.dataStore.edit { it.clear(); it[rep] = 1.1f; it[intPreferencesKey("max_new")] = 256 }
        val store = SettingsStore(ctx)
        assertEquals(1.0f, SamplingParams().repeatPenalty)
        assertEquals(1.0f, store.current().sampling.repeatPenalty)
        assertEquals(256, store.current().maxNewTokens)            // o resto é preservado
        // um valor que o usuário escolheu (≠ padrão antigo) é mantido
        ctx.dataStore.edit { it[rep] = 1.3f }
        assertEquals(1.3f, store.current().sampling.repeatPenalty)
        // depois de salvar na versão nova, 1,1 escolhido de propósito continua 1,1
        store.update { it.copy(sampling = it.sampling.copy(repeatPenalty = 1.1f)) }
        assertEquals(1.1f, store.current().sampling.repeatPenalty)
    }

    @Test
    fun concurrentTogglesDoNotOverwriteEachOther() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.dataStore.edit { it.clear() }
        val store = SettingsStore(ctx)
        store.update { it.copy(agentEnabled = true) }
        // desligar o agente e ligar a web ao mesmo tempo (dois toques seguidos na tela)
        kotlinx.coroutines.coroutineScope {
            repeat(20) { i ->
                launch(kotlinx.coroutines.Dispatchers.Default) {
                    if (i == 0) store.update { it.copy(agentEnabled = false) }
                    else if (i == 1) store.update { it.copy(webEnabled = true) }
                    else store.update { it.copy(webSources = 3) }
                }
            }
        }
        val s = store.current()
        assertFalse(s.agentEnabled)
        assertTrue(s.webEnabled)
    }
}

package lab.cal.mobile.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import lab.cal.mobile.inference.SamplingParams
import lab.cal.mobile.web.WebConfig

internal val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "cal_settings")

const val DEFAULT_SYSTEM_PROMPT =
    "Você é o CAL, assistente do laboratório CAL (Coding Agents Locally). Responda em português, " +
        "de forma clara e objetiva. Você roda localmente no celular, sem internet."

/** Limite opcional: [enabled] desligado = sem limite. */
data class Budget(val enabled: Boolean, val tokens: Long)

data class AppSettings(
    val sampling: SamplingParams = SamplingParams(),
    val maxNewTokens: Int = 512,
    val contextSize: Int = 4096,
    val threads: Int = 0,                 // 0 = automático
    val memoryEnabled: Boolean = true,
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    val sessionBudget: Budget = Budget(false, 20_000),
    val dailyBudget: Budget = Budget(false, 100_000),
    val totalBudget: Budget = Budget(false, 1_000_000),
    val selectedModelId: String = "cal-0.5",
    val effort: String = "padrao",
    // busca na web (desligada por padrão; só a consulta sai do aparelho)
    val webEnabled: Boolean = false,
    val webProvider: String = "ddg",
    val braveKey: String = "",
    val searxngUrl: String = "",
    val webSources: Int = 3,
    val webTrustedOnly: Boolean = false,
    val webWikipedia: Boolean = true,
    // modo agente de programação
    val agentEnabled: Boolean = false,
    val agentTimeoutSec: Int = 5,
) {
    fun webConfig() = WebConfig(webProvider, braveKey.trim(), searxngUrl.trim(), webSources, webTrustedOnly, webWikipedia)

    /** No modo agente, o controle de esforço define quantas tentativas de corrigir o código o modelo tem. */
    fun agentAttempts(): Int = when (effort) { "baixo" -> 1; "alto" -> 5; else -> 3 }
}

class SettingsStore(private val context: Context) {
    private object K {
        val temp = floatPreferencesKey("temp")
        val topK = intPreferencesKey("top_k")
        val topP = floatPreferencesKey("top_p")
        val minP = floatPreferencesKey("min_p")
        val rep = floatPreferencesKey("repeat_penalty")
        val repN = intPreferencesKey("repeat_last_n")
        val maxNew = intPreferencesKey("max_new")
        val ctx = intPreferencesKey("ctx")
        val threads = intPreferencesKey("threads")
        val memOn = booleanPreferencesKey("memory_on")
        val sys = stringPreferencesKey("system_prompt")
        val sbOn = booleanPreferencesKey("session_budget_on")
        val sb = longPreferencesKey("session_budget")
        val dbOn = booleanPreferencesKey("daily_budget_on")
        val db = longPreferencesKey("daily_budget")
        val tbOn = booleanPreferencesKey("total_budget_on")
        val tb = longPreferencesKey("total_budget")
        val model = stringPreferencesKey("selected_model")
        val effort = stringPreferencesKey("effort")
        val version = intPreferencesKey("settings_version")
        val webOn = booleanPreferencesKey("web_enabled")
        val webProvider = stringPreferencesKey("web_provider")
        val braveKey = stringPreferencesKey("brave_key")
        val searxng = stringPreferencesKey("searxng_url")
        val webSources = intPreferencesKey("web_sources")
        val webTrusted = booleanPreferencesKey("web_trusted_only")
        val webWiki = booleanPreferencesKey("web_wikipedia")
        val agentOn = booleanPreferencesKey("agent_enabled")
        val agentTimeout = intPreferencesKey("agent_timeout")
    }

    private companion object {
        /** 2: penalidade de repetição padrão passou de 1,1 para 1,0. */
        const val VERSION = 2
        const val OLD_DEFAULT_REPEAT = 1.1f
    }

    val flow: Flow<AppSettings> = context.dataStore.data.map { p -> read(p) }

    private fun read(p: Preferences): AppSettings {
        val d = AppSettings()
        return AppSettings(
            sampling = SamplingParams(
                temperature = p[K.temp] ?: d.sampling.temperature,
                topK = p[K.topK] ?: d.sampling.topK,
                topP = p[K.topP] ?: d.sampling.topP,
                minP = p[K.minP] ?: d.sampling.minP,
                // ajustes gravados antes da versão 2 com o padrão antigo (1,1) passam ao novo padrão;
                // um valor escolhido pelo usuário é mantido
                repeatPenalty = p[K.rep]?.takeUnless { (p[K.version] ?: 1) < VERSION && it == OLD_DEFAULT_REPEAT }
                    ?: d.sampling.repeatPenalty,
                repeatLastN = p[K.repN] ?: d.sampling.repeatLastN,
            ),
            maxNewTokens = p[K.maxNew] ?: d.maxNewTokens,
            contextSize = p[K.ctx] ?: d.contextSize,
            threads = p[K.threads] ?: d.threads,
            memoryEnabled = p[K.memOn] ?: d.memoryEnabled,
            systemPrompt = p[K.sys] ?: d.systemPrompt,
            sessionBudget = Budget(p[K.sbOn] ?: d.sessionBudget.enabled, p[K.sb] ?: d.sessionBudget.tokens),
            dailyBudget = Budget(p[K.dbOn] ?: d.dailyBudget.enabled, p[K.db] ?: d.dailyBudget.tokens),
            totalBudget = Budget(p[K.tbOn] ?: d.totalBudget.enabled, p[K.tb] ?: d.totalBudget.tokens),
            selectedModelId = p[K.model] ?: d.selectedModelId,
            effort = p[K.effort] ?: d.effort,
            webEnabled = p[K.webOn] ?: d.webEnabled,
            webProvider = p[K.webProvider] ?: d.webProvider,
            braveKey = p[K.braveKey] ?: d.braveKey,
            searxngUrl = p[K.searxng] ?: d.searxngUrl,
            webSources = p[K.webSources] ?: d.webSources,
            webTrustedOnly = p[K.webTrusted] ?: d.webTrustedOnly,
            webWikipedia = p[K.webWiki] ?: d.webWikipedia,
            agentEnabled = p[K.agentOn] ?: d.agentEnabled,
            agentTimeoutSec = p[K.agentTimeout] ?: d.agentTimeoutSec,
        )
    }

    suspend fun current(): AppSettings = flow.first()

    /** Leitura, alteração e gravação na MESMA transação: dois toques seguidos não se sobrescrevem. */
    suspend fun update(block: (AppSettings) -> AppSettings) {
        context.dataStore.edit { p ->
            val n = block(read(p))
            p[K.temp] = n.sampling.temperature
            p[K.topK] = n.sampling.topK
            p[K.topP] = n.sampling.topP
            p[K.minP] = n.sampling.minP
            p[K.rep] = n.sampling.repeatPenalty
            p[K.repN] = n.sampling.repeatLastN
            p[K.maxNew] = n.maxNewTokens.coerceIn(16, 8192)
            p[K.ctx] = n.contextSize.coerceIn(512, 32768)
            p[K.threads] = n.threads.coerceIn(0, 16)
            p[K.memOn] = n.memoryEnabled
            p[K.sys] = n.systemPrompt
            p[K.sbOn] = n.sessionBudget.enabled
            p[K.sb] = n.sessionBudget.tokens.coerceAtLeast(1)
            p[K.dbOn] = n.dailyBudget.enabled
            p[K.db] = n.dailyBudget.tokens.coerceAtLeast(1)
            p[K.tbOn] = n.totalBudget.enabled
            p[K.tb] = n.totalBudget.tokens.coerceAtLeast(1)
            p[K.model] = n.selectedModelId
            p[K.effort] = n.effort
            p[K.webOn] = n.webEnabled
            p[K.webProvider] = n.webProvider
            p[K.braveKey] = n.braveKey
            p[K.searxng] = n.searxngUrl
            p[K.webSources] = n.webSources.coerceIn(1, 6)
            p[K.webTrusted] = n.webTrustedOnly
            p[K.webWiki] = n.webWikipedia
            p[K.agentOn] = n.agentEnabled
            p[K.agentTimeout] = n.agentTimeoutSec.coerceIn(1, 30)
            p[K.version] = VERSION
        }
    }

    suspend fun resetDefaults() {
        context.dataStore.edit { it.clear() }
    }
}

package lab.cal.mobile.usage

import lab.cal.mobile.settings.AppSettings
import java.util.Calendar

/** Tokens já gerados em cada escopo (contados pelo tokenizador real, registrados em "usage"). */
data class UsedTokens(val session: Long, val today: Long, val total: Long)

sealed interface BudgetDecision {
    /** Pode gerar até [maxNewTokens] tokens (já reduzido para caber no que resta dos orçamentos). */
    data class Allowed(val maxNewTokens: Int, val limitedBy: String?) : BudgetDecision
    data class Blocked(val scope: String, val used: Long, val limit: Long) : BudgetDecision
}

/**
 * Limites LOCAIS de recursos (não há cobrança). Distingue:
 *  - limite de resposta (tokens máximos por geração);
 *  - orçamentos de geração por sessão / dia / total (opcionais, editáveis, desativáveis).
 * O limite de contexto é tratado no PromptBuilder.
 */
object BudgetPolicy {
    fun decide(settings: AppSettings, used: UsedTokens): BudgetDecision {
        var max = settings.maxNewTokens
        var by: String? = null
        val scopes = listOf(
            Triple("sessão", settings.sessionBudget, used.session),
            Triple("diário", settings.dailyBudget, used.today),
            Triple("total", settings.totalBudget, used.total),
        )
        for ((name, budget, spent) in scopes) {
            if (!budget.enabled) continue
            val left = budget.tokens - spent
            if (left <= 0) return BudgetDecision.Blocked(name, spent, budget.tokens)
            if (left < max) {
                max = left.toInt()
                by = name
            }
        }
        return BudgetDecision.Allowed(max, by)
    }

    fun startOfToday(now: Long = System.currentTimeMillis()): Long = Calendar.getInstance().run {
        timeInMillis = now
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        timeInMillis
    }
}

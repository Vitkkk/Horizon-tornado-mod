package lab.cal.mobile.chat

import lab.cal.mobile.inference.ChatTurn
import lab.cal.mobile.inference.Role

data class HistoryItem(val id: Long, val turn: ChatTurn)
data class MemoryItem(val id: Long, val text: String)

data class PromptPlan(
    val turns: List<ChatTurn>,
    val promptTokens: Int,
    val droppedMessageIds: List<Long>,
    val includedMemoryIds: List<Long>,
    val omittedMemoryIds: List<Long>,
    val maxNewTokens: Int,
    val contextSize: Int,
)

class PromptTooLongException(val tokens: Int, val available: Int) :
    Exception("a mensagem tem $tokens tokens e só cabem $available no contexto")

/**
 * Monta o contexto respeitando a janela do modelo. Nada é descartado em silêncio: as mensagens
 * antigas que ficaram de fora e as memórias omitidas voltam no [PromptPlan] para a interface avisar.
 *
 * [count] devolve o nº de tokens do prompt formatado pelo template real do modelo.
 */
class PromptBuilder(private val count: suspend (List<ChatTurn>) -> Int) {

    suspend fun build(
        systemPrompt: String,
        memories: List<MemoryItem>,
        memoryEnabled: Boolean,
        history: List<HistoryItem>,
        contextSize: Int,
        maxNewTokens: Int,
        memoryBudgetFraction: Double = 0.25,
        safety: Int = 8,
    ): PromptPlan {
        require(history.isNotEmpty() && history.last().turn.role == Role.USER) { "a última mensagem deve ser do usuário" }
        val maxNew = maxNewTokens.coerceIn(1, contextSize / 2)
        val available = contextSize - maxNew - safety

        // 1) memórias persistentes dentro do orçamento (fração do contexto)
        val included = mutableListOf<MemoryItem>()
        val omitted = mutableListOf<Long>()
        val memoryBudget = (contextSize * memoryBudgetFraction).toInt()
        val baseSystemTokens = count(listOf(ChatTurn(Role.SYSTEM, systemPrompt)))
        if (memoryEnabled) {
            for (m in memories) {
                val candidate = systemWith(systemPrompt, included + m)
                if (count(listOf(candidate)) - baseSystemTokens <= memoryBudget) included += m else omitted += m.id
            }
        } else {
            omitted += memories.map { it.id }
        }
        val system = systemWith(systemPrompt, included)

        // 2) histórico: remove do mais antigo até caber, sempre mantendo a última mensagem
        val kept = history.toMutableList()
        val dropped = mutableListOf<Long>()
        var tokens = count(listOf(system) + kept.map { it.turn })
        while (tokens > available && kept.size > 1) {
            val first = kept.removeAt(0)
            dropped += first.id
            // mantém pares: se sobrou uma resposta do assistente no início, ela sai junto
            while (kept.size > 1 && kept.first().turn.role == Role.ASSISTANT) dropped += kept.removeAt(0).id
            tokens = count(listOf(system) + kept.map { it.turn })
        }
        if (tokens > available) throw PromptTooLongException(tokens, available)
        return PromptPlan(
            turns = listOf(system) + kept.map { it.turn },
            promptTokens = tokens,
            droppedMessageIds = dropped,
            includedMemoryIds = included.map { it.id },
            omittedMemoryIds = omitted,
            maxNewTokens = maxNew,
            contextSize = contextSize,
        )
    }

    companion object {
        fun systemWith(base: String, memories: List<MemoryItem>): ChatTurn {
            if (memories.isEmpty()) return ChatTurn(Role.SYSTEM, base)
            val text = buildString {
                append(base)
                append("\n\nInformações salvas pelo usuário (memória):")
                for (m in memories) append("\n- ").append(m.text.trim())
            }
            return ChatTurn(Role.SYSTEM, text)
        }
    }
}

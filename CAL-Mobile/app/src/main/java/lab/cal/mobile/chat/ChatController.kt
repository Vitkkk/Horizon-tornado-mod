package lab.cal.mobile.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import lab.cal.mobile.inference.CALModelBackend
import lab.cal.mobile.inference.ChatTurn
import lab.cal.mobile.inference.ContentPart
import lab.cal.mobile.inference.GenerationEvent
import lab.cal.mobile.inference.GenerationRequest
import lab.cal.mobile.inference.GenerationStats
import lab.cal.mobile.inference.LlamaBackend
import lab.cal.mobile.inference.Role
import lab.cal.mobile.inference.StopReason
import lab.cal.mobile.settings.AppSettings
import lab.cal.mobile.storage.CalDatabase
import lab.cal.mobile.storage.ConversationEntity
import lab.cal.mobile.storage.MessageEntity
import lab.cal.mobile.storage.MessageRole
import lab.cal.mobile.storage.MessageStatus
import lab.cal.mobile.storage.UsageEntity
import lab.cal.mobile.usage.BudgetDecision
import lab.cal.mobile.usage.BudgetPolicy
import lab.cal.mobile.usage.UsedTokens
import java.text.NumberFormat
import java.util.Locale

/** Estado da geração em andamento (para a interface acompanhar o streaming). */
data class StreamState(
    val conversationId: Long? = null,
    val messageId: Long? = null,
    val text: String = "",
    val generating: Boolean = false,
    val phase: String = "",
    val promptTokens: Int = 0,
    val generatedTokens: Int = 0,
    val lastStats: GenerationStats? = null,
    val contextUsed: Int = 0,
    val contextSize: Int = 0,
)

/**
 * Orquestra uma conversa: orçamento -> contexto (PromptBuilder) -> geração em streaming ->
 * persistência (Room) -> registro de uso. Não conhece a interface gráfica.
 */
class ChatController(
    private val db: CalDatabase,
    private val backend: CALModelBackend,
    private val sessionStart: Long,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val genMutex = Mutex()
    private val _stream = MutableStateFlow(StreamState())
    val stream: StateFlow<StreamState> = _stream.asStateFlow()

    private fun fmt(n: Number) = NumberFormat.getIntegerInstance(Locale("pt", "BR")).format(n)

    suspend fun usedTokens(): UsedTokens = UsedTokens(
        session = db.usage().outputSince(sessionStart),
        today = db.usage().outputSince(BudgetPolicy.startOfToday(now())),
        total = db.usage().outputSince(0),
    )

    suspend fun createConversation(title: String, modelId: String): Long {
        val t = now()
        return db.conversations().insert(ConversationEntity(title = title.take(60).ifBlank { "Nova conversa" }, modelId = modelId, createdAt = t, updatedAt = t))
    }

    /** Envia uma mensagem e gera a resposta. Devolve o id da conversa (criada se necessário). */
    suspend fun send(
        conversationId: Long?,
        text: String,
        attachment: ContentPart.TextFile?,
        modelId: String,
        settings: AppSettings,
    ): Long = genMutex.withLock {
        val cid = conversationId ?: createConversation(text.lineSequence().firstOrNull().orEmpty(), modelId)
        val decision = BudgetPolicy.decide(settings, usedTokens())
        db.messages().insert(MessageEntity(conversationId = cid, role = MessageRole.USER, content = text, modelId = null,
            createdAt = now(), attachmentName = attachment?.name, attachmentText = attachment?.text))
        db.conversations().touch(cid, now())
        generateLocked(cid, modelId, settings, decision)
        cid
    }

    /** Apaga a última resposta do assistente e gera outra. */
    suspend fun regenerate(conversationId: Long, modelId: String, settings: AppSettings) = genMutex.withLock {
        val msgs = db.messages().list(conversationId)
        val lastUser = msgs.lastOrNull { it.role == MessageRole.USER } ?: return@withLock
        db.messages().deleteAfter(conversationId, lastUser.id)
        generateLocked(conversationId, modelId, settings, BudgetPolicy.decide(settings, usedTokens()))
    }

    /** Edita a última mensagem do usuário e regera a partir dela. */
    suspend fun editLastUser(conversationId: Long, newText: String, modelId: String, settings: AppSettings) = genMutex.withLock {
        val msgs = db.messages().list(conversationId)
        val lastUser = msgs.lastOrNull { it.role == MessageRole.USER } ?: return@withLock
        db.messages().update(lastUser.copy(content = newText, tokenCount = null))
        db.messages().deleteAfter(conversationId, lastUser.id)
        generateLocked(conversationId, modelId, settings, BudgetPolicy.decide(settings, usedTokens()))
    }

    fun stop() {
        (backend as? LlamaBackend)?.cancelRequested = true
    }

    private suspend fun notice(cid: Long, text: String) {
        db.messages().insert(MessageEntity(conversationId = cid, role = MessageRole.NOTICE, content = text, modelId = null, createdAt = now()))
    }

    private fun MessageEntity.toTurn(): ChatTurn {
        val r = if (this.role == MessageRole.USER) Role.USER else Role.ASSISTANT
        val parts = mutableListOf<ContentPart>()
        val an = attachmentName
        val at = attachmentText
        if (an != null && at != null) parts += ContentPart.TextFile(an, at, false)
        if (content.isNotEmpty() || parts.isEmpty()) parts.add(0, ContentPart.Text(content))
        return ChatTurn(r, parts)
    }

    private suspend fun generateLocked(cid: Long, modelId: String, settings: AppSettings, decision: BudgetDecision) {
        if (decision is BudgetDecision.Blocked) {
            notice(cid, "Orçamento de geração ${decision.scope} atingido (${fmt(decision.used)} de ${fmt(decision.limit)} tokens). " +
                "Aumente, desative ou zere o limite em CAL Usage.")
            return
        }
        val allowed = decision as BudgetDecision.Allowed
        val history = db.messages().list(cid)
            .filter { (it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT) && it.status != MessageStatus.ERROR && (it.content.isNotBlank() || it.attachmentText != null) }
            .map { HistoryItem(it.id, it.toTurn()) }
        val memories = db.memories().enabled().map { MemoryItem(it.id, it.text) }
        val builder = PromptBuilder { turns -> backend.countPromptTokens(turns) }
        _stream.value = StreamState(conversationId = cid, generating = true, phase = "montando contexto")
        val plan = try {
            builder.build(settings.systemPrompt, memories, settings.memoryEnabled, history, settings.contextSize, allowed.maxNewTokens)
        } catch (e: PromptTooLongException) {
            notice(cid, "Mensagem longa demais: ${fmt(e.tokens)} tokens, mas só cabem ${fmt(e.available)} no contexto de " +
                "${fmt(settings.contextSize)}. Aumente o contexto em Ajustes ou encurte o texto/anexo.")
            _stream.value = StreamState()
            return
        }
        if (plan.droppedMessageIds.isNotEmpty()) {
            notice(cid, "Contexto cheio: ${plan.droppedMessageIds.size} mensagem(ns) antiga(s) não foram enviadas ao modelo " +
                "(continuam salvas aqui). Limite: ${fmt(plan.contextSize)} tokens.")
        }
        if (settings.memoryEnabled && plan.omittedMemoryIds.isNotEmpty()) {
            notice(cid, "${plan.omittedMemoryIds.size} memória(s) não couberam no orçamento de memória (25% do contexto) e foram omitidas.")
        }
        if (allowed.limitedBy != null) {
            notice(cid, "Resposta limitada a ${fmt(allowed.maxNewTokens)} tokens pelo orçamento ${allowed.limitedBy}.")
        }
        val assistantId = db.messages().insert(MessageEntity(conversationId = cid, role = MessageRole.ASSISTANT, content = "",
            modelId = modelId, createdAt = now(), status = MessageStatus.GENERATING))
        _stream.value = StreamState(cid, assistantId, "", true, "processando prompt", plan.promptTokens, 0, null, plan.promptTokens, plan.contextSize)
        val text = StringBuilder()
        var lastFlush = 0L
        var stats: GenerationStats? = null
        var error: String? = null
        try {
            backend.generate(GenerationRequest(plan.turns, settings.sampling, plan.maxNewTokens)).collect { ev ->
                when (ev) {
                    is GenerationEvent.PromptProcessed ->
                        _stream.value = _stream.value.copy(phase = "gerando", promptTokens = ev.promptTokens)
                    is GenerationEvent.Token -> {
                        text.append(ev.text)
                        val s = _stream.value
                        _stream.value = s.copy(text = text.toString(), generatedTokens = s.generatedTokens + 1,
                            contextUsed = s.promptTokens + s.generatedTokens + 1)
                        if (now() - lastFlush > 400) {
                            db.messages().updateContent(assistantId, text.toString(), MessageStatus.GENERATING)
                            lastFlush = now()
                        }
                    }
                    is GenerationEvent.Finished -> stats = ev.stats
                    is GenerationEvent.Failed -> error = ev.message
                }
            }
        } catch (c: CancellationException) {
            db.messages().updateContent(assistantId, text.toString(), MessageStatus.CANCELLED)
            _stream.value = StreamState()
            throw c
        } catch (t: Throwable) {
            error = t.message ?: t.toString()
        }
        val st = stats
        val status = when {
            error != null -> MessageStatus.ERROR
            st?.stopReason == StopReason.CANCELLED -> MessageStatus.CANCELLED
            else -> MessageStatus.DONE
        }
        val content = if (error != null && text.isEmpty()) "Erro na geração: $error" else text.toString()
        val msg = db.messages().get(assistantId)
        if (msg != null) db.messages().update(msg.copy(content = content, status = status, tokenCount = st?.generatedTokens,
            statsJson = st?.let { statsJson(it) }))
        if (st != null) {
            db.usage().insert(UsageEntity(conversationId = cid, modelId = modelId, timestamp = now(), inputTokens = st.promptTokens,
                reusedTokens = st.reusedTokens, outputTokens = st.generatedTokens, ttftMs = st.ttftMs, durationMs = st.totalMs,
                tokensPerSecond = st.tokensPerSecond, contextUsed = st.contextUsed, contextSize = st.contextSize, stopReason = st.stopReason.name))
            if (st.stopReason == StopReason.CONTEXT_FULL) notice(cid, "A resposta parou porque a janela de contexto (${fmt(st.contextSize)} tokens) encheu.")
        }
        db.conversations().touch(cid, now())
        _stream.value = StreamState(conversationId = cid, lastStats = st, contextUsed = st?.contextUsed ?: 0,
            contextSize = st?.contextSize ?: plan.contextSize)
    }

    companion object {
        fun statsJson(s: GenerationStats) =
            "{\"prompt\":${s.promptTokens},\"reused\":${s.reusedTokens},\"generated\":${s.generatedTokens}," +
                "\"ttft_ms\":${s.ttftMs},\"total_ms\":${s.totalMs},\"tps\":${"%.2f".format(Locale.US, s.tokensPerSecond)}," +
                "\"ctx\":${s.contextUsed},\"ctx_size\":${s.contextSize},\"stop\":\"${s.stopReason}\"}"
    }
}

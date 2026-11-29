package lab.cal.mobile.chat

import kotlinx.coroutines.CancellationException
import lab.cal.mobile.agent.AgentEvent
import lab.cal.mobile.agent.AgentLoop
import lab.cal.mobile.agent.CodeRunner
import lab.cal.mobile.agent.Verification
import lab.cal.mobile.inference.toPlainText
import lab.cal.mobile.web.WebContext
import lab.cal.mobile.web.WebSearch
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

/** Ferramentas pedidas para esta mensagem (botões 🌐 e 🛠 do compositor). */
data class SendOptions(val web: Boolean = false, val agent: Boolean = false)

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
    /** Busca na web (null = indisponível). */
    var webSearch: WebSearch? = null
    /** Executor do modo agente (null = indisponível). */
    var codeRunner: CodeRunner? = null

    @Volatile private var stopRequested = false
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
        options: SendOptions = SendOptions(),
    ): Long = genMutex.withLock {
        val cid = conversationId ?: createConversation(text.lineSequence().firstOrNull().orEmpty(), modelId)
        val decision = BudgetPolicy.decide(settings, usedTokens())
        db.messages().insert(MessageEntity(conversationId = cid, role = MessageRole.USER, content = text, modelId = null,
            createdAt = now(), attachmentName = attachment?.name, attachmentText = attachment?.text))
        db.conversations().touch(cid, now())
        generateLocked(cid, modelId, settings, decision, options)
        cid
    }

    /** Apaga a última resposta do assistente e gera outra. */
    suspend fun regenerate(conversationId: Long, modelId: String, settings: AppSettings, options: SendOptions = SendOptions()) = genMutex.withLock {
        val msgs = db.messages().list(conversationId)
        val lastUser = msgs.lastOrNull { it.role == MessageRole.USER } ?: return@withLock
        db.messages().deleteAfter(conversationId, lastUser.id)
        generateLocked(conversationId, modelId, settings, BudgetPolicy.decide(settings, usedTokens()), options)
    }

    /** Edita a última mensagem do usuário e regera a partir dela. */
    suspend fun editLastUser(conversationId: Long, newText: String, modelId: String, settings: AppSettings, options: SendOptions = SendOptions()) = genMutex.withLock {
        val msgs = db.messages().list(conversationId)
        val lastUser = msgs.lastOrNull { it.role == MessageRole.USER } ?: return@withLock
        db.messages().update(lastUser.copy(content = newText, tokenCount = null))
        db.messages().deleteAfter(conversationId, lastUser.id)
        generateLocked(conversationId, modelId, settings, BudgetPolicy.decide(settings, usedTokens()), options)
    }

    fun stop() {
        stopRequested = true                       // vale também entre etapas (busca, execução de testes)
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

    private suspend fun generateLocked(cid: Long, modelId: String, settings: AppSettings, decision: BudgetDecision, options: SendOptions = SendOptions()) {
        stopRequested = false
        if (decision is BudgetDecision.Blocked) {
            notice(cid, "Orçamento de geração ${decision.scope} atingido (${fmt(decision.used)} de ${fmt(decision.limit)} tokens). " +
                "Aumente, desative ou zere o limite em CAL Usage.")
            return
        }
        val allowed = decision as BudgetDecision.Allowed
        val history = db.messages().list(cid)
            .filter { (it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT) && it.status != MessageStatus.ERROR && (it.content.isNotBlank() || it.attachmentText != null) }
            .map { HistoryItem(it.id, it.toTurn()) }
            .toMutableList()

        // 🌐 busca na web: só a consulta sai do aparelho; os trechos entram no lugar da última mensagem
        var web: WebContext? = null
        val search = webSearch
        if (options.web && search != null && backend.capabilities().webSearch && history.isNotEmpty()) {
            val last = history.last()
            val question = last.turn.parts.filterIsInstance<ContentPart.Text>().joinToString("\n") { it.text }
            _stream.value = StreamState(conversationId = cid, generating = true, phase = "buscando na web")
            try {
                val ctx = search.search(question, settings.webConfig()) { ph -> _stream.value = _stream.value.copy(phase = ph) }
                if (ctx.warnings.isNotEmpty()) notice(cid, "Aviso da busca: " + ctx.warnings.joinToString("; ").take(300))
                if (ctx.sources.isEmpty()) {
                    notice(cid, if (settings.webTrustedOnly) "A busca não encontrou fontes confiáveis para \"${ctx.query}\"; respondendo sem a web."
                        else "A busca não encontrou fontes para \"${ctx.query}\"; respondendo sem a web.")
                } else {
                    web = ctx
                    val others = last.turn.parts.filterNot { it is ContentPart.Text }
                    history[history.lastIndex] = HistoryItem(last.id, ChatTurn(Role.USER, listOf(ContentPart.Text(ctx.promptBlock(question))) + others))
                }
            } catch (c: CancellationException) {
                _stream.value = StreamState()
                throw c
            } catch (t: Throwable) {
                notice(cid, "A busca na web falhou (${describeError(t)}); respondendo sem a web.")
            }
            if (stopRequested) {
                notice(cid, "Interrompido durante a busca.")
                _stream.value = StreamState()
                return
            }
        }

        // 🛠 modo agente: escrever, executar, testar e corrigir antes de entregar
        if (options.agent && backend.capabilities().codeAgent && history.isNotEmpty()) {
            agentLocked(cid, modelId, settings, decision as BudgetDecision.Allowed, history.last().turn.toPlainText(backend.capabilities()), web)
            return
        }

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
            statsJson = st?.let { statsJson(it) }, sourcesJson = web?.sourcesJson()))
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

    private suspend fun agentLocked(cid: Long, modelId: String, settings: AppSettings, allowed: BudgetDecision.Allowed, task: String, web: WebContext?) {
        if (allowed.limitedBy != null) notice(cid, "Cada etapa do agente limitada a ${fmt(allowed.maxNewTokens)} tokens pelo orçamento ${allowed.limitedBy}.")
        val assistantId = db.messages().insert(MessageEntity(conversationId = cid, role = MessageRole.ASSISTANT, content = "",
            modelId = modelId, createdAt = now(), status = MessageStatus.GENERATING, sourcesJson = web?.sourcesJson()))
        _stream.value = StreamState(cid, assistantId, "", true, "agente: preparando", contextSize = settings.contextSize)
        // código + testes precisam de mais espaço que uma resposta curta; o orçamento, se houver, manda
        val stepMax = (if (allowed.limitedBy != null) allowed.maxNewTokens else maxOf(allowed.maxNewTokens, 768)).coerceAtMost(settings.contextSize / 3)
        val current = StringBuilder()
        var lastFlush = 0L
        var totalGenerated = 0
        val outcome = try {
            AgentLoop(backend, codeRunner).run(task, settings.sampling, settings.agentAttempts(), stepMax,
                settings.agentTimeoutSec * 1000L, shouldStop = { stopRequested }) { ev ->
                when (ev) {
                    is AgentEvent.AttemptStarted -> _stream.value = _stream.value.copy(generatedTokens = 0)
                    is AgentEvent.Append -> {
                        // painéis do app (execução, tentativas, resultado) entram no mesmo registro, nada é apagado
                        current.append(ev.text)
                        _stream.value = _stream.value.copy(text = current.toString())
                        db.messages().updateContent(assistantId, current.toString(), MessageStatus.GENERATING)
                        lastFlush = now()
                    }
                    is AgentEvent.Phase -> _stream.value = _stream.value.copy(phase = ev.text)
                    is AgentEvent.PromptProcessed -> _stream.value = _stream.value.copy(promptTokens = ev.promptTokens)
                    is AgentEvent.Token -> {
                        current.append(ev.text)
                        val st = _stream.value
                        _stream.value = st.copy(text = current.toString(), generatedTokens = st.generatedTokens + 1,
                            contextUsed = st.promptTokens + st.generatedTokens + 1)
                        if (now() - lastFlush > 400) {
                            db.messages().updateContent(assistantId, current.toString(), MessageStatus.GENERATING)
                            lastFlush = now()
                        }
                    }
                    is AgentEvent.StepDone -> Unit
                    is AgentEvent.Generation -> {
                        val g = ev.stats
                        totalGenerated += g.generatedTokens
                        db.usage().insert(UsageEntity(conversationId = cid, modelId = modelId, timestamp = now(), inputTokens = g.promptTokens,
                            reusedTokens = g.reusedTokens, outputTokens = g.generatedTokens, ttftMs = g.ttftMs, durationMs = g.totalMs,
                            tokensPerSecond = g.tokensPerSecond, contextUsed = g.contextUsed, contextSize = g.contextSize, stopReason = g.stopReason.name))
                    }
                }
            }
        } catch (c: CancellationException) {
            db.messages().updateContent(assistantId, current.toString(), MessageStatus.CANCELLED)
            _stream.value = StreamState()
            throw c
        }
        val status = when (outcome.verification) {
            Verification.CANCELLED -> MessageStatus.CANCELLED
            Verification.ERROR -> MessageStatus.ERROR
            else -> MessageStatus.DONE
        }
        val msg = db.messages().get(assistantId)
        if (msg != null) db.messages().update(msg.copy(content = outcome.finalText, status = status, tokenCount = totalGenerated,
            statsJson = outcome.lastStats?.let { statsJson(it) }, agentJson = AgentLoop.stepsJson(outcome)))
        db.conversations().touch(cid, now())
        val st = outcome.lastStats
        _stream.value = StreamState(conversationId = cid, lastStats = st, contextUsed = st?.contextUsed ?: 0,
            contextSize = st?.contextSize ?: settings.contextSize)
    }

    companion object {
        /** Mensagem de erro legível: a causa mais interna com mensagem (ex.: o erro por trás de um ExceptionInInitializerError). */
        fun describeError(t: Throwable): String {
            val chain = generateSequence(t) { it.cause }.take(6).toList()
            val withMsg = chain.lastOrNull { !it.message.isNullOrBlank() }
            return if (withMsg != null) "${withMsg.javaClass.simpleName}: ${withMsg.message!!.take(200)}" else t.javaClass.simpleName
        }

        fun statsJson(s: GenerationStats) =
            "{\"prompt\":${s.promptTokens},\"reused\":${s.reusedTokens},\"generated\":${s.generatedTokens}," +
                "\"ttft_ms\":${s.ttftMs},\"total_ms\":${s.totalMs},\"tps\":${"%.2f".format(Locale.US, s.tokensPerSecond)}," +
                "\"ctx\":${s.contextUsed},\"ctx_size\":${s.contextSize},\"stop\":\"${s.stopReason}\"}"
    }
}

package lab.cal.mobile.inference

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Backend de modelos GGUF via llama.cpp (JNI). Uma instância mantém no máximo um modelo e uma
 * sessão. Todas as chamadas nativas acontecem numa única thread dedicada, fora da thread de UI.
 */
class LlamaBackend(
    private val nativeLibDir: String?,
    private val caps: ModelCapabilities = ModelCapabilities.TEXT_ONLY,
    private val enableThinking: Boolean = false,
) : CALModelBackend {

    @OptIn(ExperimentalCoroutinesApi::class)
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

    private val _state = MutableStateFlow<BackendState>(BackendState.Unloaded)
    override val state: StateFlow<BackendState> = _state.asStateFlow()

    private val _lastEnding = MutableStateFlow<GenerationEnding?>(null)
    /** Como terminou a última geração (motivo + últimos tokens com os especiais visíveis). */
    val lastEnding: StateFlow<GenerationEnding?> = _lastEnding.asStateFlow()

    private var model = 0L
    private var session = 0L
    private var info = LoadedModelInfo()

    @Volatile
    var cancelRequested = false

    override fun capabilities() = caps

    val loadedInfo: LoadedModelInfo? get() = if (model != 0L) info else null

    override suspend fun load(config: LoadConfig) = withContext(dispatcher) {
        releaseNative()
        _state.value = BackendState.Loading(config.path)
        try {
            LlamaNative.ensureLoaded(nativeLibDir)
            val t0 = System.nanoTime()
            val m = LlamaNative.loadModel(config.path, config.useMmap)
            if (m == 0L) throw IllegalStateException(LlamaNative.lastError().ifBlank { "falha ao carregar o modelo" })
            val s = LlamaNative.createSession(m, config.contextSize, config.threads, config.batch)
            if (s == 0L) {
                LlamaNative.freeModel(m)
                throw IllegalStateException(LlamaNative.lastError().ifBlank { "falha ao criar o contexto" })
            }
            model = m
            session = s
            info = parseInfo(LlamaNative.modelInfoJson(m)).copy(
                contextSize = LlamaNative.contextSize(s),
                loadMillis = (System.nanoTime() - t0) / 1_000_000,
            )
            _state.value = BackendState.Ready(info)
        } catch (t: Throwable) {
            releaseNative()
            _state.value = BackendState.Failed(t.message ?: t.toString())
            throw t
        }
    }

    override suspend fun unload() = withContext(dispatcher) {
        releaseNative()
        _state.value = BackendState.Unloaded
    }

    private fun releaseNative() {
        if (session != 0L) LlamaNative.freeSession(session)
        if (model != 0L) LlamaNative.freeModel(model)
        session = 0L
        model = 0L
        info = LoadedModelInfo()
    }

    private fun requireReady() {
        check(model != 0L && session != 0L) { "nenhum modelo carregado" }
    }

    override suspend fun countTokens(text: String): Int = withContext(dispatcher) {
        requireReady()
        LlamaNative.tokenize(model, text, false, false).size
    }

    private fun format(turns: List<ChatTurn>, addGenerationPrompt: Boolean): String {
        // prompt de sistema vazio = sem turno de sistema (mesmo formato de apps que não enviam um)
        val kept = turns.filterNot { it.role == Role.SYSTEM && it.toPlainText(caps).isBlank() }
        val roles = kept.map { it.role.wire }.toTypedArray()
        val contents = kept.map { t ->
            val txt = t.toPlainText(caps)
            if (t.role == Role.USER) sanitizeUserText(txt) else txt
        }.toTypedArray()
        return LlamaNative.formatChat(session, roles, contents, addGenerationPrompt, enableThinking)
            ?: throw IllegalStateException(LlamaNative.lastError())
    }

    override suspend fun countPromptTokens(turns: List<ChatTurn>): Int = withContext(dispatcher) {
        requireReady()
        LlamaNative.tokenize(model, format(turns, true), true, true).size
    }

    /** Prompt exatamente como o modelo o receberá (útil para depuração e testes). */
    suspend fun formatPrompt(turns: List<ChatTurn>): String = withContext(dispatcher) {
        requireReady()
        format(turns, true)
    }

    override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flow {
        requireReady()
        cancelRequested = false
        val readyInfo = info
        _state.value = BackendState.Generating(readyInfo)
        try {
            val sp = request.sampling
            LlamaNative.setSampling(session, sp.temperature, sp.topK, sp.topP, sp.minP, sp.repeatPenalty, sp.repeatLastN, sp.seed)
            val prompt = format(request.turns, true)
            val t0 = System.nanoTime()
            val nPrompt = LlamaNative.prefill(session, prompt)
            if (nPrompt <= 0) {
                emit(GenerationEvent.Failed(LlamaNative.lastError().ifBlank { "falha ao processar o prompt" }))
                return@flow
            }
            val reused = LlamaNative.reusedTokens(session)
            val tPrompt = System.nanoTime()
            emit(GenerationEvent.PromptProcessed(nPrompt, reused, (tPrompt - t0) / 1_000_000))
            var generated = 0
            var ttft = -1L
            var stop = StopReason.MAX_TOKENS
            val filter = StopStringFilter(STOP_STRINGS)
            while (generated < request.maxNewTokens) {
                if (cancelRequested || !currentCoroutineContext().isActive) {
                    stop = StopReason.CANCELLED
                    break
                }
                val piece = LlamaNative.nextToken(session)
                if (piece == null) {
                    stop = when (LlamaNative.stopReason(session)) {
                        LlamaNative.STOP_EOG -> StopReason.END_OF_TURN
                        LlamaNative.STOP_CTX_FULL -> StopReason.CONTEXT_FULL
                        else -> StopReason.ERROR
                    }
                    if (stop == StopReason.ERROR) emit(GenerationEvent.Failed(LlamaNative.lastError()))
                    break
                }
                generated++
                if (ttft < 0) ttft = (System.nanoTime() - t0) / 1_000_000
                val visible = filter.push(piece)
                if (visible.isNotEmpty()) emit(GenerationEvent.Token(visible))
                if (filter.stopped) {
                    stop = StopReason.STOP_STRING
                    break
                }
            }
            filter.flush().takeIf { it.isNotEmpty() }?.let { emit(GenerationEvent.Token(it)) }
            _lastEnding.value = GenerationEnding(stop, generated, LlamaNative.debugTail(session))
            val t1 = System.nanoTime()
            val genSeconds = (t1 - tPrompt) / 1e9
            emit(GenerationEvent.Finished(GenerationStats(
                promptTokens = nPrompt,
                reusedTokens = reused,
                generatedTokens = generated,
                ttftMs = if (ttft < 0) (t1 - t0) / 1_000_000 else ttft,
                totalMs = (t1 - t0) / 1_000_000,
                tokensPerSecond = if (generated > 0 && genSeconds > 0) generated / genSeconds else 0.0,
                contextUsed = LlamaNative.tokensInContext(session),
                contextSize = readyInfo.contextSize,
                stopReason = stop,
            )))
        } finally {
            if (model != 0L) _state.value = BackendState.Ready(info)
        }
    }.flowOn(dispatcher)

    companion object {
        val STOP_STRINGS = listOf("<|im_end|>", "<|im_start|>", "<|endoftext|>")

        fun parseInfo(json: String): LoadedModelInfo {
            val m = parseFlatJson(json)
            return LoadedModelInfo(
                desc = m["desc"] ?: "",
                architecture = m["architecture"] ?: "",
                name = m["name"] ?: "",
                fileType = m["file_type"] ?: "",
                nParams = m["n_params"]?.toLongOrNull() ?: 0,
                sizeBytes = m["size_bytes"]?.toLongOrNull() ?: 0,
                nCtxTrain = m["n_ctx_train"]?.toIntOrNull() ?: 0,
                nLayer = m["n_layer"]?.toIntOrNull() ?: 0,
                nEmbd = m["n_embd"]?.toIntOrNull() ?: 0,
                nHead = m["n_head"]?.toIntOrNull() ?: 0,
                nHeadKv = m["n_head_kv"]?.toIntOrNull() ?: 0,
                nVocab = m["n_vocab"]?.toIntOrNull() ?: 0,
                hasChatTemplate = m["has_chat_template"] == "true",
            )
        }

        /** Parser mínimo para o JSON plano produzido por modelInfoJson (sem depender de org.json). */
        fun parseFlatJson(json: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            var i = json.indexOf('{') + 1
            fun skipWs() { while (i < json.length && json[i].isWhitespace()) i++ }
            fun readString(): String {
                val sb = StringBuilder()
                i++ // abre aspas
                while (i < json.length && json[i] != '"') {
                    if (json[i] == '\\' && i + 1 < json.length) {
                        i++
                        when (json[i]) {
                            'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                            'u' -> { sb.append(json.substring(i + 1, i + 5).toInt(16).toChar()); i += 4 }
                            else -> sb.append(json[i])
                        }
                    } else sb.append(json[i])
                    i++
                }
                i++
                return sb.toString()
            }
            while (i < json.length) {
                skipWs()
                if (i >= json.length || json[i] == '}') break
                if (json[i] == ',') { i++; continue }
                val key = readString()
                skipWs(); i++ /* : */ ; skipWs()
                val value = if (json[i] == '"') readString() else {
                    val start = i
                    while (i < json.length && json[i] != ',' && json[i] != '}') i++
                    json.substring(start, i).trim()
                }
                out[key] = value
            }
            return out
        }
    }
}

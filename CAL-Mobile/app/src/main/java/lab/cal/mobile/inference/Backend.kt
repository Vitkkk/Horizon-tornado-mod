package lab.cal.mobile.inference

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** O que um modelo realmente sabe fazer. A interface só habilita o que estiver aqui. */
data class ModelCapabilities(
    val text: Boolean = true,
    val image: Boolean = false,
    val audio: Boolean = false,
    val video: Boolean = false,
    val textFiles: Boolean = true,
    val reasoningEffort: Boolean = false,
    val tokenAccounting: Boolean = true,
    val runsInWebView: Boolean = false,
    val webSearch: Boolean = false,       // pode receber trechos de busca na web no prompt
    val codeAgent: Boolean = false,       // modo agente (escrever, executar e corrigir código)
) {
    companion object {
        val TEXT_ONLY = ModelCapabilities(webSearch = true, codeAgent = true)
        val WEBVIEW_EXPERIMENT = ModelCapabilities(textFiles = false, tokenAccounting = false, runsInWebView = true)
        val NONE = ModelCapabilities(text = false, textFiles = false, tokenAccounting = false)
    }
}

enum class Role(val wire: String) { SYSTEM("system"), USER("user"), ASSISTANT("assistant") }

/** Entradas multimodais. Backends sem a capacidade correspondente rejeitam a parte. */
sealed interface ContentPart {
    data class Text(val text: String) : ContentPart
    data class TextFile(val name: String, val text: String, val truncated: Boolean) : ContentPart
    data class Image(val uri: String, val mime: String) : ContentPart
    data class Audio(val uri: String, val mime: String) : ContentPart
}

data class ChatTurn(val role: Role, val parts: List<ContentPart>) {
    constructor(role: Role, text: String) : this(role, listOf(ContentPart.Text(text)))
}

data class SamplingParams(
    val temperature: Float = 0.7f,
    val topK: Int = 40,
    val topP: Float = 0.9f,
    val minP: Float = 0.05f,
    val repeatPenalty: Float = 1.0f,     // 1,0 = desligada (padrão do llama.cpp e do PocketPal)
    val repeatLastN: Int = 64,
    val seed: Int = -1,
)

data class GenerationRequest(
    val turns: List<ChatTurn>,
    val sampling: SamplingParams,
    val maxNewTokens: Int,
)

enum class StopReason { END_OF_TURN, MAX_TOKENS, CONTEXT_FULL, CANCELLED, STOP_STRING, ERROR }

data class GenerationStats(
    val promptTokens: Int,
    val reusedTokens: Int,
    val generatedTokens: Int,
    val ttftMs: Long,
    val totalMs: Long,
    val tokensPerSecond: Double,
    val contextUsed: Int,
    val contextSize: Int,
    val stopReason: StopReason,
)

sealed interface GenerationEvent {
    data class PromptProcessed(val promptTokens: Int, val reusedTokens: Int, val millis: Long) : GenerationEvent
    data class Token(val text: String) : GenerationEvent
    data class Finished(val stats: GenerationStats) : GenerationEvent
    data class Failed(val message: String) : GenerationEvent
}

data class LoadConfig(
    val path: String,
    val contextSize: Int,
    val threads: Int,
    val batch: Int = 256,
    val useMmap: Boolean = true,
)

data class LoadedModelInfo(
    val desc: String = "",
    val architecture: String = "",
    val name: String = "",
    val fileType: String = "",
    val nParams: Long = 0,
    val sizeBytes: Long = 0,
    val nCtxTrain: Int = 0,
    val nLayer: Int = 0,
    val nEmbd: Int = 0,
    val nHead: Int = 0,
    val nHeadKv: Int = 0,
    val nVocab: Int = 0,
    val hasChatTemplate: Boolean = false,
    val contextSize: Int = 0,
    val loadMillis: Long = 0,
)

sealed interface BackendState {
    data object Unloaded : BackendState
    data class Loading(val path: String) : BackendState
    data class Ready(val info: LoadedModelInfo) : BackendState
    data class Generating(val info: LoadedModelInfo) : BackendState
    data class Failed(val message: String) : BackendState
}

/** Contrato de qualquer motor de modelo do CAL (texto hoje; visão/áudio quando existirem backends reais). */
interface CALModelBackend {
    val state: StateFlow<BackendState>
    fun capabilities(): ModelCapabilities
    suspend fun load(config: LoadConfig)
    suspend fun unload()
    fun generate(request: GenerationRequest): Flow<GenerationEvent>
    /** Contagem com o tokenizador real do modelo carregado. */
    suspend fun countTokens(text: String): Int
    /** Tokens do prompt completo, já formatado pelo template de chat do modelo. */
    suspend fun countPromptTokens(turns: List<ChatTurn>): Int
}

/** Converte partes em texto para modelos textuais; recusa mídia sem backend real. */
fun ChatTurn.toPlainText(caps: ModelCapabilities): String = buildString {
    for (p in parts) {
        when (p) {
            is ContentPart.Text -> append(p.text)
            is ContentPart.TextFile -> {
                if (isNotEmpty()) append("\n\n")
                append("Arquivo anexado: ").append(p.name)
                if (p.truncated) append(" (truncado)")
                append("\n```\n").append(p.text).append("\n```")
            }
            is ContentPart.Image -> require(caps.image) { "este modelo não analisa imagens" }
            is ContentPart.Audio -> require(caps.audio) { "este modelo não processa áudio" }
        }
    }
}

/** Impede que texto digitado vire token de controle do template ChatML. */
fun sanitizeUserText(s: String): String =
    s.replace("<|im_start|>", "<​|im_start|>").replace("<|im_end|>", "<​|im_end|>")
        .replace("<|endoftext|>", "<​|endoftext|>")

/** Depuração do fim da resposta: motivo da parada, tokens gerados e os últimos tokens. */
data class GenerationEnding(val stopReason: StopReason, val generatedTokens: Int, val tail: String)

package lab.cal.mobile.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import lab.cal.mobile.CalApplication
import lab.cal.mobile.chat.MemoryItem
import lab.cal.mobile.chat.PromptBuilder
import lab.cal.mobile.chat.SendOptions
import lab.cal.mobile.chat.TextAttachments
import lab.cal.mobile.diagnostics.DeviceSnapshot
import lab.cal.mobile.inference.BackendState
import lab.cal.mobile.inference.ChatTurn
import lab.cal.mobile.inference.ContentPart
import lab.cal.mobile.inference.Role
import lab.cal.mobile.models.BuiltinModels
import lab.cal.mobile.models.ImportProgress
import lab.cal.mobile.models.LoadAssessment
import lab.cal.mobile.models.MemoryRiskException
import lab.cal.mobile.models.ModelKind
import lab.cal.mobile.models.ModelOption
import lab.cal.mobile.settings.AppSettings
import lab.cal.mobile.storage.ConversationRow
import lab.cal.mobile.storage.MemoryEntity
import lab.cal.mobile.storage.MessageEntity
import lab.cal.mobile.storage.MessageRole
import lab.cal.mobile.storage.ModelEntity
import lab.cal.mobile.storage.ModelUsageRow
import lab.cal.mobile.storage.UsageEntity
import lab.cal.mobile.storage.UsageTotals
import lab.cal.mobile.usage.BudgetPolicy

/** Pedido pendente aguardando confirmação do usuário por risco de memória. */
data class RiskPrompt(val modelTitle: String, val nCtx: Int, val assessment: LoadAssessment, val retry: (force: Boolean, ctx: Int) -> Unit)

@OptIn(ExperimentalCoroutinesApi::class)
class CalViewModel(app: Application) : AndroidViewModel(app) {
    private val c = (app as CalApplication).container
    private val scope = viewModelScope
    private fun <T> kotlinx.coroutines.flow.Flow<T>.state(initial: T): StateFlow<T> =
        stateIn(scope, SharingStarted.WhileSubscribed(5000), initial)

    val settings: StateFlow<AppSettings> = c.settings.flow.state(AppSettings())
    val events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val navEvents: SharedFlow<String> get() = _nav
    private val _nav = MutableSharedFlow<String>(extraBufferCapacity = 4)

    // ---------------------------------------------------------------- conversas
    val searchQuery = MutableStateFlow("")
    val modelFilter = MutableStateFlow<String?>(null)
    val conversations: StateFlow<List<ConversationRow>> =
        combine(searchQuery, modelFilter) { q, f -> q to f }.flatMapLatest { (q, f) -> c.db.conversations().observe(q.trim(), f) }.state(emptyList())
    val currentConversation = MutableStateFlow<Long?>(null)
    val messages: StateFlow<List<MessageEntity>> =
        currentConversation.flatMapLatest { id -> if (id == null) flowOf(emptyList()) else c.db.messages().observe(id) }.state(emptyList())
    val stream = c.chat.stream
    val pendingAttachment = MutableStateFlow<ContentPart.TextFile?>(null)
    val contextEstimate = MutableStateFlow<Int?>(null)
    private var genJob: Job? = null

    // ---------------------------------------------------------------- modelos
    val backendState: StateFlow<BackendState> = c.backend.state
    val loadedModel = c.models.loaded
    val lastEnding = c.backend.lastEnding
    val importedModels: StateFlow<List<ModelEntity>> = c.library.imported.state(emptyList())
    val modelOptions: StateFlow<List<ModelOption>> = c.library.imported.map { list ->
        val cal05 = list.firstOrNull { it.slot == BuiltinModels.CAL05 }
        BuiltinModels.options(cal05) + list.filter { it.slot != BuiltinModels.CAL05 }.map {
            ModelOption(it.id, it.displayName, "${it.architecture} · ${it.quantization} · importado", ModelKind.GGUF,
                lab.cal.mobile.inference.ModelCapabilities.TEXT_ONLY, true, it)
        }
    }.state(BuiltinModels.options(null))
    val importProgress = MutableStateFlow<ImportProgress?>(null)
    val riskPrompt = MutableStateFlow<RiskPrompt?>(null)

    // ---------------------------------------------------------------- memória e uso
    val memories: StateFlow<List<MemoryEntity>> = c.db.memories().observe().state(emptyList())
    val sessionTotals: StateFlow<UsageTotals> = c.db.usage().totalsSince(c.sessionStart).state(UsageTotals(0, 0, 0, 0))
    val todayTotals: StateFlow<UsageTotals> = c.db.usage().totalsSince(BudgetPolicy.startOfToday()).state(UsageTotals(0, 0, 0, 0))
    val allTotals: StateFlow<UsageTotals> = c.db.usage().totalsSince(0).state(UsageTotals(0, 0, 0, 0))
    val byModel: StateFlow<List<ModelUsageRow>> = c.db.usage().byModel().state(emptyList())
    val latestUsage: StateFlow<UsageEntity?> = c.db.usage().latest().state(null)
    val conversationTotals: StateFlow<UsageTotals> = currentConversation.flatMapLatest { id ->
        if (id == null) flowOf(UsageTotals(0, 0, 0, 0)) else c.db.usage().totalsForConversation(id)
    }.state(UsageTotals(0, 0, 0, 0))
    val device = MutableStateFlow<DeviceSnapshot?>(null)

    fun toast(msg: String) { events.tryEmit(msg) }

    // ---------------------------------------------------------------- ações de conversa
    fun newConversation() {
        currentConversation.value = null
        contextEstimate.value = null
    }

    fun openConversation(id: Long) {
        currentConversation.value = id
        scope.launch {
            val conv = c.db.conversations().get(id) ?: return@launch
            if (conv.modelId != settings.value.selectedModelId && modelOptions.value.any { it.id == conv.modelId && it.available }) {
                c.settings.update { it.copy(selectedModelId = conv.modelId) }
            }
            refreshContextEstimate()
        }
    }

    fun rename(id: Long, title: String) = scope.launch { c.db.conversations().rename(id, title.trim().ifBlank { "Conversa" }, System.currentTimeMillis()) }

    fun delete(id: Long) = scope.launch {
        c.db.conversations().delete(id)
        if (currentConversation.value == id) newConversation()
    }

    private suspend fun entityFor(modelId: String): ModelEntity? =
        if (modelId == BuiltinModels.CAL05) c.library.cal05() else c.library.get(modelId)

    fun selectModel(option: ModelOption) {
        when {
            option.kind == ModelKind.WEBVIEW -> _nav.tryEmit("born")
            option.kind == ModelKind.PLANNED -> toast("${option.title} está em desenvolvimento e ainda não está disponível.")
            !option.available -> { toast("Importe um GGUF e atribua-o ao ${option.title} em Modelos."); _nav.tryEmit("models") }
            else -> scope.launch {
                if (settings.value.selectedModelId != option.id) {
                    c.settings.update { it.copy(selectedModelId = option.id) }
                    newConversation()      // conversas ficam separadas por modelo
                }
            }
        }
    }

    fun attachText(uri: Uri) = scope.launch {
        runCatching { TextAttachments.read(getApplication<Application>().contentResolver, uri) }
            .onSuccess {
                pendingAttachment.value = it
                if (it.truncated) toast("${it.name} foi truncado em ${TextAttachments.MAX_BYTES / 1024} KB")
            }
            .onFailure { toast(it.message ?: "falha ao ler o arquivo") }
    }

    /** Garante o modelo carregado; em risco de memória pergunta antes. */
    private suspend fun ensureModel(onReady: suspend () -> Unit, force: Boolean = false, ctxOverride: Int? = null) {
        val s = settings.value
        val option = modelOptions.value.firstOrNull { it.id == s.selectedModelId }
        val entity = entityFor(s.selectedModelId)
        if (option == null || entity == null) {
            toast("Nenhum GGUF para ${option?.title ?: s.selectedModelId}. Importe o modelo em Modelos.")
            _nav.tryEmit("models")
            return
        }
        val nCtx = ctxOverride ?: s.contextSize
        val threads = if (s.threads > 0) s.threads else c.monitor.defaultThreads()
        try {
            c.models.ensureLoaded(s.selectedModelId, entity, nCtx, threads, force)
            onReady()
        } catch (e: MemoryRiskException) {
            riskPrompt.value = RiskPrompt(option.title, nCtx, e.assessment) { f, ctx ->
                riskPrompt.value = null
                scope.launch {
                    if (ctx != s.contextSize) c.settings.update { it.copy(contextSize = ctx) }
                    ensureModel(onReady, f, ctx)
                }
            }
        } catch (t: Throwable) {
            toast("Falha ao carregar ${option.title}: ${t.message}")
        }
    }

    /** Ferramentas ligadas nos botões do compositor e suportadas pelo modelo escolhido. */
    private fun options(): SendOptions {
        val s = settings.value
        val caps = modelOptions.value.firstOrNull { it.id == s.selectedModelId }?.capabilities
        return SendOptions(web = s.webEnabled && caps?.webSearch == true, agent = s.agentEnabled && caps?.codeAgent == true)
    }

    fun toggleWeb() = updateSettings { it.copy(webEnabled = !it.webEnabled) }
    fun toggleAgent() = updateSettings { it.copy(agentEnabled = !it.agentEnabled) }

    fun send(text: String) {
        val trimmed = text.trim()
        val att = pendingAttachment.value
        if (trimmed.isEmpty() && att == null) return
        if (genJob?.isActive == true) return
        genJob = scope.launch {
            ensureModel({
                pendingAttachment.value = null
                val cid = c.chat.send(currentConversation.value, trimmed, att, settings.value.selectedModelId, c.settings.current(), options())
                currentConversation.value = cid
                refreshContextEstimate()
            })
        }
    }

    fun stop() = c.chat.stop()

    fun regenerate() {
        val cid = currentConversation.value ?: return
        if (genJob?.isActive == true) return
        genJob = scope.launch { ensureModel({ c.chat.regenerate(cid, settings.value.selectedModelId, c.settings.current(), options()) }) }
    }

    fun editLast(newText: String) {
        val cid = currentConversation.value ?: return
        if (genJob?.isActive == true || newText.isBlank()) return
        genJob = scope.launch { ensureModel({ c.chat.editLastUser(cid, newText.trim(), settings.value.selectedModelId, c.settings.current(), options()) }) }
    }

    /** Tokens que a conversa atual ocuparia no contexto (tokenizador real do modelo carregado). */
    fun refreshContextEstimate() = scope.launch {
        val cid = currentConversation.value
        if (cid == null || c.models.loaded.value == null) { contextEstimate.value = null; return@launch }
        val s = c.settings.current()
        val turns = mutableListOf(PromptBuilder.systemWith(s.systemPrompt,
            if (s.memoryEnabled) c.db.memories().enabled().map { MemoryItem(it.id, it.text) } else emptyList()))
        c.db.messages().list(cid).filter { it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT }.forEach {
            turns += ChatTurn(if (it.role == MessageRole.USER) Role.USER else Role.ASSISTANT, it.content)
        }
        contextEstimate.value = runCatching { c.backend.countPromptTokens(turns) }.getOrNull()
    }

    // ---------------------------------------------------------------- modelos
    fun importModel(uri: Uri) = scope.launch {
        importProgress.value = ImportProgress("…", 0, -1)
        runCatching {
            c.library.importFrom(getApplication<Application>().contentResolver, uri) { importProgress.value = it }
        }.onSuccess { e ->
            toast("Importado: ${e.displayName} (${e.architecture}, ${e.quantization})")
            if (e.architecture == "qwen3" && c.library.cal05() == null) c.library.assignToCal05(e.id)
        }.onFailure { toast("Importação recusada: ${it.message}") }
        importProgress.value = null
    }

    fun assignCal05(id: String) = scope.launch { c.library.assignToCal05(id); toast("Atribuído ao CAL 0.5") }

    fun deleteModel(e: ModelEntity) = scope.launch {
        if (c.models.loaded.value?.entityId == e.id) c.models.unload()
        c.library.delete(e)
        toast("${e.displayName} excluído")
    }

    fun revalidate(e: ModelEntity) = scope.launch {
        runCatching { c.library.revalidate(e) }
            .onSuccess { toast("Arquivo íntegro: ${it.tensorCount} tensores, ${it.quantization}") }
            .onFailure { toast("Arquivo com problema: ${it.message}") }
    }

    fun loadSelected() = scope.launch { ensureModel({ toast("Modelo carregado"); refreshContextEstimate() }) }

    fun unloadModel() = scope.launch { c.models.unload(); contextEstimate.value = null; toast("Modelo descarregado e memória liberada") }

    fun assess(e: ModelEntity, ctx: Int) = c.models.assess(e, ctx)

    // ---------------------------------------------------------------- memórias, ajustes e uso
    fun addMemory(text: String) = scope.launch {
        if (text.isBlank()) return@launch
        val t = System.currentTimeMillis()
        c.db.memories().insert(MemoryEntity(text = text.trim(), createdAt = t, updatedAt = t))
    }
    fun updateMemory(m: MemoryEntity) = scope.launch { c.db.memories().update(m.copy(updatedAt = System.currentTimeMillis())) }
    fun deleteMemory(m: MemoryEntity) = scope.launch { c.db.memories().delete(m) }
    fun updateSettings(block: (AppSettings) -> AppSettings) = scope.launch { c.settings.update(block) }
    fun resetSettings() = scope.launch { c.settings.resetDefaults() }
    fun resetUsage() = scope.launch { c.db.usage().clear(); toast("Histórico de uso zerado") }

    fun refreshDevice() { device.value = c.monitor.snapshot() }
    fun systemInfo(): String = runCatching {
        lab.cal.mobile.inference.LlamaNative.ensureLoaded(getApplication<Application>().applicationInfo.nativeLibraryDir)
        lab.cal.mobile.inference.LlamaNative.systemInfo()
    }.getOrElse { "indisponível: ${it.message}" }
}

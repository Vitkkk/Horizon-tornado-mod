package lab.cal.mobile.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import lab.cal.mobile.inference.BackendState
import lab.cal.mobile.models.ModelKind
import lab.cal.mobile.storage.MessageEntity
import lab.cal.mobile.storage.MessageRole
import lab.cal.mobile.storage.MessageStatus
import lab.cal.mobile.ui.CalViewModel
import lab.cal.mobile.ui.modelTitle
import lab.cal.mobile.ui.theme.CalColors
import java.text.NumberFormat
import java.util.Locale

private val br = Locale("pt", "BR")
fun fmtInt(n: Number): String = NumberFormat.getIntegerInstance(br).format(n)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatScreen(vm: CalViewModel, snack: SnackbarHostState, onMenu: () -> Unit, go: (String) -> Unit) {
    val messages by vm.messages.collectAsState()
    val stream by vm.stream.collectAsState()
    val settings by vm.settings.collectAsState()
    val options by vm.modelOptions.collectAsState()
    val backend by vm.backendState.collectAsState()
    val loaded by vm.loadedModel.collectAsState()
    val estimate by vm.contextEstimate.collectAsState()
    val attachment by vm.pendingAttachment.collectAsState()
    val risk by vm.riskPrompt.collectAsState()
    val currentId by vm.currentConversation.collectAsState()
    val option = options.firstOrNull { it.id == settings.selectedModelId } ?: options.first()
    var input by rememberSaveable { mutableStateOf("") }
    var editing by remember { mutableStateOf<MessageEntity?>(null) }
    val clipboard = LocalClipboardManager.current
    val listState = rememberLazyListState()
    val generating = stream.generating

    val pickText = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(vm::attachText) }
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.toast("${option.title} é um modelo textual: análise de imagem desativada até existir um backend de visão.")
    }
    // segue o FIM da última mensagem: num registro longo do agente, o texto novo fica embaixo
    LaunchedEffect(messages.size, stream.text.length) {
        if (messages.isNotEmpty()) listState.scrollToItem(messages.size - 1, Int.MAX_VALUE)
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            // ---- compositor: fica na bottomBar, então avisos (snackbar) aparecem acima dele e não por cima
            Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)).padding(horizontal = 12.dp, vertical = 8.dp)) {
                attachment?.let { a ->
                    AssistChip(onClick = {}, label = { Text(a.name + if (a.truncated) " (truncado)" else "") },
                        leadingIcon = { Icon(Icons.Outlined.Description, null) },
                        trailingIcon = { IconButton({ vm.pendingAttachment.value = null }, Modifier.size(20.dp)) { Icon(Icons.Outlined.Close, "Remover anexo") } })
                }
                Row(Modifier.fillMaxWidth().border(1.dp, CalColors.Outline, RoundedCornerShape(24.dp)).background(CalColors.Surface, RoundedCornerShape(24.dp))
                    .padding(start = 4.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    var attachMenu by remember { mutableStateOf(false) }
                    Box {
                        IconButton({ attachMenu = true }, enabled = option.capabilities.textFiles) { Icon(Icons.Outlined.AttachFile, "Anexos") }
                        DropdownMenu(attachMenu, { attachMenu = false }) {
                            DropdownMenuItem({ Text("Arquivo de texto ou código") }, {
                                attachMenu = false; pickText.launch(lab.cal.mobile.chat.TextAttachments.MIME_TYPES)
                            }, leadingIcon = { Icon(Icons.Outlined.Description, null) })
                            DropdownMenuItem({ Text(if (option.capabilities.image) "Imagem" else "Imagem (modelo sem visão)") }, {
                                attachMenu = false; pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            }, leadingIcon = { Icon(Icons.Outlined.Image, null) })
                            DropdownMenuItem({ Text("Áudio (sem backend de áudio)") }, {}, enabled = false, leadingIcon = { Icon(Icons.Outlined.Mic, null) })
                        }
                    }
                    TextField(input, { input = it }, Modifier.weight(1f), placeholder = { Text("Mensagem para ${option.title}") }, maxLines = 6,
                        colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent))
                    if (generating) {
                        FilledIconButton({ vm.stop() }, colors = IconButtonDefaults.filledIconButtonColors(containerColor = CalColors.SurfaceHigh)) {
                            Icon(Icons.Outlined.Stop, "Parar geração", tint = CalColors.Lilac)
                        }
                    } else {
                        FilledIconButton({ vm.send(input); input = "" }, enabled = input.isNotBlank() || attachment != null) {
                            Icon(Icons.AutoMirrored.Outlined.Send, "Enviar")
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    var modelMenu by remember { mutableStateOf(false) }
                    Box {
                        AssistChip(onClick = { modelMenu = true }, label = { Text(option.title) }, trailingIcon = { Icon(Icons.Outlined.KeyboardArrowDown, null) })
                        DropdownMenu(modelMenu, { modelMenu = false }) {
                            options.forEach { o ->
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(o.title, color = if (o.kind == ModelKind.PLANNED) CalColors.Muted else CalColors.Ink)
                                            Text(o.subtitle, style = MaterialTheme.typography.labelMedium, color = CalColors.Muted)
                                        }
                                    },
                                    enabled = o.kind != ModelKind.PLANNED,
                                    onClick = { modelMenu = false; vm.selectModel(o) })
                            }
                        }
                    }
                    val webOn = settings.webEnabled && option.capabilities.webSearch
                    val agentOn = settings.agentEnabled && option.capabilities.codeAgent
                    FilterChip(selected = webOn, onClick = { vm.toggleWeb() }, enabled = option.capabilities.webSearch,
                        label = { Text("Web") }, leadingIcon = { Icon(Icons.Outlined.Public, "Busca na web", Modifier.size(16.dp)) })
                    FilterChip(selected = agentOn, onClick = { vm.toggleAgent() }, enabled = option.capabilities.codeAgent,
                        label = { Text("Agente") }, leadingIcon = { Icon(Icons.Outlined.Build, "Modo agente", Modifier.size(16.dp)) })
                }
                val agentOn = settings.agentEnabled && option.capabilities.codeAgent
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.weight(1f))
                    EffortControl(enabled = option.capabilities.reasoningEffort || agentOn, value = settings.effort,
                        note = when {
                            agentOn -> "agente: até ${settings.agentAttempts()} tentativa(s) de corrigir o código"
                            !option.capabilities.reasoningEffort -> "esforço: indisponível neste modelo"
                            else -> null
                        }) { v -> vm.updateSettings { it.copy(effort = v) } }
                }
            }
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            // ---- barra superior
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onMenu) { Icon(Icons.Outlined.Menu, "Conversas e menu") }
                Text(if (currentId == null) "Nova conversa" else messages.firstOrNull { it.role == MessageRole.USER }?.content?.take(40) ?: "Conversa",
                    style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (currentId != null) TextButton({ vm.newConversation() }) { Text("Nova") }
            }
            ContextMeter(
                used = if (generating || stream.lastStats != null && stream.conversationId == currentId) stream.contextUsed else estimate,
                size = loaded?.contextSize ?: settings.contextSize,
                status = if (generating && stream.phase.isNotBlank()) stream.phase else when (val b = backend) {
                    is BackendState.Loading -> "carregando ${option.title}…"
                    is BackendState.Failed -> "falha: ${b.message}"
                    is BackendState.Generating -> stream.phase
                    is BackendState.Ready -> "${option.title} carregado"
                    BackendState.Unloaded -> if (option.available) "${option.title} não carregado (carrega ao enviar)" else "importe o modelo em Modelos"
                },
            )
            // ---- conteúdo
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (currentId == null && messages.isEmpty()) {
                    Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("CAL", style = MaterialTheme.typography.displayLarge, color = CalColors.Lilac)
                        Spacer(Modifier.height(8.dp))
                        Text("What can I build for you?", style = MaterialTheme.typography.headlineSmall, color = CalColors.Muted)
                    }
                } else {
                    LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        items(messages, key = { it.id }) { m ->
                            val isLastAssistant = m.id == messages.lastOrNull { it.role == MessageRole.ASSISTANT }?.id
                            val isLastUser = m.id == messages.lastOrNull { it.role == MessageRole.USER }?.id
                            val shown = if (stream.messageId == m.id && generating) stream.text else m.content
                            MessageItem(m, shown, modelTitle(m.modelId, options), generating && stream.messageId == m.id,
                                onCopy = { clipboard.setText(AnnotatedString(shown)); vm.toast("Copiado") },
                                onRegenerate = if (isLastAssistant && !generating) ({ vm.regenerate() }) else null,
                                onEdit = if (isLastUser && !generating) ({ editing = m }) else null)
                        }
                    }
                }
            }
        }
    }

    editing?.let { m ->
        var text by remember(m.id) { mutableStateOf(m.content) }
        AlertDialog(onDismissRequest = { editing = null }, title = { Text("Editar e regerar") },
            text = { OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), minLines = 3) },
            confirmButton = { TextButton({ vm.editLast(text); editing = null }) { Text("Regerar") } },
            dismissButton = { TextButton({ editing = null }) { Text("Cancelar") } })
    }
    risk?.let { r ->
        val a = r.assessment
        AlertDialog(onDismissRequest = { vm.riskPrompt.value = null },
            title = { Text("Memória pode não ser suficiente") },
            text = {
                Text("Estimativa para ${r.modelTitle} com contexto de ${fmtInt(r.nCtx)} tokens: ~${fmtInt(a.estimate.totalBytes / 1_048_576)} MB " +
                    "(pesos ${fmtInt(a.estimate.weightsBytes / 1_048_576)} MB + KV cache ${fmtInt((a.estimate.kvBytes ?: 0) / 1_048_576)} MB + buffers). " +
                    "Memória livre agora: ${fmtInt(a.availableBytes / 1_048_576)} MB. Isto é uma estimativa, não uma medição." +
                    (a.suggestedContext?.let { "\n\nContexto sugerido: ${fmtInt(it)} tokens." } ?: ""))
            },
            confirmButton = {
                a.suggestedContext?.takeIf { it >= 512 }?.let { ctx -> TextButton({ r.retry(false, ctx) }) { Text("Usar ${fmtInt(ctx)}") } }
            },
            dismissButton = {
                Row {
                    TextButton({ r.retry(true, r.nCtx) }) { Text("Carregar mesmo assim", color = CalColors.Warning) }
                    TextButton({ vm.riskPrompt.value = null }) { Text("Cancelar") }
                }
            })
    }
}

@Composable
private fun ContextMeter(used: Int?, size: Int, status: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth()) {
            Text(status, style = MaterialTheme.typography.labelMedium, color = CalColors.Muted, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(if (used != null) "Contexto: ${fmtInt(used)} / ${fmtInt(size)} tokens" else "Contexto: – / ${fmtInt(size)} tokens",
                style = MaterialTheme.typography.labelMedium, color = if (used != null && used > size * 0.85) CalColors.Warning else CalColors.Muted)
        }
        LinearProgressIndicator(progress = { ((used ?: 0).toFloat() / size).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(top = 4.dp).height(3.dp),
            color = if (used != null && used > size * 0.85) CalColors.Warning else CalColors.Purple, trackColor = CalColors.Outline)
    }
}

@Composable
private fun EffortControl(enabled: Boolean, value: String, note: String?, onChange: (String) -> Unit) {
    val opts = listOf("baixo" to "Baixo", "padrao" to "Padrão", "alto" to "Alto")
    Column(horizontalAlignment = Alignment.End) {
        SingleChoiceSegmentedButtonRow {
            opts.forEachIndexed { i, (k, label) ->
                SegmentedButton(selected = value == k, onClick = { onChange(k) }, enabled = enabled,
                    shape = SegmentedButtonDefaults.itemShape(i, opts.size)) { Text(label, style = MaterialTheme.typography.labelMedium) }
            }
        }
        note?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = CalColors.Muted) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageItem(
    m: MessageEntity, shown: String, model: String, streaming: Boolean,
    onCopy: () -> Unit, onRegenerate: (() -> Unit)?, onEdit: (() -> Unit)?,
) {
    var menu by remember { mutableStateOf(false) }
    if (m.role == MessageRole.NOTICE) {
        Row(verticalAlignment = Alignment.Top) {
            Icon(Icons.Outlined.Info, null, tint = CalColors.Warning, modifier = Modifier.size(16.dp).padding(top = 2.dp))
            Spacer(Modifier.size(6.dp))
            Text(m.content, style = MaterialTheme.typography.bodyMedium, color = CalColors.Muted, fontStyle = FontStyle.Italic)
        }
        return
    }
    val isUser = m.role == MessageRole.USER
    Box {
        Column(
            Modifier.fillMaxWidth().combinedClickable(onClick = {}, onLongClick = { menu = true }),
            horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
        ) {
            val stats = m.statsJson?.let { lab.cal.mobile.inference.LlamaBackend.parseFlatJson(it) }
            val label = if (isUser) "Você" else buildString {
                append(model.ifBlank { "CAL" })
                stats?.get("tps")?.let { append(" · ").append(it.replace('.', ',')).append(" tok/s") }
                if (stats?.get("stop") == "MAX_TOKENS") append(" · cortada no limite de tokens")
                when (m.status) {
                    MessageStatus.CANCELLED -> append(" · interrompida")
                    MessageStatus.INTERRUPTED -> append(" · incompleta (app encerrado)")
                    MessageStatus.ERROR -> append(" · erro")
                }
            }
            Text(label, style = MaterialTheme.typography.labelMedium, color = CalColors.Muted)
            Spacer(Modifier.height(3.dp))
            if (isUser) {
                Column(Modifier.widthIn(max = 520.dp).background(CalColors.SurfaceHigh, RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp))
                    .border(1.dp, CalColors.Outline, RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp)).padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(shown, style = MaterialTheme.typography.bodyLarge)
                    m.attachmentName?.let { Text("📎 $it", style = MaterialTheme.typography.labelMedium, color = CalColors.Lilac) }
                }
            } else {
                MarkdownContent(shown, streaming)
                if (!streaming) SourcesList(m.sourcesJson)    // o modo agente já mostra cada etapa no próprio registro
                AnimatedVisibility(streaming, enter = fadeIn(), exit = fadeOut()) {
                    LinearProgressIndicator(Modifier.padding(top = 6.dp).size(width = 48.dp, height = 2.dp), color = CalColors.Lilac, trackColor = CalColors.Outline)
                }
            }
        }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem({ Text("Copiar") }, { menu = false; onCopy() })
            onRegenerate?.let { r -> DropdownMenuItem({ Text("Regenerar resposta") }, { menu = false; r() }) }
            onEdit?.let { e -> DropdownMenuItem({ Text("Editar e regerar") }, { menu = false; e() }) }
        }
    }
}

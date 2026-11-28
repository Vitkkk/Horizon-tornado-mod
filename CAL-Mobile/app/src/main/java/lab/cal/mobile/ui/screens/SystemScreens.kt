package lab.cal.mobile.ui.screens

import android.annotation.SuppressLint
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.ui.unit.dp
import androidx.compose.material3.RadioButton
import androidx.compose.foundation.clickable
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.webkit.WebViewAssetLoader
import kotlinx.coroutines.delay
import lab.cal.mobile.diagnostics.MemoryEstimator
import lab.cal.mobile.inference.BackendState
import lab.cal.mobile.models.BuiltinModels
import lab.cal.mobile.ui.CalViewModel
import lab.cal.mobile.ui.theme.CalColors
import java.io.ByteArrayInputStream
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun DiagnosticsScreen(vm: CalViewModel, snack: SnackbarHostState, onBack: () -> Unit) {
    val dev by vm.device.collectAsState()
    val backend by vm.backendState.collectAsState()
    val loaded by vm.loadedModel.collectAsState()
    val latest by vm.latestUsage.collectAsState()
    val imported by vm.importedModels.collectAsState()
    val settings by vm.settings.collectAsState()
    val ending by vm.lastEnding.collectAsState()
    var sysInfo by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { while (true) { vm.refreshDevice(); delay(2000) } }
    CalScreen("Diagnóstico", snack, onBack) {
        val d = dev
        Section("Aparelho", "Valores medidos pelo Android") {
            if (d == null) Text("lendo…") else {
                Stat("Modelo", d.device); Stat("Sistema", d.android); Stat("ABIs", d.abis); Stat("Núcleos", d.cores.toString())
                Stat("RAM total", gb(d.totalRam)); Stat("RAM disponível", gb(d.availRam), if (d.lowMemory) CalColors.Danger else CalColors.Ink)
                Stat("Memória do processo (PSS)", if (d.processPssKb >= 0) mb(d.processPssKb * 1024) else "indisponível")
                Stat("Heap nativo alocado", mb(d.nativeHeapBytes)); Stat("Heap Java", mb(d.javaHeapBytes))
                Stat("Bateria", d.batteryPercent?.let { "$it%" } ?: "?"); Stat("Temperatura da bateria", d.batteryTempC?.let { "%.1f °C".format(it) } ?: "?")
                Stat("Estado térmico", d.thermalStatus, if (d.thermalStatus in listOf("normal", "leve")) CalColors.Ink else CalColors.Warning)
                if (d.lowMemory) Text("O Android sinalizou pouca memória. Descarregue o modelo ou reduza o contexto.", color = CalColors.Danger)
            }
        }
        Section("Inferência") {
            Stat("Estado", when (val b = backend) {
                is BackendState.Ready -> "pronto"; is BackendState.Generating -> "gerando"; is BackendState.Loading -> "carregando"
                is BackendState.Failed -> "falhou: ${b.message}"; BackendState.Unloaded -> "nenhum modelo carregado"
            })
            loaded?.let { l ->
                Stat("Contexto configurado", fmtInt(l.contextSize)); Stat("Threads", l.threads.toString()); Stat("Tempo de carregamento", "${fmtInt(l.loadMillis)} ms")
                val e = imported.firstOrNull { it.id == l.entityId }
                e?.let {
                    Stat("Arquivo GGUF", gb(it.sizeBytes))
                    val est = MemoryEstimator.estimate(it.sizeBytes, it.kvBytesPerToken, l.contextSize)
                    Stat("Memória estimada do modelo (estimativa)", "~${mb(est.totalBytes)}")
                    Stat("  · KV cache (estimativa)", est.kvBytes?.let { k -> "~${mb(k)}" } ?: "?")
                }
            }
            latest?.let { Stat("Última velocidade", "%.2f tok/s".format(Locale("pt", "BR"), it.tokensPerSecond)) }
            val e05 = imported.firstOrNull { it.slot == BuiltinModels.CAL05 }
            if (loaded == null && e05 != null && d != null) {
                val a = vm.assess(e05, settings.contextSize)
                Stat("CAL 0.5 com ctx ${fmtInt(settings.contextSize)} (estimativa)", "~${mb(a.estimate.totalBytes)} de ${mb(a.availableBytes)} livres",
                    if (a.estimate.totalBytes > a.availableBytes * 0.6) CalColors.Warning else CalColors.Ink)
            }
        }
        Section("Fim da última resposta", "Como a geração terminou e os últimos tokens, com os especiais visíveis como ⟨id texto⟩") {
            val e = ending
            if (e == null) Text("Ainda não houve geração nesta sessão.", color = CalColors.Muted) else {
                Stat("Motivo", when (e.stopReason) {
                    lab.cal.mobile.inference.StopReason.END_OF_TURN -> "token de fim de turno"
                    lab.cal.mobile.inference.StopReason.STOP_STRING -> "palavra de parada no texto"
                    lab.cal.mobile.inference.StopReason.MAX_TOKENS -> "limite de tokens da resposta"
                    lab.cal.mobile.inference.StopReason.CONTEXT_FULL -> "contexto cheio"
                    lab.cal.mobile.inference.StopReason.CANCELLED -> "interrompida"
                    lab.cal.mobile.inference.StopReason.ERROR -> "erro"
                }, if (e.stopReason == lab.cal.mobile.inference.StopReason.MAX_TOKENS) CalColors.Warning else CalColors.Ink)
                Stat("Tokens gerados", fmtInt(e.generatedTokens))
                Text(e.tail.ifEmpty { "(vazio)" }, color = CalColors.Muted, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
            }
        }
        Section("llama.cpp") {
            TextButton({ sysInfo = vm.systemInfo() }) { Text("Ler informações do sistema (CPU features, backends)") }
            sysInfo?.let { Text(it, color = CalColors.Muted) }
        }
    }
}

@Composable
fun SettingsScreen(vm: CalViewModel, snack: SnackbarHostState, onBack: () -> Unit) {
    val s by vm.settings.collectAsState()
    CalScreen("Ajustes", snack, onBack) {
        Section("Amostragem") {
            SliderRow("Temperatura", s.sampling.temperature, 0f..1.5f, "%.2f") { v -> vm.updateSettings { it.copy(sampling = it.sampling.copy(temperature = v)) } }
            SliderRow("Top-k", s.sampling.topK.toFloat(), 1f..100f, "%.0f") { v -> vm.updateSettings { it.copy(sampling = it.sampling.copy(topK = v.roundToInt())) } }
            SliderRow("Top-p", s.sampling.topP, 0.1f..1f, "%.2f") { v -> vm.updateSettings { it.copy(sampling = it.sampling.copy(topP = v)) } }
            SliderRow("Min-p", s.sampling.minP, 0f..0.5f, "%.2f") { v -> vm.updateSettings { it.copy(sampling = it.sampling.copy(minP = v)) } }
            SliderRow("Penalidade de repetição", s.sampling.repeatPenalty, 1f..2f, "%.2f") { v -> vm.updateSettings { it.copy(sampling = it.sampling.copy(repeatPenalty = v)) } }
        }
        Section("Recursos", "Contexto e threads valem no próximo carregamento do modelo") {
            SliderRow("Tokens máximos por resposta", s.maxNewTokens.toFloat(), 16f..2048f, "%.0f") { v -> vm.updateSettings { it.copy(maxNewTokens = v.roundToInt()) } }
            SliderRow("Contexto (tokens)", s.contextSize.toFloat(), 512f..16384f, "%.0f") { v -> vm.updateSettings { it.copy(contextSize = (v / 256).roundToInt() * 256) } }
            SliderRow("Threads (0 = automático)", s.threads.toFloat(), 0f..8f, "%.0f") { v -> vm.updateSettings { it.copy(threads = v.roundToInt()) } }
        }
        Section("Busca na web", "Só funciona nas mensagens com o botão Web ligado. Só a consulta e as páginas das fontes trafegam; " +
            "a conversa nunca sai do aparelho.") {
            listOf(
                "ddg" to "DuckDuckGo (sem chave)",
                "brave" to "Brave Search API (sua chave)",
                "searxng" to "SearXNG (sua instância)",
            ).forEach { (id, label) ->
                Row(Modifier.fillMaxWidth().clickable { vm.updateSettings { it.copy(webProvider = id) } }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = s.webProvider == id, onClick = { vm.updateSettings { it.copy(webProvider = id) } })
                    Text(label)
                }
            }
            if (s.webProvider == "brave") {
                var key by remember(s.braveKey) { mutableStateOf(s.braveKey) }
                OutlinedTextField(key, { key = it; vm.updateSettings { st -> st.copy(braveKey = it.trim()) } }, Modifier.fillMaxWidth(),
                    label = { Text("Chave da Brave Search API") }, singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
            }
            if (s.webProvider == "searxng") {
                var url by remember(s.searxngUrl) { mutableStateOf(s.searxngUrl) }
                OutlinedTextField(url, { url = it; vm.updateSettings { st -> st.copy(searxngUrl = it.trim()) } }, Modifier.fillMaxWidth(),
                    label = { Text("Endereço (https://…)") }, singleLine = true)
            }
            SwitchRow("Incluir Wikipedia como fonte complementar", s.webWikipedia) { v -> vm.updateSettings { it.copy(webWikipedia = v) } }
            SwitchRow("Usar só fontes confiáveis (oficiais, acadêmicas, imprensa, documentação)", s.webTrustedOnly) { v ->
                vm.updateSettings { it.copy(webTrustedOnly = v) } }
            SliderRow("Fontes por resposta", s.webSources.toFloat(), 1f..5f, "%.0f") { v -> vm.updateSettings { it.copy(webSources = v.roundToInt()) } }
            Text("Mesmo sem o filtro, fontes confiáveis vêm primeiro e redes sociais/fóruns abertos ficam por último.",
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall, color = CalColors.Muted)
        }
        Section("Modo agente (experimental)", "Com o botão Agente ligado, o modelo escreve código JavaScript com testes, o app executa " +
            "numa sandbox isolada (processo separado, sem rede e sem arquivos), devolve os erros ao modelo e ele corrige antes de entregar. " +
            "O controle de esforço define as tentativas: Baixo 1, Padrão 3, Alto 5. Outras linguagens são escritas, mas não executadas.") {
            SliderRow("Tempo limite por execução (s)", s.agentTimeoutSec.toFloat(), 1f..15f, "%.0f") { v -> vm.updateSettings { it.copy(agentTimeoutSec = v.roundToInt()) } }
        }
        Section("Prompt de sistema") {
            var sys by remember(s.systemPrompt) { mutableStateOf(s.systemPrompt) }
            OutlinedTextField(sys, { sys = it; vm.updateSettings { st -> st.copy(systemPrompt = it) } }, Modifier.fillMaxWidth(), minLines = 3)
        }
        TextButton({ vm.resetSettings() }) { Text("Restaurar padrões", color = CalColors.Danger) }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f).padding(end = 8.dp))
        androidx.compose.material3.Switch(checked, onChange)
    }
}

@Composable
private fun SliderRow(label: String, value: Float, range: ClosedFloatingPointRange<Float>, fmt: String, onChange: (Float) -> Unit) {
    var v by remember(value) { mutableFloatStateOf(value) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = CalColors.Muted)
        Text(fmt.format(Locale.US, v))
    }
    Slider(v, { v = it }, valueRange = range, onValueChangeFinished = { onChange(v) })
}

/**
 * CAL BORN 0.1: o HTML original (motor JavaScript que lê os mesmos pesos do .catrobat) roda numa
 * WebView isolada: só arquivos do próprio APK via WebViewAssetLoader, sem acesso a arquivos,
 * sem ponte JavaScript e sem rede (o app nem tem a permissão INTERNET).
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun BornScreen(onBack: () -> Unit) {
    androidx.compose.material3.Scaffold(
        containerColor = androidx.compose.material3.MaterialTheme.colorScheme.background,
        topBar = {
            androidx.compose.material3.TopAppBar(
                title = { Text("CAL BORN 0.1 · experimental") },
                navigationIcon = {
                    androidx.compose.material3.IconButton(onBack) {
                        androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.AutoMirrored.Outlined.ArrowBack, "Voltar")
                    }
                },
                colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(
                    containerColor = androidx.compose.material3.MaterialTheme.colorScheme.background),
            )
        },
    ) { pad ->
        AndroidView(modifier = Modifier.fillMaxSize().padding(pad), factory = { ctx ->
            val loader = WebViewAssetLoader.Builder().addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(ctx)).build()
            WebView(ctx).apply {
                settings.javaScriptEnabled = true      // o motor do BORN é JavaScript
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.domStorageEnabled = false
                settings.setGeolocationEnabled(false)
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
                        loader.shouldInterceptRequest(request.url)
                            ?: WebResourceResponse("text/plain", "utf-8", 403, "Bloqueado", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                }
                loadUrl("https://appassets.androidplatform.net/assets/born/index.html")
            }
        }, onRelease = { it.destroy() })
    }
}

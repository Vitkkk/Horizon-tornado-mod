package lab.cal.mobile.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import lab.cal.mobile.inference.BackendState
import lab.cal.mobile.models.BuiltinModels
import lab.cal.mobile.models.MemoryRisk
import lab.cal.mobile.storage.ModelEntity
import lab.cal.mobile.ui.CalViewModel
import lab.cal.mobile.ui.theme.CalColors

@Composable
fun ModelsScreen(vm: CalViewModel, snack: SnackbarHostState, onBack: () -> Unit) {
    val imported by vm.importedModels.collectAsState()
    val progress by vm.importProgress.collectAsState()
    val loaded by vm.loadedModel.collectAsState()
    val backend by vm.backendState.collectAsState()
    val settings by vm.settings.collectAsState()
    var deleting by remember { mutableStateOf<ModelEntity?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(vm::importModel) }

    CalScreen("Modelos", snack, onBack) {
        Section("Importar GGUF", "Escolha um arquivo .gguf (ex.: CAL-0.5-Q4_K_M.gguf). Ele é copiado para o armazenamento privado do app " +
            "em blocos de 1 MB — o arquivo nunca é carregado inteiro na RAM — e validado (assinatura, metadados, tensores, truncamento).") {
            Button({ picker.launch(arrayOf("*/*")) }, enabled = progress == null) { Text("Importar GGUF…") }
            progress?.let { p ->
                Text("Copiando ${p.name}: ${mb(p.copied)}${if (p.total > 0) " de ${mb(p.total)}" else ""}", color = CalColors.Muted)
                if (p.total > 0) LinearProgressIndicator(progress = { p.copied.toFloat() / p.total }, Modifier.fillMaxWidth().padding(top = 4.dp))
                else LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
            }
        }
        val cal05 = imported.firstOrNull { it.slot == BuiltinModels.CAL05 }
        Section("CAL 0.5", "LLM conversacional · Qwen3-1.7B-Base + QLoRA · backend llama.cpp (GGUF)") {
            if (cal05 == null) Text("Nenhum GGUF atribuído. Gere-o com tools/export_cal05 e importe aqui.", color = CalColors.Warning)
            else ModelFacts(cal05)
            Stat("Estado", when (val b = backend) {
                is BackendState.Ready -> if (loaded?.entityId == cal05?.id) "carregado (contexto ${fmtInt(b.info.contextSize)}, ${fmtInt(b.info.loadMillis)} ms)" else "outro modelo carregado"
                is BackendState.Generating -> "gerando"
                is BackendState.Loading -> "carregando…"
                is BackendState.Failed -> "falhou: ${b.message}"
                BackendState.Unloaded -> "não carregado"
            })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ vm.updateSettings { it.copy(selectedModelId = BuiltinModels.CAL05) }; vm.loadSelected() }, enabled = cal05 != null) { Text("Carregar") }
                OutlinedButton({ vm.unloadModel() }, enabled = loaded != null) { Text("Descarregar") }
            }
            cal05?.let { e ->
                val a = vm.assess(e, settings.contextSize)
                Text("Estimativa (não medição) com contexto ${fmtInt(settings.contextSize)}: ~${mb(a.estimate.totalBytes)}; livre agora: ${mb(a.availableBytes)}",
                    color = when (a.risk) { MemoryRisk.OK -> CalColors.Muted; MemoryRisk.WARNING -> CalColors.Warning; MemoryRisk.HIGH -> CalColors.Danger })
                if (a.risk != MemoryRisk.OK) Text("Reduza o contexto em Ajustes antes de carregar${a.suggestedContext?.let { " (sugerido: ${fmtInt(it)})" } ?: ""}.", color = CalColors.Warning)
            }
        }
        Section("CAL BORN 0.1", "Experimental · 33.728 parâmetros · implementação HTML original em WebView isolada (sem rede, sem ponte JS)") {
            Text("Usa a própria interface do BORN. Conversas e tokens do BORN não entram no histórico nem no CAL Usage nesta versão.", color = CalColors.Muted)
        }
        Section("CAL 1.0", "Agente de programação (~32B) · Em desenvolvimento") {
            Text("Indisponível. Nenhuma resposta é simulada em nome dele.", color = CalColors.Muted)
        }
        Section("Biblioteca", "${imported.size} GGUF importado(s)") {
            if (imported.isEmpty()) Text("Vazia.", color = CalColors.Muted)
            imported.forEach { e ->
                Text(e.displayName + if (e.slot == BuiltinModels.CAL05) "  · CAL 0.5" else "", color = CalColors.Ink)
                ModelFacts(e)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (e.slot != BuiltinModels.CAL05) TextButton({ vm.assignCal05(e.id) }) { Text("Usar como CAL 0.5") }
                    TextButton({ vm.updateSettings { it.copy(selectedModelId = if (e.slot == BuiltinModels.CAL05) BuiltinModels.CAL05 else e.id) }; vm.loadSelected() }) { Text("Carregar") }
                    TextButton({ vm.revalidate(e) }) { Text("Verificar") }
                    TextButton({ deleting = e }) { Text("Excluir", color = CalColors.Danger) }
                }
            }
        }
    }
    deleting?.let { e ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Excluir modelo?") },
            text = { Text("O registro e o arquivo de ${mb(e.sizeBytes)} (${e.originalName}) serão apagados do armazenamento do app.") },
            confirmButton = { TextButton({ vm.deleteModel(e); deleting = null }) { Text("Excluir", color = CalColors.Danger) } },
            dismissButton = { TextButton({ deleting = null }) { Text("Cancelar") } })
    }
}

@Composable
private fun ModelFacts(e: ModelEntity) {
    Stat("Arquitetura", e.architecture)
    Stat("Quantização", e.quantization)
    Stat("Tamanho do arquivo", gb(e.sizeBytes))
    Stat("Parâmetros (contados nos tensores)", params(e.paramCount))
    e.contextLength?.let { Stat("Contexto de treino", fmtInt(it)) }
    e.kvBytesPerToken?.let { Stat("KV cache por token (f16, estimado)", "${fmtInt(it / 1024)} KB") }
    Stat("Template de chat", if (e.hasChatTemplate) "presente" else "ausente (formato genérico)")
}

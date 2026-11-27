package lab.cal.mobile.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import lab.cal.mobile.settings.Budget
import lab.cal.mobile.storage.MemoryEntity
import lab.cal.mobile.storage.UsageTotals
import lab.cal.mobile.ui.CalViewModel
import lab.cal.mobile.ui.modelTitle
import lab.cal.mobile.ui.theme.CalColors

@Composable
fun MemoryScreen(vm: CalViewModel, snack: SnackbarHostState, onBack: () -> Unit) {
    val memories by vm.memories.collectAsState()
    val settings by vm.settings.collectAsState()
    var draft by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<MemoryEntity?>(null) }
    var deleting by remember { mutableStateOf<MemoryEntity?>(null) }
    CalScreen("Memória", snack, onBack) {
        Section("Memórias persistentes", "Informações que VOCÊ salva. O app não cria recordações sozinho. As ativas entram no " +
            "prompt de sistema até 25% do contexto (${fmtInt(settings.contextSize / 4)} tokens); o que não couber é omitido com aviso no chat.") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Usar memória nas conversas", Modifier.weight(1f))
                Switch(settings.memoryEnabled, { on -> vm.updateSettings { it.copy(memoryEnabled = on) } })
            }
        }
        Section("Adicionar") {
            OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), placeholder = { Text("Ex.: Prefiro respostas curtas e exemplos em Kotlin.") }, minLines = 2)
            Button({ vm.addMemory(draft); draft = "" }, enabled = draft.isNotBlank(), modifier = Modifier.padding(top = 6.dp)) { Text("Salvar memória") }
        }
        Section("Salvas", "${memories.count { it.enabled }} ativa(s) de ${memories.size}") {
            if (memories.isEmpty()) Text("Nenhuma memória salva.", color = CalColors.Muted)
            memories.forEach { m ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(m.text, Modifier.weight(1f), color = if (m.enabled) CalColors.Ink else CalColors.Muted)
                    Switch(m.enabled, { vm.updateMemory(m.copy(enabled = it)) })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton({ editing = m }) { Text("Editar") }
                    TextButton({ deleting = m }) { Text("Excluir", color = CalColors.Danger) }
                }
            }
        }
    }
    editing?.let { m ->
        var text by remember(m.id) { mutableStateOf(m.text) }
        AlertDialog(onDismissRequest = { editing = null }, title = { Text("Editar memória") },
            text = { OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), minLines = 2) },
            confirmButton = { TextButton({ vm.updateMemory(m.copy(text = text.trim())); editing = null }, enabled = text.isNotBlank()) { Text("Salvar") } },
            dismissButton = { TextButton({ editing = null }) { Text("Cancelar") } })
    }
    deleting?.let { m ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Excluir memória?") }, text = { Text(m.text) },
            confirmButton = { TextButton({ vm.deleteMemory(m); deleting = null }) { Text("Excluir", color = CalColors.Danger) } },
            dismissButton = { TextButton({ deleting = null }) { Text("Cancelar") } })
    }
}

@Composable
fun UsageScreen(vm: CalViewModel, snack: SnackbarHostState, onBack: () -> Unit) {
    val settings by vm.settings.collectAsState()
    val latest by vm.latestUsage.collectAsState()
    val conv by vm.conversationTotals.collectAsState()
    val session by vm.sessionTotals.collectAsState()
    val today by vm.todayTotals.collectAsState()
    val total by vm.allTotals.collectAsState()
    val byModel by vm.byModel.collectAsState()
    val options by vm.modelOptions.collectAsState()
    var confirmReset by remember { mutableStateOf(false) }
    CalScreen("CAL Usage", snack, onBack) {
        Text("Contagens feitas pelo tokenizador real do modelo carregado (não por palavras). Tudo é local: os limites abaixo " +
            "controlam recursos do aparelho, não há cobrança.", color = CalColors.Muted)
        Section("Última geração") {
            val l = latest
            if (l == null) Text("Ainda não houve geração.", color = CalColors.Muted) else {
                Stat("Modelo", modelTitle(l.modelId, options))
                Stat("Tokens de entrada (prompt)", "${fmtInt(l.inputTokens)} (${fmtInt(l.reusedTokens)} reaproveitados do cache)")
                Stat("Tokens gerados", fmtInt(l.outputTokens))
                Stat("Velocidade", "%.2f tok/s".format(java.util.Locale("pt", "BR"), l.tokensPerSecond))
                Stat("Tempo até o 1º token", "${fmtInt(l.ttftMs)} ms")
                Stat("Duração total", "%.1f s".format(java.util.Locale("pt", "BR"), l.durationMs / 1000.0))
                Stat("Contexto utilizado", "${fmtInt(l.contextUsed)} / ${fmtInt(l.contextSize)} tokens")
                LinearProgressIndicator(progress = { (l.contextUsed.toFloat() / l.contextSize).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(vertical = 4.dp))
                Stat("Motivo da parada", l.stopReason)
            }
        }
        Section("Acumulados (histórico)", "Quantidade já consumida — diferente dos limites") {
            Totals("Conversa atual", conv)
            Totals("Sessão (desde que o app abriu)", session)
            Totals("Hoje", today)
            Totals("Total", total)
            byModel.forEach { r -> Stat("Total · ${modelTitle(r.modelId, options)}", "${fmtInt(r.inputTokens)} entrada · ${fmtInt(r.outputTokens)} gerados") }
        }
        Section("Limites", "Limite de resposta = por mensagem · Contexto = janela do modelo · Orçamentos = soma de tokens gerados") {
            NumberRow("Tokens máximos por resposta", settings.maxNewTokens.toLong()) { v -> vm.updateSettings { it.copy(maxNewTokens = v.toInt()) } }
            NumberRow("Contexto (tokens, aplicado ao recarregar)", settings.contextSize.toLong()) { v -> vm.updateSettings { it.copy(contextSize = v.toInt()) } }
            BudgetRow("Orçamento por sessão", settings.sessionBudget, session.outputTokens) { b -> vm.updateSettings { it.copy(sessionBudget = b) } }
            BudgetRow("Orçamento diário", settings.dailyBudget, today.outputTokens) { b -> vm.updateSettings { it.copy(dailyBudget = b) } }
            BudgetRow("Orçamento total", settings.totalBudget, total.outputTokens) { b -> vm.updateSettings { it.copy(totalBudget = b) } }
            TextButton({ confirmReset = true }) { Text("Zerar histórico de uso", color = CalColors.Danger) }
        }
    }
    if (confirmReset) AlertDialog(onDismissRequest = { confirmReset = false }, title = { Text("Zerar histórico de uso?") },
        text = { Text("Apaga os registros de tokens (sessão, diário, total e por modelo). As conversas não são apagadas.") },
        confirmButton = { TextButton({ vm.resetUsage(); confirmReset = false }) { Text("Zerar", color = CalColors.Danger) } },
        dismissButton = { TextButton({ confirmReset = false }) { Text("Cancelar") } })
}

@Composable
private fun Totals(label: String, t: UsageTotals) =
    Stat(label, "${fmtInt(t.inputTokens)} entrada · ${fmtInt(t.outputTokens)} gerados · ${fmtInt(t.inputTokens + t.outputTokens)} total")

@Composable
private fun NumberRow(label: String, value: Long, onSet: (Long) -> Unit) {
    var text by remember(value) { mutableStateOf(value.toString()) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = CalColors.Muted)
        OutlinedTextField(text, { t -> text = t.filter(Char::isDigit).take(9); text.toLongOrNull()?.let(onSet) },
            Modifier.weight(0.6f), singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    }
}

@Composable
private fun BudgetRow(label: String, b: Budget, used: Long, onChange: (Budget) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("$label${if (b.enabled) " (usado ${fmtInt(used)})" else " (desativado)"}", Modifier.weight(1f), color = CalColors.Muted)
        Switch(b.enabled, { onChange(b.copy(enabled = it)) })
    }
    if (b.enabled) {
        NumberRow("Limite de tokens gerados", b.tokens) { onChange(b.copy(tokens = it)) }
        LinearProgressIndicator(progress = { (used.toFloat() / b.tokens).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().padding(vertical = 4.dp),
            color = if (used >= b.tokens) CalColors.Danger else CalColors.Purple)
    }
}

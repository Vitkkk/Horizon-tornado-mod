package lab.cal.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import lab.cal.mobile.models.BuiltinModels
import lab.cal.mobile.storage.ConversationRow
import lab.cal.mobile.ui.screens.BornScreen
import lab.cal.mobile.ui.screens.ChatScreen
import lab.cal.mobile.ui.screens.DiagnosticsScreen
import lab.cal.mobile.ui.screens.MemoryScreen
import lab.cal.mobile.ui.screens.ModelsScreen
import lab.cal.mobile.ui.screens.SettingsScreen
import lab.cal.mobile.ui.screens.UsageScreen

@Composable
fun CalRoot(vm: CalViewModel) {
    val nav = rememberNavController()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    // o aviso mais novo substitui o anterior (avisos enfileirados ficavam desatualizados)
    LaunchedEffect(Unit) { vm.events.collectLatest { snack.currentSnackbarData?.dismiss(); snack.showSnackbar(it) } }
    LaunchedEffect(Unit) { vm.navEvents.collect { nav.navigate(it) { launchSingleTop = true } } }
    fun go(route: String) { scope.launch { drawer.close() }; nav.navigate(route) { launchSingleTop = true } }

    ModalNavigationDrawer(drawerState = drawer, drawerContent = {
        ModalDrawerSheet(drawerContainerColor = MaterialTheme.colorScheme.surface) {
            DrawerContent(vm, onOpen = { id -> vm.openConversation(id); go("chat") }, onNew = { vm.newConversation(); go("chat") }, go = ::go)
        }
    }) {
        NavHost(nav, startDestination = "chat") {
            composable("chat") { ChatScreen(vm, snack, onMenu = { scope.launch { drawer.open() } }, go = ::go) }
            composable("models") { ModelsScreen(vm, snack, onBack = { nav.popBackStack() }) }
            composable("memory") { MemoryScreen(vm, snack, onBack = { nav.popBackStack() }) }
            composable("usage") { UsageScreen(vm, snack, onBack = { nav.popBackStack() }) }
            composable("diagnostics") { DiagnosticsScreen(vm, snack, onBack = { nav.popBackStack() }) }
            composable("settings") { SettingsScreen(vm, snack, onBack = { nav.popBackStack() }) }
            composable("born") { BornScreen(onBack = { nav.popBackStack() }) }
        }
    }
}

@Composable
private fun DrawerContent(vm: CalViewModel, onOpen: (Long) -> Unit, onNew: () -> Unit, go: (String) -> Unit) {
    val convs by vm.conversations.collectAsState()
    val query by vm.searchQuery.collectAsState()
    val filter by vm.modelFilter.collectAsState()
    val options by vm.modelOptions.collectAsState()
    var renaming by remember { mutableStateOf<ConversationRow?>(null) }
    var deleting by remember { mutableStateOf<ConversationRow?>(null) }
    // Uma única lista rolável: em telas baixas nada fica com altura zero (a lista de conversas
    // ficava espremida pelos itens fixos quando usava weight(1f)).
    LazyColumn(Modifier.fillMaxHeight(), contentPadding = PaddingValues(16.dp)) {
        item {
            Text("CAL", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.secondary)
            Text("Coding Agents Locally", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
            NavigationDrawerItem(icon = { Icon(Icons.Outlined.Add, null) }, label = { Text("Nova conversa") }, selected = false, onClick = onNew)
            NavigationDrawerItem(icon = { Icon(Icons.Outlined.Storage, null) }, label = { Text("Modelos") }, selected = false, onClick = { go("models") })
            NavigationDrawerItem(icon = { Icon(Icons.Outlined.Psychology, null) }, label = { Text("Memória") }, selected = false, onClick = { go("memory") })
            NavigationDrawerItem(icon = { Icon(Icons.Outlined.BarChart, null) }, label = { Text("CAL Usage") }, selected = false, onClick = { go("usage") })
            NavigationDrawerItem(icon = { Icon(Icons.Outlined.Memory, null) }, label = { Text("Diagnóstico") }, selected = false, onClick = { go("diagnostics") })
            NavigationDrawerItem(icon = { Icon(Icons.Outlined.Settings, null) }, label = { Text("Ajustes") }, selected = false, onClick = { go("settings") })
            NavigationDrawerItem(icon = { Icon(Icons.Outlined.Science, null) }, label = { Text("CAL BORN 0.1 (experimental)") }, selected = false, onClick = { go("born") })
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text("Conversas", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 6.dp))
            OutlinedTextField(query, { vm.searchQuery.value = it }, Modifier.fillMaxWidth(), placeholder = { Text("Pesquisar conversas") }, singleLine = true)
            Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(filter == null, { vm.modelFilter.value = null }, { Text("Todos") })
                options.filter { it.available && it.kind == lab.cal.mobile.models.ModelKind.GGUF }.take(2).forEach { o ->
                    FilterChip(filter == o.id, { vm.modelFilter.value = o.id }, { Text(o.title) })
                }
            }
            if (convs.isEmpty()) Text(if (query.isBlank()) "Nenhuma conversa ainda." else "Nada encontrado.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(convs, key = { it.id }) { c ->
            var menu by remember { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                NavigationDrawerItem(
                    modifier = Modifier.weight(1f),
                    icon = { Icon(Icons.AutoMirrored.Outlined.Chat, null) },
                    label = {
                        Column {
                            Text(c.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${modelTitle(c.modelId, options)} · ${c.messageCount} msgs", style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    selected = false, onClick = { onOpen(c.id) })
                Box0 {
                    IconButton({ menu = true }) { Icon(Icons.Outlined.MoreVert, "Opções") }
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem({ Text("Renomear") }, { menu = false; renaming = c })
                        DropdownMenuItem({ Text("Excluir") }, { menu = false; deleting = c })
                    }
                }
            }
        }
    }
    renaming?.let { r ->
        var title by remember(r.id) { mutableStateOf(r.title) }
        AlertDialog(onDismissRequest = { renaming = null }, title = { Text("Renomear conversa") },
            text = { OutlinedTextField(title, { title = it }, singleLine = true) },
            confirmButton = { TextButton({ vm.rename(r.id, title); renaming = null }) { Text("Salvar") } },
            dismissButton = { TextButton({ renaming = null }) { Text("Cancelar") } })
    }
    deleting?.let { d ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Excluir conversa?") },
            text = { Text("\"${d.title}\" e todas as suas mensagens serão apagadas deste aparelho.") },
            confirmButton = { TextButton({ vm.delete(d.id); deleting = null }) { Text("Excluir", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ deleting = null }) { Text("Cancelar") } })
    }
}

@Composable
private fun Box0(content: @Composable () -> Unit) = androidx.compose.foundation.layout.Box { content() }

fun modelTitle(id: String?, options: List<lab.cal.mobile.models.ModelOption>): String =
    when (id) {
        null -> ""
        BuiltinModels.CAL05 -> "CAL 0.5"
        else -> options.firstOrNull { it.id == id }?.title ?: "modelo importado"
    }

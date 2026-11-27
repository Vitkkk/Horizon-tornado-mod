package lab.cal.mobile.ui.screens

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import lab.cal.mobile.ui.theme.CalColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CalScreen(title: String, snack: SnackbarHostState?, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { snack?.let { SnackbarHost(it) } },
        topBar = {
            TopAppBar(title = { Text(title) },
                navigationIcon = { IconButton(onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Voltar") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background))
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp), content = content)
    }
}

@Composable
fun Section(title: String, subtitle: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).border(1.dp, CalColors.Outline, RoundedCornerShape(16.dp)).padding(14.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, color = CalColors.Lilac)
        subtitle?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = CalColors.Muted) }
        Spacer(Modifier.height(6.dp))
        content()
    }
}

@Composable
fun Stat(label: String, value: String, valueColor: Color = CalColors.Ink) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(label, Modifier.weight(1f).padding(end = 12.dp), color = CalColors.Muted, style = MaterialTheme.typography.bodyMedium)
        Text(value, Modifier.widthIn(max = 220.dp), color = valueColor, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.End)
    }
}

fun mb(bytes: Long): String = "${fmtInt(bytes / 1_048_576)} MB"
fun gb(bytes: Long): String = "%.2f GB".format(java.util.Locale("pt", "BR"), bytes / 1_073_741_824.0)
fun params(n: Long): String = when {
    n >= 1_000_000_000 -> "%.2f B".format(java.util.Locale("pt", "BR"), n / 1e9)
    n >= 1_000_000 -> "%.1f M".format(java.util.Locale("pt", "BR"), n / 1e6)
    else -> fmtInt(n)
}

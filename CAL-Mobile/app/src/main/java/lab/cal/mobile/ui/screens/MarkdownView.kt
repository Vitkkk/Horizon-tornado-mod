package lab.cal.mobile.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.ClickableText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import lab.cal.mobile.chat.Markdown
import lab.cal.mobile.chat.MdBlock
import lab.cal.mobile.chat.MdInline
import lab.cal.mobile.ui.theme.CalColors
import lab.cal.mobile.util.Json
import lab.cal.mobile.util.bool
import lab.cal.mobile.util.list
import lab.cal.mobile.util.num
import lab.cal.mobile.util.str
import lab.cal.mobile.web.Trust
import lab.cal.mobile.web.WebContext

private val CodeBackground = androidx.compose.ui.graphics.Color(0xFF0A0810)

/** Resposta do assistente em Markdown: código em caixas com botão Copiar, títulos, listas, negrito. */
@Composable
fun MarkdownContent(text: String, streaming: Boolean = false) {
    val blocks = remember(text) { Markdown.parse(text) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (blocks.isEmpty() && streaming) Text("…", color = CalColors.Muted)
        for (b in blocks) {
            when (b) {
                is MdBlock.Paragraph -> InlineText(b.text, MaterialTheme.typography.bodyLarge)
                is MdBlock.Heading -> InlineText(b.text, when (b.level) {
                    1 -> MaterialTheme.typography.titleLarge
                    2 -> MaterialTheme.typography.titleMedium
                    else -> MaterialTheme.typography.titleSmall
                }.copy(fontWeight = FontWeight.SemiBold, color = CalColors.Lilac))
                is MdBlock.ListItem -> Row(Modifier.padding(start = (b.indent * 14).dp)) {
                    Text(if (b.marker.first().isDigit()) b.marker else "•", color = CalColors.Lilac,
                        style = MaterialTheme.typography.bodyLarge, modifier = Modifier.width(22.dp))
                    InlineText(b.text, MaterialTheme.typography.bodyLarge)
                }
                is MdBlock.Quote -> Row {
                    Spacer(Modifier.width(3.dp).height(20.dp).background(CalColors.Purple))
                    Spacer(Modifier.width(8.dp))
                    InlineText(b.text, MaterialTheme.typography.bodyLarge.copy(color = CalColors.Muted, fontStyle = FontStyle.Italic))
                }
                is MdBlock.Code -> CodeBox(b.language, b.code, writing = streaming && !b.closed)
                MdBlock.Rule -> HorizontalDivider(Modifier.padding(vertical = 4.dp), color = CalColors.Outline)
            }
        }
    }
}

@Composable
private fun InlineText(text: String, style: TextStyle) {
    val uri = LocalUriHandler.current
    val annotated = remember(text) {
        buildAnnotatedString {
            for (p in Markdown.inlines(text)) {
                when (p) {
                    is MdInline.Plain -> append(p.text)
                    is MdInline.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(p.text) }
                    is MdInline.Italic -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(p.text) }
                    is MdInline.InlineCode -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = CodeBackground,
                        color = CalColors.Lilac, fontSize = 14.sp)) { append(" ${p.text} ") }
                    is MdInline.Link -> {
                        pushStringAnnotation("url", p.url)
                        withStyle(SpanStyle(color = CalColors.Lilac, textDecoration = TextDecoration.Underline)) { append(p.text) }
                        pop()
                    }
                }
            }
        }
    }
    val hasLinks = annotated.getStringAnnotations("url", 0, annotated.length).isNotEmpty()
    if (hasLinks) {
        @Suppress("DEPRECATION")
        ClickableText(annotated, style = style.copy(color = if (style.color == androidx.compose.ui.graphics.Color.Unspecified) CalColors.Ink else style.color)) { off ->
            annotated.getStringAnnotations("url", off, off).firstOrNull()?.let { runCatching { uri.openUri(it.item) } }
        }
    } else {
        Text(annotated, style = style, color = if (style.color == androidx.compose.ui.graphics.Color.Unspecified) CalColors.Ink else style.color)
    }
}

/** Caixa de código: linguagem, botão Copiar, rolagem horizontal e texto selecionável. */
@Composable
fun CodeBox(language: String, code: String, writing: Boolean = false) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1500); copied = false } }
    Column(
        Modifier.fillMaxWidth()
            .border(1.dp, CalColors.Outline, RoundedCornerShape(12.dp))
            .background(CodeBackground, RoundedCornerShape(12.dp)),
    ) {
        Row(Modifier.fillMaxWidth().background(CalColors.SurfaceHigh, RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp))
            .padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(language.ifBlank { "código" } + if (writing) " · escrevendo…" else "", style = MaterialTheme.typography.labelMedium,
                color = CalColors.Muted, modifier = Modifier.weight(1f))
            TextButton(onClick = { clipboard.setText(AnnotatedString(code)); copied = true }, enabled = code.isNotEmpty()) {
                Icon(if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy, null, Modifier.size(16.dp), tint = CalColors.Lilac)
                Spacer(Modifier.width(4.dp))
                Text(if (copied) "Copiado" else "Copiar", style = MaterialTheme.typography.labelMedium, color = CalColors.Lilac)
            }
        }
        SelectionContainer {
            Text(code.ifEmpty { " " }, Modifier.horizontalScroll(rememberScrollState()).padding(12.dp),
                fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 18.sp, color = CalColors.Ink, softWrap = false)
        }
    }
}

/** Fontes da busca na web usadas na resposta; tocar abre no navegador. */
@Composable
fun SourcesList(sourcesJson: String?) {
    val sources = remember(sourcesJson) { WebContext.parseSources(sourcesJson) }
    if (sources.isEmpty()) return
    val uri = LocalUriHandler.current
    Column(Modifier.fillMaxWidth().padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("Fontes", style = MaterialTheme.typography.labelMedium, color = CalColors.Muted)
        for (s in sources) {
            Row(Modifier.fillMaxWidth().clickable { runCatching { uri.openUri(s.url) } }.padding(vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("[${s.n}]", style = MaterialTheme.typography.labelMedium, color = CalColors.Lilac, modifier = Modifier.width(30.dp))
                Column(Modifier.weight(1f)) {
                    Text(s.title.ifBlank { s.domain }, style = MaterialTheme.typography.bodySmall, color = CalColors.Ink, maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Text(s.domain + " · fonte " + s.trust.label + (s.published?.let { " · $it" } ?: ""),
                        style = MaterialTheme.typography.labelSmall,
                        color = when (s.trust) { Trust.HIGH -> CalColors.Lilac; Trust.LOW -> CalColors.Warning; else -> CalColors.Muted })
                }
            }
        }
    }
}

/** Etapas do modo agente: cada tentativa, o resultado dos testes e o código executado. */
@Composable
fun AgentSteps(agentJson: String?) {
    val data = remember(agentJson) { agentJson?.let { runCatching { Json.parse(it) }.getOrNull() } } ?: return
    val steps = data.list("steps")
    if (steps.isEmpty()) return
    var open by remember(agentJson) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = 6.dp).border(1.dp, CalColors.Outline, RoundedCornerShape(10.dp))) {
        Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("Etapas do agente (${steps.size})", style = MaterialTheme.typography.labelLarge, color = CalColors.Lilac, modifier = Modifier.weight(1f))
            Icon(if (open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, if (open) "Recolher" else "Expandir", tint = CalColors.Muted)
        }
        if (open) {
            for (s in steps) {
                HorizontalDivider(color = CalColors.Outline)
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val r = (s as? Map<*, *>)?.get("result")
                    val attempt = s.num("attempt")?.toInt() ?: 0
                    val summary = when {
                        r == null -> s.str("note") ?: "sem execução"
                        r.str("unavailable") != null -> "não executado: ${r.str("unavailable")}"
                        r.bool("timedOut") == true -> "tempo esgotado"
                        r.str("error") != null -> "erro: ${r.str("error")}"
                        r.bool("ok") == true -> {
                            val passed = r.num("passed")?.toInt() ?: 0
                            val asserts = r.num("assertions")?.toInt() ?: 0
                            if (passed > 0) "✅ $passed teste(s) passaram" else if (asserts > 0) "✅ $asserts verificação(ões) passaram" else "rodou sem erros, mas sem testes"
                        }
                        else -> "❌ ${r.num("failed")?.toInt() ?: 0} teste(s) falharam"
                    }
                    Text("Tentativa $attempt — $summary" + (r?.num("ms")?.let { " (${it.toLong()} ms)" } ?: ""),
                        style = MaterialTheme.typography.bodySmall, color = CalColors.Ink)
                    r?.list("tests")?.filter { it.bool("ok") != true }?.take(4)?.forEach { t ->
                        Text("  • ${t.str("name")}: ${t.str("error") ?: "falhou"}", style = MaterialTheme.typography.labelSmall, color = CalColors.Warning)
                    }
                    r?.list("logs")?.take(4)?.forEach { l ->
                        Text("  > $l", style = MaterialTheme.typography.labelSmall, color = CalColors.Muted, fontFamily = FontFamily.Monospace)
                    }
                    s.str("code")?.let { CodeBox("${(data.str("language") ?: "código").lowercase()} · tentativa $attempt", it) }
                }
            }
        }
    }
}

package lab.cal.mobile.chat

/** Blocos de Markdown que o chat sabe desenhar. */
sealed interface MdBlock {
    data class Paragraph(val text: String) : MdBlock
    data class Heading(val level: Int, val text: String) : MdBlock
    data class ListItem(val text: String, val marker: String, val indent: Int) : MdBlock
    data class Quote(val text: String) : MdBlock
    data class Code(val language: String, val code: String, val closed: Boolean) : MdBlock
    data object Rule : MdBlock
}

/** Trechos com estilo dentro de um parágrafo. */
sealed interface MdInline {
    data class Plain(val text: String) : MdInline
    data class Bold(val text: String) : MdInline
    data class Italic(val text: String) : MdInline
    data class InlineCode(val text: String) : MdInline
    data class Link(val text: String, val url: String) : MdInline
}

/**
 * Parser pequeno de Markdown para respostas de modelos: blocos de código cercados (``` ou ~~~),
 * inclusive um bloco ainda aberto durante o streaming, títulos, listas, citações, regras e
 * negrito/itálico/código/links dentro do texto.
 */
object Markdown {
    private val fenceOpen = Regex("^\\s{0,3}(`{3,}|~{3,})\\s*([A-Za-z0-9_#+.\\-]*)\\s*$")
    private val heading = Regex("^\\s{0,3}(#{1,6})\\s+(.+?)\\s*#*\\s*$")
    private val listItem = Regex("^(\\s*)([-*+•]|\\d{1,3}[.)])\\s+(.*)$")
    private val rule = Regex("^\\s{0,3}([-*_])(\\s*\\1){2,}\\s*$")
    private val quote = Regex("^\\s{0,3}>\\s?(.*)$")

    fun parse(text: String): List<MdBlock> {
        val out = mutableListOf<MdBlock>()
        val para = StringBuilder()
        fun flush() {
            if (para.isNotBlank()) out += MdBlock.Paragraph(para.toString().trim('\n').trimEnd())
            para.setLength(0)
        }
        val lines = text.replace("\r\n", "\n").split('\n')
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val open = fenceOpen.matchEntire(line) ?: inlineFence(line)?.let { (before, m) ->
                // "Aqui está:```js" — texto antes da cerca na mesma linha
                if (before.isNotBlank()) para.append(before).append('\n')
                m
            }
            if (open != null) {
                flush()
                val marker = open.groupValues[1]
                val lang = open.groupValues[2].lowercase()
                val code = StringBuilder()
                var closed = false
                var reopen = false
                i++
                while (i < lines.size) {
                    val l = lines[i]
                    val t = l.trim()
                    if (t.length >= marker.length && t.all { it == marker[0] }) { closed = true; break }
                    // "```javascript" dentro de um bloco: modelos usam como "fecha este e abre outro".
                    // Fecha aqui sem consumir a linha; ela abre o próximo bloco na volta do laço externo.
                    if (t.startsWith(marker) && fenceOpen.matchEntire(l)?.groupValues?.get(2)?.isNotEmpty() == true) {
                        closed = true
                        reopen = true
                        break
                    }
                    if (l.trimEnd().endsWith(marker) && t.length > marker.length) {
                        // "return x;```" — cerca de fechamento grudada no fim da linha
                        if (code.isNotEmpty()) code.append('\n')
                        code.append(l.trimEnd().removeSuffix(marker).trimEnd())
                        closed = true
                        break
                    }
                    if (code.isNotEmpty()) code.append('\n')
                    code.append(l)
                    i++
                }
                out += MdBlock.Code(lang, code.toString().trimEnd('\n'), closed)
                if (!reopen) i++
                continue
            }
            when {
                line.isBlank() -> flush()
                rule.matches(line) -> { flush(); out += MdBlock.Rule }
                heading.matches(line) -> {
                    flush()
                    val m = heading.matchEntire(line)!!
                    out += MdBlock.Heading(m.groupValues[1].length, m.groupValues[2])
                }
                listItem.matches(line) -> {
                    flush()
                    val m = listItem.matchEntire(line)!!
                    out += MdBlock.ListItem(m.groupValues[3], m.groupValues[2], m.groupValues[1].length / 2)
                }
                quote.matches(line) -> {
                    flush()
                    val text = quote.matchEntire(line)!!.groupValues[1]
                    val prev = out.lastOrNull()
                    // linhas ">" seguidas formam um único painel (o modo agente usa isso para a execução dos testes)
                    if (prev is MdBlock.Quote && i > 0 && quote.matches(lines[i - 1])) out[out.lastIndex] = MdBlock.Quote(prev.text + "\n" + text)
                    else out += MdBlock.Quote(text)
                }
                else -> para.append(line).append('\n')
            }
            i++
        }
        flush()
        return out
    }

    private fun inlineFence(line: String): Pair<String, MatchResult>? {
        val idx = line.indexOf("```")
        if (idx <= 0) return null
        val m = fenceOpen.matchEntire(line.substring(idx)) ?: return null
        return line.substring(0, idx) to m
    }

    /** Blocos de código da resposta (usado pelo modo agente). */
    fun codeBlocks(text: String): List<MdBlock.Code> = parse(text).filterIsInstance<MdBlock.Code>()

    private val inline = Regex(
        "`([^`\\n]+)`" +                                  // 1 código
            "|\\*\\*(.+?)\\*\\*" +                         // 2 negrito
            "|__(.+?)__" +                                 // 3 negrito
            "|(?<![\\w*])\\*(?![\\s*])(.+?)(?<![\\s*])\\*(?![\\w*])" + // 4 itálico
            "|(?<!\\w)_(?![\\s_])(.+?)(?<![\\s_])_(?!\\w)" + // 5 itálico
            "|\\[([^\\]\\n]+)]\\((https?://[^)\\s]+)\\)"   // 6,7 link
    )

    fun inlines(text: String): List<MdInline> {
        val out = mutableListOf<MdInline>()
        var last = 0
        for (m in inline.findAll(text)) {
            if (m.range.first > last) out += MdInline.Plain(text.substring(last, m.range.first))
            val g = m.groupValues
            out += when {
                g[1].isNotEmpty() -> MdInline.InlineCode(g[1])
                g[2].isNotEmpty() -> MdInline.Bold(g[2])
                g[3].isNotEmpty() -> MdInline.Bold(g[3])
                g[4].isNotEmpty() -> MdInline.Italic(g[4])
                g[5].isNotEmpty() -> MdInline.Italic(g[5])
                else -> MdInline.Link(g[6], g[7])
            }
            last = m.range.last + 1
        }
        if (last < text.length) out += MdInline.Plain(text.substring(last))
        return out
    }
}

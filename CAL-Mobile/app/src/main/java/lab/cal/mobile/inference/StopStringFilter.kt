package lab.cal.mobile.inference

/**
 * Corta a resposta na primeira palavra de parada que aparecer como TEXTO (quando o modelo escreve
 * "<|im_end|>" em pedaços em vez de emitir o token especial). Segura o final que ainda pode ser o
 * começo de uma palavra de parada, para que "<|im_e" nunca chegue à tela.
 */
class StopStringFilter(private val stops: List<String>) {
    private val text = StringBuilder()
    private var emitted = 0

    /** true depois que uma palavra de parada foi encontrada; nada mais deve ser gerado. */
    var stopped = false
        private set

    /** Recebe um pedaço gerado e devolve o texto que já pode ser exibido. */
    fun push(piece: String): String {
        if (stopped) return ""
        text.append(piece)
        val cut = stops.mapNotNull { s -> text.indexOf(s).takeIf { it >= 0 } }.minOrNull()
        if (cut != null) {
            stopped = true
            return take(cut)
        }
        return take(text.length - heldBack())
    }

    /** Fim da geração sem palavra de parada: libera o que estava retido. */
    fun flush(): String = if (stopped) "" else take(text.length)

    private fun take(end: Int): String {
        if (end <= emitted) return ""
        val out = text.substring(emitted, end)
        emitted = end
        return out
    }

    /** Tamanho do maior final do texto que é prefixo de alguma palavra de parada. */
    private fun heldBack(): Int {
        var best = 0
        for (s in stops) {
            val max = minOf(s.length - 1, text.length - emitted)
            for (k in max downTo 1) {
                if (k <= best) break
                if (text.regionMatches(text.length - k, s, 0, k)) { best = k; break }
            }
        }
        return best
    }
}

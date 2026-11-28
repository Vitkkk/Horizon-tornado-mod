package lab.cal.mobile.util

/**
 * JSON mínimo (objeto -> Map, lista -> List, número -> Double, string, boolean, null), sem depender
 * do org.json do Android, para a mesma lógica rodar nos testes da JVM.
 */
object Json {
    class ParseException(msg: String) : Exception(msg)

    fun parse(text: String): Any? {
        val p = Parser(text)
        p.ws()
        val v = p.value()
        p.ws()
        if (p.i != text.length) throw ParseException("conteúdo extra na posição ${p.i}")
        return v
    }

    fun encode(v: Any?): String = StringBuilder().also { write(it, v) }.toString()

    fun quote(s: String): String = StringBuilder().also { writeString(it, s) }.toString()

    private fun write(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is String -> writeString(sb, v)
            is Boolean -> sb.append(v)
            is Int, is Long -> sb.append(v)
            is Number -> {
                val d = v.toDouble()
                if (d == Math.floor(d) && !d.isInfinite() && Math.abs(d) < 1e15) sb.append(d.toLong()) else sb.append(d)
            }
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, value) in v) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString()); sb.append(':'); write(sb, value)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (x in v) { if (!first) sb.append(','); first = false; write(sb, x) }
                sb.append(']')
            }
            else -> writeString(sb, v.toString())
        }
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                ' ' -> sb.append("\\u2028")
                ' ' -> sb.append("\\u2029")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }

    private class Parser(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun fail(msg: String): Nothing = throw ParseException("$msg na posição $i")

        fun value(): Any? {
            if (i >= s.length) fail("fim inesperado")
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> if (c == '-' || c.isDigit()) num() else fail("caractere inesperado '$c'")
            }
        }

        fun lit(word: String, v: Any?): Any? {
            if (!s.startsWith(word, i)) fail("esperado $word")
            i += word.length
            return v
        }

        fun num(): Double {
            val start = i
            if (s[i] == '-') i++
            while (i < s.length && (s[i].isDigit() || s[i] in ".eE+-")) i++
            return s.substring(start, i).toDoubleOrNull() ?: fail("número inválido")
        }

        fun str(): String {
            i++
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) fail("string sem fim")
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) fail("escape sem fim")
                        when (val e = s[i++]) {
                            'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000c')
                            'u' -> {
                                if (i + 4 > s.length) fail("escape \\u incompleto")
                                sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4
                            }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        fun arr(): List<Any?> {
            i++
            val out = ArrayList<Any?>()
            ws()
            if (i < s.length && s[i] == ']') { i++; return out }
            while (true) {
                ws(); out += value(); ws()
                if (i >= s.length) fail("lista sem fim")
                when (s[i++]) { ',' -> continue; ']' -> return out; else -> fail("esperado , ou ]") }
            }
        }

        fun obj(): Map<String, Any?> {
            i++
            val out = LinkedHashMap<String, Any?>()
            ws()
            if (i < s.length && s[i] == '}') { i++; return out }
            while (true) {
                ws()
                if (i >= s.length || s[i] != '"') fail("esperada chave")
                val k = str(); ws()
                if (i >= s.length || s[i] != ':') fail("esperado :")
                i++; ws()
                out[k] = value(); ws()
                if (i >= s.length) fail("objeto sem fim")
                when (s[i++]) { ',' -> continue; '}' -> return out; else -> fail("esperado , ou }") }
            }
        }
    }
}

/** Atalhos de leitura tolerantes para mapas vindos de [Json.parse]. */
@Suppress("UNCHECKED_CAST")
fun Any?.obj(key: String): Map<String, Any?>? = (this as? Map<String, Any?>)?.get(key) as? Map<String, Any?>
@Suppress("UNCHECKED_CAST")
fun Any?.list(key: String): List<Any?> = ((this as? Map<String, Any?>)?.get(key) as? List<Any?>).orEmpty()
@Suppress("UNCHECKED_CAST")
fun Any?.str(key: String): String? = (this as? Map<String, Any?>)?.get(key)?.let { if (it is String) it else null }
@Suppress("UNCHECKED_CAST")
fun Any?.num(key: String): Double? = ((this as? Map<String, Any?>)?.get(key) as? Number)?.toDouble()
@Suppress("UNCHECKED_CAST")
fun Any?.bool(key: String): Boolean? = (this as? Map<String, Any?>)?.get(key) as? Boolean

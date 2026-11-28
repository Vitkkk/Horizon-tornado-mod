package lab.cal.mobile.web

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.Charset

class HttpResponse(val code: Int, val body: String, val contentType: String?, val finalUrl: String)

/**
 * Cliente HTTP mínimo (HttpURLConnection) para a busca: só http/https, tempo limite, tamanho máximo
 * e detecção de charset. Não envia cookies nem dados da conversa: só a URL pedida.
 * [allowLocal] = false recusa endereços da rede local (um resultado de busca não deve levar o app
 * a acessar o roteador ou outro aparelho da casa).
 */
class HttpFetcher(
    private val userAgent: String = DEFAULT_UA,
    private val timeoutMs: Int = 10_000,
    private val allowLocal: Boolean = false,
) {
    suspend fun get(url: String, headers: Map<String, String> = emptyMap(), maxBytes: Int = 1_500_000): HttpResponse =
        request("GET", url, headers, null, maxBytes)

    suspend fun postForm(url: String, form: Map<String, String>, headers: Map<String, String> = emptyMap(), maxBytes: Int = 1_500_000): HttpResponse {
        val body = form.entries.joinToString("&") { (k, v) -> enc(k) + "=" + enc(v) }
        return request("POST", url, headers + ("Content-Type" to "application/x-www-form-urlencoded"), body.toByteArray(), maxBytes)
    }

    private suspend fun request(method: String, url: String, headers: Map<String, String>, body: ByteArray?, maxBytes: Int): HttpResponse =
        withContext(Dispatchers.IO) {
            checkUrl(url)
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = method
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.instanceFollowRedirects = true
                conn.useCaches = false
                conn.setRequestProperty("User-Agent", userAgent)
                conn.setRequestProperty("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.6")
                if (!headers.containsKey("Accept")) conn.setRequestProperty("Accept", "text/html,application/json;q=0.9,*/*;q=0.5")
                headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                if (body != null) {
                    conn.doOutput = true
                    conn.outputStream.use { it.write(body) }
                }
                val code = conn.responseCode
                val stream = (if (code >= 400) conn.errorStream else conn.inputStream) ?: throw IOException("HTTP $code sem corpo")
                val bytes = stream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    while (out.size() < maxBytes) {
                        val n = input.read(buf, 0, minOf(buf.size, maxBytes - out.size()))
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
                val ct = conn.contentType
                HttpResponse(code, decode(bytes, ct), ct, conn.url.toString())
            } finally {
                conn.disconnect()
            }
        }

    private fun checkUrl(url: String) {
        val uri = runCatching { URI(url) }.getOrElse { throw IOException("URL inválida: $url") }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") throw IOException("esquema não permitido: $scheme")
        val host = uri.host ?: throw IOException("URL sem host: $url")
        if (!allowLocal && isLocalHost(host)) throw IOException("endereço da rede local bloqueado: $host")
    }

    companion object {
        const val DEFAULT_UA = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36 CAL-Mobile/0.2"

        fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

        /** localhost, IPs privados/link-local e nomes .local (sem resolver DNS de nomes públicos). */
        fun isLocalHost(host: String): Boolean {
            val h = host.lowercase().trim('[', ']')
            if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".internal")) return true
            val isIpLiteral = h.matches(Regex("^[0-9.]+$")) || h.contains(':')
            if (!isIpLiteral) return false
            val a = runCatching { InetAddress.getByName(h) }.getOrNull() ?: return true
            return a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress || a.isAnyLocalAddress ||
                (a.address.size == 16 && (a.address[0].toInt() and 0xfe) == 0xfc)   // IPv6 ULA fc00::/7
        }

        fun decode(bytes: ByteArray, contentType: String?): String {
            val fromHeader = contentType?.let { Regex("charset=([\\w.\\-]+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1) }
            val fromMeta = if (fromHeader == null) {
                val head = String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1)
                Regex("<meta[^>]+charset=[\"']?([\\w.\\-]+)", RegexOption.IGNORE_CASE).find(head)?.groupValues?.get(1)
            } else null
            val cs = runCatching { Charset.forName(fromHeader ?: fromMeta ?: "UTF-8") }.getOrDefault(Charsets.UTF_8)
            return String(bytes, cs)
        }
    }
}

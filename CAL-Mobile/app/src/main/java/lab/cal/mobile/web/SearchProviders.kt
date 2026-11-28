package lab.cal.mobile.web

import lab.cal.mobile.util.Json
import lab.cal.mobile.util.list
import lab.cal.mobile.util.num
import lab.cal.mobile.util.obj
import lab.cal.mobile.util.str
import org.jsoup.Jsoup
import java.io.IOException
import java.net.URLDecoder

/** Um resultado de busca. [content] vem preenchido quando o provedor já entrega o texto (ex.: Wikipedia). */
data class SearchHit(
    val title: String,
    val url: String,
    val snippet: String,
    val provider: String,
    val rank: Int,
    val content: String? = null,
)

interface SearchProvider {
    val id: String
    val label: String
    suspend fun search(query: String, max: Int): List<SearchHit>
}

class SearchException(msg: String) : IOException(msg)

private fun checkOk(r: HttpResponse, what: String) {
    if (r.code == 429) throw SearchException("$what limitou as buscas (HTTP 429). Tente de novo em alguns minutos.")
    if (r.code !in 200..299) throw SearchException("$what respondeu HTTP ${r.code}")
}

/** DuckDuckGo, versão HTML (sem chave). */
class DuckDuckGoProvider(private val http: HttpFetcher, private val endpoint: String = "https://html.duckduckgo.com/html/") : SearchProvider {
    override val id = "ddg"
    override val label = "DuckDuckGo"

    override suspend fun search(query: String, max: Int): List<SearchHit> {
        val r = http.postForm(endpoint, mapOf("q" to query, "kl" to "br-pt"))
        checkOk(r, label)
        val hits = parse(r.body, max)
        if (hits.isEmpty() && r.body.contains("anomaly", ignoreCase = true)) throw SearchException("$label pediu verificação anti-robô; tente outro provedor em Ajustes")
        return hits
    }

    companion object {
        fun parse(html: String, max: Int): List<SearchHit> {
            val doc = Jsoup.parse(html)
            val out = mutableListOf<SearchHit>()
            for (res in doc.select("div.result, div.web-result")) {
                if (res.hasClass("result--ad") || res.select(".badge--ad").isNotEmpty()) continue
                val a = res.selectFirst("a.result__a") ?: continue
                val url = realUrl(a.attr("href")) ?: continue
                if (out.any { it.url == url }) continue
                out += SearchHit(a.text().trim(), url, res.selectFirst(".result__snippet")?.text()?.trim().orEmpty(), "ddg", out.size + 1)
                if (out.size >= max) break
            }
            return out
        }

        /** Links do DuckDuckGo passam por //duckduckgo.com/l/?uddg=<url real>. */
        fun realUrl(href: String): String? {
            val h = if (href.startsWith("//")) "https:$href" else href
            val m = Regex("[?&]uddg=([^&]+)").find(h)
            val u = if (m != null) URLDecoder.decode(m.groupValues[1], "UTF-8") else h
            return u.takeIf { it.startsWith("http://") || it.startsWith("https://") }?.takeUnless { it.contains("duckduckgo.com/y.js") }
        }
    }
}

/** Wikipedia (API oficial, sem chave). Já devolve a introdução dos artigos como texto. */
class WikipediaProvider(private val http: HttpFetcher, private val lang: String = "pt") : SearchProvider {
    override val id = "wikipedia"
    override val label = "Wikipedia"

    override suspend fun search(query: String, max: Int): List<SearchHit> {
        val url = "https://$lang.wikipedia.org/w/api.php?action=query&format=json&formatversion=2&generator=search" +
            "&gsrsearch=${HttpFetcher.enc(query)}&gsrlimit=$max&prop=extracts%7Cinfo&exintro=1&explaintext=1&exlimit=$max&inprop=url"
        val r = http.get(url, mapOf("Accept" to "application/json"))
        checkOk(r, label)
        return parse(r.body, lang)
    }

    companion object {
        fun parse(json: String, lang: String = "pt"): List<SearchHit> {
            val pages = Json.parse(json).obj("query").list("pages")
            return pages.mapNotNull { p ->
                val title = p.str("title") ?: return@mapNotNull null
                val url = p.str("fullurl") ?: "https://$lang.wikipedia.org/wiki/${HttpFetcher.enc(title.replace(' ', '_'))}"
                val extract = p.str("extract")?.trim().orEmpty()
                SearchHit(title, url, extract.take(240), "wikipedia", p.num("index")?.toInt() ?: 99, extract.takeIf { it.isNotBlank() })
            }.sortedBy { it.rank }
        }
    }
}

/** Brave Search API (exige a chave do próprio usuário). */
class BraveProvider(private val http: HttpFetcher, private val apiKey: String) : SearchProvider {
    override val id = "brave"
    override val label = "Brave Search"

    override suspend fun search(query: String, max: Int): List<SearchHit> {
        if (apiKey.isBlank()) throw SearchException("informe a chave da Brave Search API em Ajustes")
        val r = http.get("https://api.search.brave.com/res/v1/web/search?q=${HttpFetcher.enc(query)}&count=$max",
            mapOf("Accept" to "application/json", "X-Subscription-Token" to apiKey))
        if (r.code == 401 || r.code == 403 || r.code == 422) throw SearchException("$label recusou a chave (HTTP ${r.code})")
        checkOk(r, label)
        return parse(r.body)
    }

    companion object {
        fun parse(json: String): List<SearchHit> =
            Json.parse(json).obj("web").list("results").mapIndexedNotNull { i, x ->
                val url = x.str("url") ?: return@mapIndexedNotNull null
                SearchHit(stripTags(x.str("title").orEmpty()), url, stripTags(x.str("description").orEmpty()), "brave", i + 1)
            }
    }
}

/** Instância SearXNG do usuário (formato JSON precisa estar habilitado nela). */
class SearxngProvider(private val http: HttpFetcher, private val baseUrl: String) : SearchProvider {
    override val id = "searxng"
    override val label = "SearXNG"

    override suspend fun search(query: String, max: Int): List<SearchHit> {
        if (baseUrl.isBlank()) throw SearchException("informe o endereço da sua instância SearXNG em Ajustes")
        val r = http.get("${baseUrl.trimEnd('/')}/search?q=${HttpFetcher.enc(query)}&format=json&language=pt-BR",
            mapOf("Accept" to "application/json"))
        if (r.code == 403) throw SearchException("$label recusou o formato JSON (habilite 'json' em search.formats na instância)")
        checkOk(r, label)
        return parse(r.body).take(max)
    }

    companion object {
        fun parse(json: String): List<SearchHit> =
            Json.parse(json).list("results").mapIndexedNotNull { i, x ->
                val url = x.str("url") ?: return@mapIndexedNotNull null
                SearchHit(x.str("title").orEmpty().trim(), url, x.str("content").orEmpty().trim(), "searxng", i + 1)
            }
    }
}

internal fun stripTags(s: String): String = Jsoup.parse(s).text()

/** Texto legível de uma página: corpo do artigo, sem menus, scripts e rodapés. */
object PageReader {
    data class Page(val title: String, val text: String, val published: String?)

    fun extract(html: String, baseUri: String, maxChars: Int): Page {
        val doc = Jsoup.parse(html, baseUri)
        val published = sequenceOf(
            "meta[property=article:published_time]", "meta[name=article:published_time]", "meta[property=og:updated_time]",
            "meta[name=date]", "meta[itemprop=datePublished]", "time[datetime]",
        ).mapNotNull { sel -> doc.selectFirst(sel)?.let { it.attr("content").ifBlank { it.attr("datetime") } } }
            .firstOrNull { it.isNotBlank() }?.take(10)
        doc.select("script, style, noscript, svg, nav, header, footer, aside, form, iframe, button, select, template, " +
            "[role=navigation], [aria-hidden=true], .advertisement, .ads, .cookie, .newsletter, .share, .related").remove()
        val root = doc.selectFirst("article") ?: doc.selectFirst("main") ?: doc.selectFirst("[role=main]") ?: doc.body()
            ?: return Page(doc.title(), "", published)
        val sb = StringBuilder()
        for (el in root.select("h1, h2, h3, p, li, pre, blockquote, td")) {
            val t = el.text().trim()
            val isHeading = el.tagName() in setOf("h1", "h2", "h3")
            if (t.isEmpty() || (!isHeading && t.length < 40 && el.tagName() != "pre")) continue
            if (sb.contains(t)) continue
            sb.append(t).append('\n')
            if (sb.length > maxChars * 2) break
        }
        var text = sb.toString().trim()
        if (text.isEmpty()) text = root.text().trim()
        return Page(doc.title().trim(), cut(text, maxChars), published)
    }

    /** Corta em [max] caracteres, preferindo terminar no fim de uma frase. */
    fun cut(text: String, max: Int): String {
        if (text.length <= max) return text
        val window = text.substring(0, max)
        val end = maxOf(window.lastIndexOf(". "), window.lastIndexOf(".\n"), window.lastIndexOf("\n"))
        return (if (end > max * 0.6) window.substring(0, end + 1) else window).trim() + " […]"
    }
}

package lab.cal.mobile.web

import java.net.URI

/** Confiabilidade estimada de uma fonte, pelo domínio. É uma heurística, não uma checagem de fatos. */
enum class Trust(val label: String, val score: Int) {
    HIGH("confiável", 3),
    MEDIUM("geral", 1),
    LOW("baixa", -2),
}

/**
 * Prioriza fontes oficiais, acadêmicas, enciclopédias, agências de notícias e veículos de imprensa
 * estabelecidos e documentação técnica oficial; rebaixa redes sociais, fóruns abertos e sites de
 * conteúdo gerado sem revisão.
 */
object SourceTrust {
    private val highSuffixes = listOf(
        ".gov", ".gov.br", ".jus.br", ".leg.br", ".mil.br", ".mp.br", ".def.br", ".edu", ".edu.br", ".gov.pt", ".gov.uk",
        ".ac.uk", ".gc.ca", ".gov.au", ".edu.au", ".europa.eu", ".int", ".un.org", ".ac.jp", ".go.jp",
    )
    private val highDomains = setOf(
        // enciclopédias e referência
        "wikipedia.org", "wikimedia.org", "britannica.com", "dicio.com.br", "michaelis.uol.com.br",
        // ciência e saúde
        "nature.com", "science.org", "sciencedirect.com", "springer.com", "nejm.org", "thelancet.com", "bmj.com", "cell.com",
        "arxiv.org", "scielo.br", "scielo.org", "pubmed.ncbi.nlm.nih.gov", "who.int", "paho.org", "fiocruz.br", "butantan.gov.br",
        "mayoclinic.org", "nasa.gov", "esa.int", "noaa.gov",
        // agências e imprensa
        "reuters.com", "apnews.com", "afp.com", "bbc.com", "bbc.co.uk", "g1.globo.com", "oglobo.globo.com", "folha.uol.com.br",
        "estadao.com.br", "valor.globo.com", "cnnbrasil.com.br", "agenciabrasil.ebc.com.br", "nexojornal.com.br", "uol.com.br",
        "publico.pt", "rtp.pt", "dw.com", "elpais.com", "nytimes.com", "theguardian.com", "washingtonpost.com", "ft.com",
        "economist.com", "bloomberg.com", "lupa.uol.com.br", "aosfatos.org",
        // documentação técnica oficial
        "developer.mozilla.org", "developer.android.com", "android.com", "docs.python.org", "python.org", "kotlinlang.org",
        "learn.microsoft.com", "docs.oracle.com", "docs.github.com", "w3.org", "whatwg.org", "ietf.org", "rfc-editor.org",
        "nodejs.org", "react.dev", "go.dev", "rust-lang.org", "doc.rust-lang.org", "postgresql.org", "sqlite.org", "git-scm.com",
        "ecma-international.org", "tc39.es", "cppreference.com", "docs.kernel.org", "isocpp.org",
        // estatística e dados públicos
        "ibge.gov.br", "worldbank.org", "imf.org", "oecd.org", "data.un.org",
    )
    private val lowDomains = setOf(
        "facebook.com", "instagram.com", "tiktok.com", "twitter.com", "x.com", "threads.net", "kwai.com", "pinterest.com",
        "pinterest.com.br", "quora.com", "brainly.com.br", "brainly.com", "answers.com", "blogspot.com", "wordpress.com",
        "medium.com", "tumblr.com", "wattpad.com", "whatsapp.com", "telegram.org", "t.me", "linktr.ee", "scribd.com",
        "slideshare.net", "studocu.com", "passeidireto.com",
    )

    fun host(url: String): String = runCatching { URI(url).host?.lowercase()?.removePrefix("www.") }.getOrNull().orEmpty()

    fun rate(url: String): Trust {
        val h = host(url)
        if (h.isEmpty()) return Trust.LOW
        if (matches(h, lowDomains)) return Trust.LOW
        // "gov.br" (de www.gov.br) também conta, não só subdomínios como "saude.gov.br"
        if (matches(h, highDomains) || highSuffixes.any { h.endsWith(it) || h == it.removePrefix(".") }) return Trust.HIGH
        return Trust.MEDIUM
    }

    private fun matches(h: String, set: Set<String>) = set.any { d -> h == d || h.endsWith(".$d") }
}

package de.venice.kinogo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.net.URI
import java.net.URLEncoder

class KinogoProvider : MainAPI() {
    override var mainUrl = "https://kinogo.gs"
    override var name = "Kinogo"
    override val hasMainPage = true
    override var lang = "ru"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "/" to "Neuheiten",
        "/films/" to "Filme",
        "/serial-online/" to "Serien"
    )

    private val allohaApi = "https://api.alloha.tv/"
    private val ua =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    /** Collaps-Balancer. Einer davon ist fast immer aus DE erreichbar. */
    private val embedMirrors = listOf(
        "ortified.ws", "datavex.ws", "corevia.ws", "embess.ws", "nextembed.ws",
        "embr.ws", "topdbltj.ws", "delivembd.ws", "hostemb.ws", "loadbox.ws",
        "getcodes.ws", "strvid.ws", "framprox.ws", "embprox.ws", "bedemp2.ws"
    )

    /** Leerer Eintrag = direkter Abruf. */
    private val proxies = listOf(
        "",
        "https://api.codetabs.com/v1/proxy?quest=",
        "https://corsproxy.io/?url=",
        "https://api.allorigins.win/raw?url=",
        "https://cors.eu.org/"
    )

    private fun headers() = mapOf(
        "User-Agent" to ua,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "ru-RU,ru;q=0.9,en;q=0.8"
    )

    private fun embedHeaders(referer: String) = mapOf(
        "User-Agent" to ua,
        "Referer" to referer,
        "Origin" to mainUrl
    )

    private fun origin(url: String): String = runCatching {
        val u = URI(url)
        "${u.scheme}://${u.host}/"
    }.getOrDefault("$mainUrl/")

    private fun absolutize(raw: String, base: String): String? {
        val v = raw.trim()
        if (v.isEmpty()) return null
        if (v.startsWith("http://") || v.startsWith("https://")) return v
        if (v.startsWith("//")) return "https:$v"
        if (v.startsWith("data:")) return null
        return runCatching { URI(base).resolve(v).toString() }.getOrNull()
    }

    private fun viaProxy(proxy: String, url: String): String = when {
        proxy.isEmpty() -> url
        proxy.endsWith("?quest=") -> proxy + URLEncoder.encode(url, "UTF-8")
        proxy.endsWith("?url=") -> proxy + URLEncoder.encode(url, "UTF-8")
        else -> proxy + url
    }

    private fun withEpisode(url: String, season: Int, episode: Int): String {
        if (season <= 0 || episode <= 0) return url
        val sep = if (url.contains("?")) "&" else "?"
        return "$url${sep}season=$season&episode=$episode"
    }

    private fun isGeoBlocked(html: String): Boolean {
        if (html.length < 200) return true
        val low = html.lowercase()
        if (low.contains("недоступен в вашем регионе")) return true
        if (low.contains("доступ ограничен")) return true
        if (low.contains("geo") && low.contains("block")) return true
        return false
    }

    // ---------- Startseite & Suche ----------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = fetchList(request.data, page)
        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        return fetchList("/?do=search&subaction=search&story=$encoded", 1)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    private suspend fun fetchList(path: String, page: Int): List<SearchResponse> {
        for (candidate in candidates(path, page)) {
            val doc = getDoc(candidate) ?: continue
            val items = parseCards(doc, candidate)
            if (items.isNotEmpty()) return items
        }
        return emptyList()
    }

    private fun candidates(path: String, page: Int): List<String> {
        val out = LinkedHashSet<String>()
        val clean = path.trimEnd('/')
        val base = absolutize(path, "$mainUrl/")
        if (base != null) {
            out.add(if (page > 1) "$mainUrl$clean/page/$page/" else base)
            out.add(base)
        }
        if (clean.isNotEmpty() && clean != "/") out.add("$mainUrl$clean/")
        out.add("$mainUrl/")
        return out.toList()
    }

    private suspend fun getDoc(url: String): Document? = runCatching {
        app.get(url, referer = "$mainUrl/", headers = headers()).document
    }.getOrNull()

    private fun parseCards(doc: Document, base: String): List<SearchResponse> {
        val out = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()

        val pool = doc.select(
            "div.shortstory a[href], div.shortstory2 a[href], div.shortstory3 a[href], " +
                "div.movie-item a[href], article a[href], a[href$='.html']"
        )

        for (a in pool) {
            val href = absolutize(a.attr("href"), base) ?: continue
            if (!href.startsWith("http")) continue
            if (!href.contains

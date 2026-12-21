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
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "/" to "Neuheiten",
        "/films/" to "Filme",
        "/serial-online/" to "Serien"
    )

    private val ua =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    /** Balancer-Hosts. Einer davon ist aus DE praktisch immer erreichbar. */
    private val embedMirrors = listOf(
        "ortified.ws", "datavex.ws", "corevia.ws", "embess.ws", "nextembed.ws",
        "embr.ws", "topdbltj.ws", "delivembd.ws", "hostemb.ws", "loadbox.ws",
        "getcodes.ws", "strvid.ws", "framprox.ws", "embprox.ws", "bedemp2.ws"
    )

    /** Leerer Eintrag = direkter Abruf. */
    private val proxies = listOf(
        "",
        "https://api.codetabs.com/v1/proxy?quest=",
        "https://api.allorigins.win/raw?url=",
        "https://cors.eu.org/"
    )

    private fun headers(ref: String? = null): Map<String, String> {
        val map = mutableMapOf<String, String>()
        map["User-Agent"] = ua
        map["Accept"] = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        map["Accept-Language"] = "ru-RU,ru;q=0.9,en;q=0.8"
        if (!ref.isNullOrBlank()) {
            map["Referer"] = ref
            map["Origin"] = origin(ref)
        }
        return map
    }

    private fun origin(url: String): String = runCatching {
        val u = URI(url)
        "${u.scheme}://${u.host}/"
    }.getOrDefault("$mainUrl/")

    private fun absolutize(raw: String, base: String): String? {
        val v = raw.trim().replace("\\/", "/")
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
        if (Regex("""[?&]season=""").containsMatchIn(url)) return url
        val sep = if (url.indexOf('?') >= 0) "&" else "?"
        return "$url${sep}season=$season&episode=$episode"
    }

    private fun isGeoBlocked(html: String): Boolean {
        if (html.length < 160) return true
        val low = html.lowercase()
        if (low.indexOf("заблокирован") >= 0) return true
        if (low.indexOf("недоступен в вашем регионе") >= 0) return true
        if (low.indexOf("доступ ограничен") >= 0) return true
        if (low.indexOf("geo") >= 0 && low.indexOf("block") >= 0) return true
        return false
    }

    private fun mirrorSwap(url: String): List<String> {
        val out = mutableListOf<String>()
        out.add(url)
        val host = runCatching { URI(url).host }.getOrDefault("")
        if (host.isBlank()) return out
        for (m in embedMirrors) {
            if (host == m || host == "api.$m" || host.endsWith(".$m")) continue
            out.add(url.replaceFirst(host, "api.$m"))
        }
        return out
    }

    private fun qualityOf(key: String): Int {
        val low = key.lowercase()
        if (low.contains("2160") || low.contains("4k")) return 2160
        return Regex("""(\d{3,4})""").find(low)?.groupValues?.get(1)?.toIntOrNull() ?: 0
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
        app.get(url, referer = "$mainUrl/", headers = headers("$mainUrl/")).document
    }.getOrNull()

    private fun parseCards(doc: Document, base: String): List<SearchResponse> {
        val out = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()
        val skip = listOf("/page/", "/tags/", "/user/", "/podborki", "/uploads/")

        val pool = doc.select(
            "div.shortstory a[href], div.shortstory2 a[href], div.shortstory3 a[href], " +
                "div.movie-item a[href], article a[href], a[href]"
        )

        for (a in pool) {
            val href = absolutize(a.attr("href"), base) ?: continue
            if (!href.startsWith("http")) continue
            if (href.indexOf(".html") < 0) continue
            if (skip.any { href.indexOf(it) >= 0 }) continue
            if (!seen.add(href)) continue

            val img = a.selectFirst("img")
            val poster = img?.let {
                absolutize(it.attr("data-src").ifBlank { it.attr("src") }, base)
            }
            val title = a.attr("title").ifBlank { img?.attr("alt").orEmpty() }
                .ifBlank { a.text() }.trim().take(120)
            if (title.isBlank()) continue

            if (href.indexOf("/serial", 0, true) >= 0) {
                val res = newTvSeriesSearchResponse(title, href, TvType.TvSeries)
                res.posterUrl = poster
                out.add(res)
            } else {
                val res = newMovieSearchResponse(title, href, TvType.Movie)
                res.posterUrl = poster
                out.add(res)
            }
        }
        return out
    }

    private fun ogImage(doc: Document, base: String): String? {
        val raw = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?: doc.selectFirst("div.poster img")?.attr("src")
            ?: return null
        return absolutize(raw, base)
    }

    // ---------- Player-Quellen finden ----------

    private fun playerValues(doc: Document): List<String> {
        val values = mutableListOf<String>()
        for (el in doc.select("iframe[data-src], iframe[src], [data-src], [data-url], [data-player], [data-iframe]")) {
            values.add(el.attr("data-src"))
            values.add(el.attr("src"))
            values.add(el.attr("data-url"))
            values.add(el.attr("data-player"))
            values.add(el.attr("data-iframe"))
        }
        for (script in doc.select("script")) {
            val text = script.data() + "\n" + script.html()
            if (text.isBlank()) continue
            for (m in Regex("""https?:\\?/\\?/[^"'\s<>()]+""").findAll(text)) {
                values.add(m.value.replace("\\/", "/"))
            }
            values.add(text)
        }
        return values
    }

    private fun findAlloha(doc: Document): Pair<String, String>? {
        for (v in playerValues(doc)) {
            if (v.indexOf("token_movie") < 0) continue
            val tm = Regex("""token_movie["']?\s*[:=]\s*["']?([A-Za-z0-9]+)""").find(v)?.groupValues?.get(1)
            val tk = Regex("""[?&"' ]token["']?\s*[:=]\s*["']?(?!movie)([A-Za-z0-9]+)""").find(v)?.groupValues?.get(1)
            if (tm != null && tk != null) return tm to tk
        }
        return null
    }

    private fun findEmbed(doc: Document): String? {
        for (v in playerValues(doc)) {
            if (v.indexOf("/embed/") < 0) continue
            if (v.indexOf("youtube", 0, true) >= 0) continue
            val abs = if (v.startsWith("//")) "https:$v" else v
            if (abs.startsWith("http")) return abs
        }
        return null
    }

    private fun playerCandidates(doc: Document, pageUrl: String): List<String> {
        val out = LinkedHashSet<String>()
        fun add(raw: String?) {
            val v = raw?.trim().orEmpty()
            if (v.isEmpty() || v == "#" || v == "0") return
            if (v.equals("null", true) || v.equals("undefined", true)) return
            val abs = absolutize(v, pageUrl) ?: return
            if (!abs.startsWith("http")) return
            val low = abs.lowercase()
            if (low.indexOf("youtube") >= 0 || low.indexOf("youtu.be") >= 0) return
            if (low.indexOf("trailer") >= 0 || low.indexOf("трейлер") >= 0) return
            if (low.indexOf("/uploads/") >= 0) return
            if (low.indexOf("/embed/") >= 0 || low.indexOf("player") >= 0 || low.indexOf("token_movie") >= 0) {
                out.add(abs)
            }
        }
        for (el in doc.select("iframe[data-src], iframe[src], [data-src], [data-url], [data-player]")) {
            add(el.attr("data-src"))
            add(el.attr("src"))
            add(el.attr("data-url"))
            add(el.attr("data-player"))
        }
        for (script in doc.select("script")) {
            val text = script.data() + "\n" + script.html()
            if (text.isBlank()) continue
            for (m in Regex("""https?://[^"'\s<>()]+""").findAll(text)) add(m.value.replace("\\/", "/"))
        }
        return out.toList()
    }

    // ---------- Alloha-API ----------

    private suspend fun allohaData(tm: String, tk: String, referer: String): JSONObject? {
        val query = "?token=$tk&token_movie=$tm"
        val targets = mutableListOf<String>()
        targets.add("https://api.alloha.tv/$query")
        for (m in embedMirrors) targets.add("https://api.$m/$query")

        for (proxy in proxies) {
            for (t in targets) {
                val body = runCatching {
                    app.get(viaProxy(proxy, t), referer = referer, headers = headers(referer)).text
                }.getOrNull() ?: continue
                val trimmed = body.trimStart()
                if (!trimmed.startsWith("{")) continue
                val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: continue
                if (!root.optString("status").equals("success", true)) continue
                val data = root.optJSONObject("data") ?: continue
                if (data.has("seasons") || data.has("movie") || data.has("iframe")) return data
            }
        }
        return null
    }

    // ---------- Collaps-Tree ----------

    private fun sliceBalanced(text: String, start: Int): String? {
        if (start < 0 || start >= text.length) return null
        if (text[start] != '[') return null
        var depth = 0
        var inStr: Char? = null
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (inStr != null) {
                if (c == '\\') i++ else if (c == inStr) inStr = null
            } else {
                if (c == '"' || c == '\'') inStr = c
                else if (c == '[') depth++
                else if (c == ']') {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
            i++
        }
        return null
    }

    private fun parseSeasonTree(html: String): JSONArray? {
        val m = Regex("""seasons"?\s*:\s*\[""").find(html) ?: return null
        val open = html.indexOf('[', m.range.first)
        if (open < 0) return null
        val raw = sliceBalanced(html, open) ?: return null
        return runCatching { JSONArray(raw) }.getOrNull()
    }

    private fun currentSelection(html: String): Pair<Int, Int> {
        val s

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
        val sep = if (url.indexOf('?') >= 0) "&" else "?"
        return "$url${sep}season=$season&episode=$episode"
    }

    private fun isGeoBlocked(html: String): Boolean {
        if (html.length < 200) return true
        val low = html.lowercase()
        if (low.indexOf("недоступен в вашем регионе") >= 0) return true
        if (low.indexOf("доступ ограничен") >= 0) return true
        if (low.indexOf("geo") >= 0 && low.indexOf("block") >= 0) return true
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
                out.add(newTvSeriesSearchResponse(title, href, poster))
            } else {
                out.add(newMovieSearchResponse(title, href, TvType.Movie, poster))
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

    // ---------- Player-Kandidaten finden ----------

    private fun findAlloha(doc: Document): Pair<String, String>? {
        val values = mutableListOf<String>()
        for (el in doc.select("iframe[data-src], iframe[src], [data-src], [data-url]")) {
            values.add(el.attr("data-src"))
            values.add(el.attr("src"))
            values.add(el.attr("data-url"))
        }
        for (v in values) {
            if (v.indexOf("token_movie=") < 0) continue
            val tm = Regex("""token_movie=([A-Za-z0-9]+)""").find(v)?.groupValues?.get(1)
            val tk = Regex("""[?&]token=(?!movie)([A-Za-z0-9]+)""").find(v)?.groupValues?.get(1)
            if (tm != null && tk != null) return tm to tk
        }
        return null
    }

    private fun findEmbed(doc: Document): String? {
        val values = mutableListOf<String>()
        for (el in doc.select("iframe[data-src], iframe[src], [data-src], [data-url]")) {
            values.add(el.attr("data-src"))
            values.add(el.attr("src"))
            values.add(el.attr("data-url"))
        }
        for (v in values) {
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
            if (low.indexOf("/embed/") >= 0 || low.indexOf("player") >= 0 ||
                low.indexOf("token_movie") >= 0
            ) out.add(abs)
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
            for (m in Regex("""https?://[^"'\s<>()]+""").findAll(text)) {
                add(m.value.replace("\\/", "/"))
            }
        }
        return out.toList()
    }

    // ---------- Alloha-API ----------

    private suspend fun allohaData(tokenMovie: String, token: String, referer: String): JSONObject? {
        val url = "$allohaApi?token_movie=$tokenMovie&token=$token"
        val body = runCatching {
            app.get(url, referer = referer, headers = embedHeaders(referer)).text
        }.getOrNull() ?: return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (!root.optString("status").equals("success", true)) return null
        return root.optJSONObject("data")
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
                if (c == '"' || c == '\'') {
                    inStr = c
                } else if (c == '[') {
                    depth++
                } else if (c == ']') {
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
        val s = Regex("""season"?\s*:\s*"?(\d+)""").find(html)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val e = Regex("""episode"?\s*:\s*"?(\d+)""").find(html)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return s to e
    }

    private fun collectDirect(value: Any?, out: MutableList<String>) {
        if (value is JSONObject) {
            for (k in value.keys()) collectDirect(value.opt(k), out)
            return
        }
        if (value is JSONArray) {
            for (i in 0 until value.length()) collectDirect(value.opt(i), out)
            return
        }
        if (value is String) {
            val v = value.trim()
            if (!v.startsWith("http") && !v.startsWith("//")) return
            val abs = if (v.startsWith("//")) "https:$v" else v
            val low = abs.lowercase()
            if (low.indexOf(".m3u8") >= 0 || low.indexOf(".mpd") >= 0 || low.indexOf(".mp4") >= 0 ||
                low.indexOf("/embed/") >= 0 || low.indexOf("token_movie") >= 0
            ) {
                if (!out.contains(abs)) out.add(abs)
            }
        }
    }

    private fun episodesFromTree(tree: JSONArray): List<Pair<Int, Int>> {
        val out = mutableListOf<Pair<Int, Int>>()
        for (i in 0 until tree.length()) {
            val o = tree.optJSONObject(i) ?: continue
            val s = o.optInt("season")
            if (s <= 0) continue
            val eps = o.opt("episodes")
            if (eps is JSONArray) {
                for (j in 0 until eps.length()) {
                    val e = eps.optJSONObject(j)?.optInt("episode") ?: (j + 1)
                    out.add(s to e)
                }
            } else if (eps is JSONObject) {
                for (k in eps.keys()) {
                    val e = k.toIntOrNull() ?: continue
                    out.add(s to e)
                }
            }
        }
        return out
    }

    // ---------- Detailseite ----------

    override suspend fun load(url: String): LoadResponse {
        val doc = getDoc(url)

        val title = doc?.selectFirst("h1")?.text()?.trim()?.ifBlank { null }
            ?: doc?.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: "Kinogo"

        val poster = doc?.let { ogImage(it, url) }
        val plot = doc?.selectFirst("div.description__block div")?.text()?.trim()
            ?: doc?.selectFirst("meta[name=description]")?.attr("content")?.trim()
        val year = Regex("""\((\d{4})\)""").find(title)?.groupValues?.get(1)?.toIntOrNull()
        val tags = doc?.select("a[href*=/tags/], span.genre a")?.map { it.text().trim() }
            ?.filter { it.isNotBlank() }?.distinct().orEmpty()

        val alloha = doc?.let { findAlloha(it) }
        val embed = doc?.let { findEmbed(it) }

        val isSeries = title.indexOf("сезон", 0, true) >= 0 ||
            doc?.selectFirst("div.js-series-season") != null ||
            doc?.selectFirst("a[href*=/serial-online/]") != null

        if (!isSeries) {
            val res = newMovieLoadResponse(title, url, TvType.Movie, url)
            res.posterUrl = poster
            res.plot = plot
            res.year = year
            res.tags = tags
            return res
        }

        val episodes = mutableListOf<Episode>()

        // 1) Alloha-API
        val data = if (alloha != null) allohaData(alloha.first, alloha.second, url) else null
        val seasonsObj = data?.optJSONObject("seasons")
        if (seasonsObj != null) {
            for (sKey in seasonsObj.keys()) {
                val sNum = sKey.toIntOrNull() ?: continue
                val epContainer = seasonsObj.optJSONObject(sKey)?.opt("episodes") ?: continue
                val numbers = mutableListOf<Int>()
                if (epContainer is JSONArray) {
                    for (j in 0 until epContainer.length()) {
                        numbers.add(epContainer.optJSONObject(j)?.optInt("episode") ?: (j + 1))
                    }
                } else if (epContainer is JSONObject) {
                    for (k in epContainer.keys()) {
                        k.toIntOrNull()?.let { numbers.add(it) }
                    }
                }
                for (eNum in numbers.distinct().sorted()) {
                    val ep = newEpisode(joinData(url, sNum, eNum, alloha, embed))
                    ep.season = sNum
                    ep.episode = eNum
                    ep.name = "S${sNum}E$eNum"
                    episodes.add(ep)
                }
            }
        }

        // 2) Season-Tree aus dem Embed
        if (episodes.isEmpty() && embed != null) {
            val html = fetchEmbed(embed, url, 0, 0)
            val tree = if (html != null) parseSeasonTree(html) else null
            if (tree != null) {
                for (pair in episodesFromTree(tree)) {
                    val ep = newEpisode(joinData(url, pair.first, pair.second, alloha, embed))
                    ep.season = pair.first
                    ep.episode = pair.second
                    ep.name = "S${pair.first}E${pair.second}"
                    episodes.add(ep)
                }
            }
        }

        // 3) Tabellen-Fallback
        if (episodes.isEmpty()) {
            for (pair in parseSchedule(doc)) {
                val ep = newEpisode(joinData(url, pair.first, pair.second, alloha, embed))
                ep.season = pair.first
                ep.episode = pair.second
                ep.name = "S${pair.first}E${pair.second}"
                episodes.add(ep)
            }
        }

        if (episodes.isEmpty()) {
            val ep = newEpisode(joinData(url, 1, 1, alloha, embed))
            ep.season = 1
            ep.episode = 1
            ep.name = "Ansehen"
            episodes.add(ep)
        }

        val sorted = episodes
            .distinctBy { "${it.season}:${it.episode}" }
            .sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))

        val res = newTvSeriesLoadResponse(title, url, TvType.TvSeries, sorted)
        res.posterUrl = poster
        res.plot = plot
        res.year = year
        res.tags = tags
        return res
    }

    private fun joinData(
        pageUrl: String,
        season: Int,
        episode: Int,
        alloha: Pair<String, String>?,
        embed: String?
    ): String = listOf(
        pageUrl,
        season.toString(),
        episode.toString(),
        alloha?.first.orEmpty(),
        alloha?.second.orEmpty(),
        embed.orEmpty()
    ).joinToString("|")

    private fun parseSchedule(doc: Document?): List<Pair<Int, Int>> {
        if (doc == null) return emptyList()
        val out = mutableListOf<Pair<Int, Int>>()
        for (block in doc.select(".js-series-season")) {
            val head = block.selectFirst(".season__toggle")?.text().orEmpty()
            val season = Regex("""(\d+)""").find(head)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            for (tr in block.select("tr")) {
                val label = tr.selectFirst("td")?.text().orEmpty()
                val ep = Regex("""(\d+)""").find(label)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                out.add(season to ep)
            }
        }
        return out
    }

    // ---------- Links ----------

    private suspend fun fetchEmbed(embedUrl: String, pageUrl: String, season: Int, episode: Int): String? {
        val host = runCatching { URI(embedUrl).host }.getOrDefault("")
        val targets = mutableListOf(embedUrl)
        if (host.isNotEmpty()) {
            for (mirror in embedMirrors) {
                if (host == "api.$mirror" || host.endsWith(".$mirror")) continue
                val swapped = embedUrl.replaceFirst(host, "api.$mirror")
                if (!targets.contains(swapped)) targets.add(swapped)
            }
        }

        for (proxy in proxies) {
            for (target in targets) {
                val url = withEpisode(viaProxy(proxy, target), season, episode)
                val html = runCatching {
                    app.get(url, referer = pageUrl, headers = embedHeaders(pageUrl)).text
                }.getOrNull() ?: continue
                if (isGeoBlocked(html)) continue
                if (html.indexOf("token_movie=") >= 0 || html.indexOf(".m3u8") >= 0 ||
                    html.indexOf(".mpd") >= 0 || html.indexOf("seasons") >= 0
                ) {
                    val via = if (proxy.isEmpty()) "direkt" else proxy
                    println("Kinogo: Embed ok via $via / $host")
                    return html
                }
            }
        }
        return null
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("|")
        val pageUrl = parts.getOrNull(0) ?: return false
        val season = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val episode = parts.getOrNull(2)?.toIntOrNull() ?: 0
        val tokenMovie = parts.getOrNull(3).orEmpty()
        val token = parts.getOrNull(4).orEmpty()
        val embedBase = parts.getOrNull(5).orEmpty()

        var found = false

        if (embedBase.isNotEmpty()) {
            found = tryEmbed(embedBase, pageUrl, season, episode, callback)
        }
        if (!found && tokenMovie.isNotEmpty() && token.isNotEmpty()) {
            found = tryAlloha(tokenMovie, token, pageUrl, season, episode, callback)
        }
        if (!found) {
            found = tryPageScan(pageUrl, season, episode, subtitleCallback, callback)
        }

        if (!found) println("Kinogo: loadLinks $pageUrl S$season E$episode -> false")
        return found
    }

    private suspend fun tryEmbed(
        embedUrl: String,
        pageUrl: String,
        season: Int,
        episode: Int,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = fetchEmbed(embedUrl, pageUrl, season, episode) ?: return false
        return emitFromEmbedHtml(html, pageUrl, season, episode, callback)
    }

    private suspend fun tryAlloha(
        tokenMovie: String,
        token: String,
        pageUrl: String,
        season: Int,
        episode: Int,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val data = allohaData(tokenMovie, token, pageUrl) ?: return false
        val seasons = data.optJSONObject("seasons") ?: return false
        val label = if (season > 0 && episode > 0) "S${season}E$episode" else "Film"

        val sKey = if (season > 0) season.toString() else seasons.keys().asSequence().firstOrNull()
        if (sKey == null) return false
        val epContainer = seasons.optJSONObject(sKey)?.opt("episodes") ?: return false

        val urls = mutableListOf<String>()
        if (epContainer is JSONArray) {
            for (j in 0 until epContainer.length()) {
                val o = epContainer.optJSONObject(j) ?: continue
                if (episode > 0 && o.optInt("episode") != episode) continue
                collectDirect(o, urls)
            }
        } else if (epContainer is JSONObject) {
            for (k in epContainer.keys()) {
                if (episode > 0 && k != episode.toString()) continue
                collectDirect(epContainer.opt(k), urls)
            }
        }

        for (u in urls) emit("Kinogo", label, absolutize(u, pageUrl) ?: u, pageUrl, callback)
        return urls.isNotEmpty()
    }

    private suspend fun emitFromEmbedHtml(
        html: String,
        pageUrl: String,
        season: Int,
        episode: Int,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val tree = parseSeasonTree(html)
        val urls = mutableListOf<String>()

        if (tree != null) {
            val current = currentSelection(html)
            val wantSeason = if (season > 0) season else current.first
            val wantEpisode = if (episode > 0) episode else current.second

            var seasonObj: JSONObject? = null
            for (i in 0 until tree.length()) {
                val o = tree.optJSONObject(i) ?: continue
                if (wantSeason > 0 && o.optInt("season") == wantSeason) {
                    seasonObj = o
                    break
                }
            }
            if (seasonObj == null && wantSeason <= 0) seasonObj = tree.optJSONObject(0)

            val eps = seasonObj?.opt("episodes")
            if (eps is JSONArray) {
                for (j in 0 until eps.length()) {
                    val o = eps.optJSONObject(j) ?: continue
                    if (wantEpisode > 0 && o.optInt("episode") != wantEpisode) continue
                    collectDirect(o, urls)
                    if (urls.isNotEmpty()) break
                }
            } else if (eps is JSONObject) {
                for (k in eps.keys()) {
                    if (wantEpisode > 0 && k != wantEpisode.toString()) continue
                    collectDirect(eps.opt(k), urls)
                    if (urls.isNotEmpty()) break
                }
            }
        }

        if (urls.isEmpty()) {
            for (m in Regex("""https?://[^"'\s<>()]+\.(?:m3u8|mpd|mp4)[^"'\s<>()]*""").findAll(html)) {
                if (!urls.contains(m.value)) urls.add(m.value)
            }
        }

        val label = if (season > 0 && episode > 0) "S${season}E$episode" else "Film"
        for (u in urls) emit("Kinogo", label, absolutize(u, pageUrl) ?: u, pageUrl, callback)
        return urls.isNotEmpty()
    }

    private suspend fun tryPageScan(
        pageUrl: String,
        season: Int,
        episode: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageHtml = runCatching {
            app.get(pageUrl, referer = "$mainUrl/", headers = headers()).text
        }.getOrNull() ?: return false

        val doc = org.jsoup.Jsoup.parse(pageHtml, pageUrl)
        val label = if (season > 0 && episode > 0) "S${season}E$episode" else "Film"

        for (candidate in playerCandidates(doc, pageUrl)) {
            if (candidate.indexOf("token_movie=") >= 0) {
                val tm = Regex("""token_movie=([A-Za-z0-9]+)""").find(candidate)?.groupValues?.get(1)
                val tk = Regex("""[?&]token=(?!movie)([A-Za-z0-9]+)""").find(candidate)?.groupValues?.get(1)
                if (tm != null && tk != null) {
                    if (tryAlloha(tm, tk, pageUrl, season, episode, callback)) return true
                }
            }
            val html = runCatching {
                app.get(candidate, referer = pageUrl, headers = embedHeaders(pageUrl)).text
            }.getOrNull() ?: continue
            if (isGeoBlocked(html)) continue
            if (emitFromEmbedHtml(html, pageUrl, season, episode, callback)) return true
        }

        for (m in Regex("""https?://[^"'\s<>()]+\.(?:m3u8|mpd)[^"'\s<>()]*""

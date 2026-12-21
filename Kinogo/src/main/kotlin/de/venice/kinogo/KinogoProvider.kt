package de.venice.kinogo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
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

    private val embedMirrors = listOf(
        "ortified.ws", "datavex.ws", "corevia.ws", "embess.ws", "nextembed.ws",
        "embr.ws", "topdbltj.ws", "delivembd.ws", "hostemb.ws", "loadbox.ws",
        "getcodes.ws", "strvid.ws", "framprox.ws", "embprox.ws", "bedemp2.ws",
        "embf.net"
    )

    private val proxies = listOf(
        "",
        "https://api.allorigins.win/raw?url=",
        "https://api.codetabs.com/v1/proxy?quest=",
        "https://cors.eu.org/"
    )

    private val junkHosts = listOf(
        "jsdelivr", "googleapis", "gstatic", "googletagmanager", "google-analytics",
        "yandex", "youtube", "youtu.be", "cloudflare", "jquery", "fontawesome",
        "bootstrapcdn", "w3.org", "schema.org", "gogoanime", "gravatar",
        "imgur", "imdb", "telegram", "vk.com", "facebook", "twitter"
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

    private fun qualityFromUrl(url: String): Int {
        val m = Regex("""(?:^|[^0-9])(2160|1440|1080|720|480|360|240)(?:p|[^0-9]|$)""").find(url) ?: return 0
        return m.groupValues[1].toIntOrNull() ?: 0
    }

    private fun isJunk(url: String): Boolean {
        val low = url.lowercase()
        for (j in junkHosts) if (low.indexOf(j) >= 0) return true
        return false
    }

    private fun classify(url: String): String {
        val low = url.lowercase()
        return when {
            low.contains(".m3u8") -> "hls"
            low.contains(".mp4") -> "mp4"
            low.contains(".mpd") -> "dash"
            low.contains("/embed/") || low.contains("/player") || low.contains("/video/") ||
                low.contains("token") || low.contains("/v/") -> "embed"
            else -> "other"
        }
    }

    private fun addCand(cands: MutableList<String>, u: String) {
        if (u.isBlank()) return
        if (isJunk(u)) return
        if (cands.none { it == u }) cands.add(u)
    }

    private suspend fun fetchMany(
        urls: List<String>,
        referer: String,
        maxWait: Long = 12_000L,
        grace: Long = 2_500L,
        want: Int = 3
    ): List<String> = coroutineScope {
        if (urls.isEmpty()) return@coroutineScope emptyList()
        val channel = Channel<String>(Channel.UNLIMITED)
        val jobs = urls.map { u ->
            launch {
                val body = runCatching {
                    app.get(u, referer = referer, headers = headers(referer)).text
                }.getOrNull()
                if (body != null && body.length > 120 && !isGeoBlocked(body)) channel.send(body)
            }
        }

        val out = mutableListOf<String>()
        val started = System.currentTimeMillis()
        var firstAt = 0L

        while (true) {
            val budget = if (firstAt == 0L) maxWait - (System.currentTimeMillis() - started)
            else grace - (System.currentTimeMillis() - firstAt)
            if (budget <= 0L) break
            val body = withTimeoutOrNull(budget) { channel.receive() } ?: break
            out.add(body)
            if (firstAt == 0L) firstAt = System.currentTimeMillis()
            if (out.size >= want) break
        }

        jobs.forEach { it.cancel() }
        out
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
            if (isJunk(abs)) return
            val low = abs.lowercase()
            if (low.indexOf("trailer") >= 0 || low.indexOf("трейлер") >= 0) return
            if (low.indexOf("/uploads/") >= 0) return
            if (classify(abs) == "embed") out.add(abs)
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
        val urls = mutableListOf<String>()
        for (proxy in proxies) {
            urls.add(viaProxy(proxy, "https://api.alloha.tv/$query"))
            for (m in embedMirrors) urls.add(viaProxy(proxy, "https://api.$m/$query"))
        }

        for (body in fetchMany(urls, referer, maxWait = 9_000L, grace = 1_500L, want = 4)) {
            val trimmed = body.trimStart()
            if (!trimmed.startsWith("{")) continue
            val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: continue
            if (!root.optString("status").equals("success", true)) continue
            val data = root.optJSONObject("data") ?: continue
            if (data.has("seasons") || data.has("movie") || data.has("iframe")) return data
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
        val s = Regex("""season"?\s*:\s*"?(\d+)""").find(html)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val e = Regex("""episode"?\s*:\s*"?(\d+)""").find(html)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return s to e
    }

    private fun collectVideos(value: Any?, quality: Int, out: MutableList<Triple<String, String, Int>>) {
        if (value is JSONObject) {
            for (k in value.keys()) {
                val q = qualityOf(k)
                collectVideos(value.opt(k), if (q > 0) q else quality, out)
            }
            return
        }
        if (value is JSONArray) {
            for (i in 0 until value.length()) collectVideos(value.opt(i), quality, out)
            return
        }
        if (value is String) {
            val abs = absolutize(value, "https://api.alloha.tv/") ?: return
            val type = classify(abs)
            if (type == "other") return
            if (out.none { it.second == abs }) out.add(Triple(type, abs, quality))
        }
    }

    private fun pickEpisode(
        data: JSONObject,
        season: Int,
        episode: Int,
        out: MutableList<Triple<String, String, Int>>
    ) {
        val seasons = data.optJSONObject("seasons")
        var node: Any? = null

        if (seasons != null) {
            var sk: String? = null
            if (season > 0) {
                sk = season.toString()
            } else {
                var best = 9999
                for (k in seasons.keys()) {
                    val n = k.toIntOrNull() ?: 9999
                    if (n < best) {
                        best = n
                        sk = k
                    }
                }
            }
            if (sk != null) node = seasons.opt(sk)

            if (node is JSONObject) {
                val eps: Any? = node.opt("episodes")
                node = null
                if (eps is JSONObject) {
                    var key: String? = null
                    if (episode > 0) {
                        if (eps.has(episode.toString())) key = episode.toString()
                    } else {
                        var best = 9999
                        for (k in eps.keys()) {
                            val n = k.toIntOrNull() ?: 9999
                            if (n < best) {
                                best = n
                                key = k
                            }
                        }
                    }
                    if (key != null) node = eps.opt(key)
                } else if (eps is JSONArray) {
                    for (i in 0 until eps.length()) {
                        val o = eps.optJSONObject(i) ?: continue
                        if (episode <= 0 || o.optInt("episode") == episode) {
                            node = o
                            break
                        }
                    }
                }
            }
        }

        if (node == null) node = data
        collectVideos(node, 0, out)
        if (out.none { it.first != "embed" } && seasons != null) collectVideos(seasons, 0, out)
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

    // ---------- Datenpacket ----------

    private fun pack(
        pageUrl: String,
        season: Int,
        episode: Int,
        alloha: Pair<String, String>?,
        embed: String?
    ): String = JSONObject()
        .put("u", pageUrl)
        .put("s", season)
        .put("e", episode)
        .put("tm", alloha?.first.orEmpty())
        .put("tk", alloha?.second.orEmpty())
        .put("em", embed.orEmpty())
        .toString()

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
            val res = newMovieLoadResponse(title, url, TvType.Movie, pack(url, 0, 0, alloha, embed))
            res.posterUrl = poster
            res.plot = plot
            res.year = year
            res.tags = tags
            return res
        }

        val pairs = mutableListOf<Pair<Int, Int>>()

        val data = if (alloha != null) allohaData(alloha.first, alloha.second, url) else null
        val seasonsObj = data?.optJSONObject("seasons")
        if (seasonsObj != null) {
            for (sKey in seasonsObj.keys()) {
                val sNum = sKey.toIntOrNull() ?: continue
                val seasonObj = seasonsObj.optJSONObject(sKey) ?: continue
                val epContainer = seasonObj.opt("episodes") ?: continue
                if (epContainer is JSONArray) {
                    for (j in 0 until epContainer.length()) {
                        val e = epContainer.optJSONObject(j)?.optInt("episode") ?: (j + 1)
                        if (e > 0) pairs.add(sNum to e)
                    }
                } else if (epContainer is JSONObject) {
                    for (k in epContainer.keys()) {
                        val e = k.toIntOrNull() ?: continue
                        pairs.add(sNum to e)
                    }
                }
            }
        }

        if (embed != null) {
            val html = fetchEmbedRaw(embed, url, 0, 0)
            val tree = if (html != null) parseSeasonTree(html) else null
            if (tree != null) pairs.addAll(episodesFromTree(tree))
        }

        pairs.addAll(parseSchedule(doc))

        if (pairs.isEmpty()) pairs.add(1 to 1)

        val episodes = pairs
            .filter { it.first > 0 && it.second > 0 }
            .distinct()
            .sortedWith(compareBy({ it.first }, { it.second }))
            .map { pair ->
                val ep = newEpisode(pack(url, pair.first, pair.second, alloha, embed))
                ep.season = pair.first
                ep.episode = pair.second
                ep.name = "S${pair.first}E${pair.second}"
                ep
            }

        val res = newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes)
        res.posterUrl = poster
        res.plot = plot
        res.year = year
        res.tags = tags
        return res
    }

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
            val html = block.html()
            for (m in Regex("""data-season=["']?(\d+)["']?[^>]*data-episode=["']?(\d+)""").findAll(html)) {
                val s = m.groupValues[1].toIntOrNull() ?: continue
                val e = m.groupValues[2].toIntOrNull() ?: continue
                out.add(s to e)
            }
        }
        return out
    }

    // ---------- Auflösen ----------

    private fun embedUrls(embedUrl: String, season: Int, episode: Int): List<String> {
        val urls = LinkedHashSet<String>()
        for (proxy in proxies) {
            for (target in mirrorSwap(embedUrl)) {
                urls.add(withEpisode(viaProxy(proxy, target), season, episode))
                if (season > 0) urls.add(viaProxy(proxy, target))
            }
        }
        return urls.toList()
    }

    private suspend fun fetchEmbedRaw(
        embedUrl: String,
        pageUrl: String,
        season: Int,
        episode: Int
    ): String? {
        for (html in fetchMany(embedUrls(embedUrl, season, episode), pageUrl, maxWait = 10_000L, want = 2)) {
            if (html.indexOf("token_movie") >= 0 || html.indexOf(".m3u8") >= 0 ||
                html.indexOf(".mpd") >= 0 || html.indexOf("seasons") >= 0
            ) return html
        }
        return null
    }

    private fun deepScan(
        html: String,
        base: String,
        playable: MutableList<Triple<String, String, Int>>,
        cands: MutableList<String>
    ) {
        val raw = html.replace("\\/", "/")
        for (m in Regex("""https?://[^"'\s<>()\\]+""").findAll(raw)) {
            val u = m.value.trimEnd('.', ',', ';', ')')
            if (u.length < 16) continue
            if (isJunk(u)) continue
            when (classify(u)) {
                "hls", "mp4", "dash" -> {
                    if (playable.none { it.second == u }) {
                        playable.add(Triple(classify(u), u, qualityFromUrl(u)))
                    }
                }
                "embed" -> {
                    if (cands.none { it == u } && cands.size < 40) cands.add(u)
                }
            }
        }
        val doc = runCatching { org.jsoup.Jsoup.parse(html, base) }.getOrNull() ?: return
        for (el in doc.select("source[src], video[src], video[data-src]")) {
            val abs = absolutize(el.attr("data-src").ifBlank { el.attr("src") }, base) ?: continue
            if (playable.none { it.second == abs }) {
                playable.add(Triple(if (abs.contains(".mp4")) "mp4" else "hls", abs, 0))
            }
        }
    }

    private suspend fun harvest(
        embedUrl: String,
        referer: String,
        season: Int,
        episode: Int,
        depth: Int,
        playable: MutableList<Triple<String, String, Int>>,
        cands: MutableList<String>
    ) {
        val bodies = fetchMany(embedUrls(embedUrl, season, episode), referer, maxWait = 12_000L, want = 4)
        println("Kinogo: harvest $embedUrl depth=$depth bodies=${bodies.size}")

        for (html in bodies) {
            val tree = parseSeasonTree(html)
            if (tree != null) {
                val cur = currentSelection(html)
                val ws = if (season > 0) season else cur.first
                val we = if (episode > 0) episode else cur.second

                var sObj: JSONObject? = null
                for (i in 0 until tree.length()) {
                    val o = tree.optJSONObject(i) ?: continue
                    if (ws <= 0 || o.optInt("season") == ws) {
                        sObj = o
                        break
                    }
                }

                val eps = sObj?.opt("episodes")
                var eObj: Any? = null
                if (eps is JSONObject) {
                    for (k in eps.keys()) {
                        if (we <= 0 || k == we.toString()) {
                            eObj = eps.opt(k)
                            break
                        }
                    }
                } else if (eps is JSONArray) {
                    for (i in 0 until eps.length()) {
                        val o = eps.optJSONObject(i) ?: continue
                        if (we <= 0 || o.optInt("episode") == we) {
                            eObj = o
                            break
                        }
                    }
                }
                collectVideos(eObj, 0, playable)
            }

            deepScan(html, embedUrl, playable, cands)
            if (playable.any { it.first != "embed" }) return

            if (depth < 2 && cands.isNotEmpty()) {
                for (sub in cands.take(3).toList()) {
                    if (sub == embedUrl) continue
                    harvest(sub, referer, season, episode, depth + 1, playable, cands)
                    if (playable.any { it.first != "embed" }) return
                }
            }
        }
    }

    private suspend fun tryExtractor(
        url: String,
        referer: String,
        subCb: (SubtitleFile) -> Unit,
        cb: (ExtractorLink) -> Unit
    ): Boolean {
        var hit = false
        val wrap: (ExtractorLink) -> Unit = {
            hit = true
            cb(it)
        }
        runCatching { loadExtractor(url, referer, subCb, wrap) }
        return hit
    }

    private suspend fun emitVideos(
        list: List<Triple<String, String, Int>>,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ) {
        val sorted = list.filter { it.first != "embed" }.sortedByDescending { it.third }
        val seen = mutableListOf<String>()
        for ((type, url, q) in sorted) {
            if (seen.contains(url)) continue
            seen.add(url)
            val linkType = when (type) {
                "mp4" -> ExtractorLinkType.VIDEO
                "dash" -> ExtractorLinkType.DASH
                else -> ExtractorLinkType.M3U8
            }
            val label = if (q > 0) "Kinogo ${q}p" else "Kinogo"
            val link = newExtractorLink("Kinogo", label, url, linkType) {
                this.referer = referer
                this.headers = mapOf("User-Agent" to ua, "Referer" to referer)
                if (q > 0) this.quality = q
            }
            callback(link)
        }
    }

    private suspend fun emitRaw(
        urls: List<String>,
        referer: String,
        season: Int,
        episode: Int,
        cb: (ExtractorLink) -> Unit
    ) {
        for (u in urls) {
            val full = withEpisode(u, season, episode)
            val link = newExtractorLink("Kinogo", "Kinogo (embed)", full, ExtractorLinkType.VIDEO) {
                this.referer = referer
                this.headers = mapOf("User-Agent" to ua, "Referer" to referer)
            }
            cb(link)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = withTimeoutOrNull(50_000L) {
        val o = runCatching { JSONObject(data) }.getOrNull() ?: return@withTimeoutOrNull false
        val pageUrl = o.optString("u").ifBlank { return@withTimeoutOrNull false }
        val season = o.optInt("s")
        val episode = o.optInt("e")
        val tm = o.optString("tm")
        val tk = o.optString("tk")
        val em = o.optString("em")

        val playable = mutableListOf<Triple<String, String, Int>>()
        val cands = mutableListOf<String>()

        if (tm.isNotEmpty() && tk.isNotEmpty()) {
            val ref = if (em.isNotEmpty()) origin(em) else "$mainUrl/"
            val d = allohaData(tm, tk, ref)
            if (d != null) {
                val vids = mutableListOf<Triple<String, String, Int>>()
                pickEpisode(d, season, episode, vids)
                for (v in vids) {
                    if (v.first == "embed") addCand(cands, v.second) else playable.add(v)
                }
            }
        }

        val pages = fetchMany(listOf(pageUrl), pageUrl, maxWait = 8_000L, want = 1)
        val pageHtml = pages.firstOrNull()
        if (pageHtml != null) {
            val doc = org.jsoup.Jsoup.parse(pageHtml, pageUrl)
            for (c in playerCandidates(doc, pageUrl)) addCand(cands, c)
        }

        addCand(cands, em)
        println("Kinogo: S$season E$episode playable=${playable.size} cands=${cands.size}")

        if (playable.none { it.first != "embed" }) {
            for (u in cands.take(3).toList()) {
                harvest(u, pageUrl, season, episode, 0, playable, cands)
                if (playable.any { it.first != "embed" }) break
            }
        }

        if (playable.any { it.first != "embed" }) {
            emitVideos(playable, pageUrl, callback)
            return@withTimeoutOrNull true
        }

        for (u in cands.take(12)) {
            if (tryExtractor(u, pageUrl, subtitleCallback, callback)) return@withTimeoutOrNull true
        }

        if (cands.isNotEmpty()) {
            emitRaw(cands.take(4), pageUrl, season, episode, callback)
            return@withTimeoutOrNull true
        }

        println("Kinogo: loadLinks $pageUrl S$season E$episode -> false")
        false
    } ?: run {
        println("Kinogo: Timeout bei $data")
        false
    }
}

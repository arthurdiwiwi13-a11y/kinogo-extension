package de.venice.kinogo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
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

    /** Alternative Balancer-Subdomains für den Alloha-Player. */
    private val straversHosts = listOf(
        "miyagi-as.stravers.live", "miyagi.stravers.live", "as.stravers.live",
        "vid.stravers.live", "strm.stravers.live"
    )

    /** Nur für den HTML-Abruf des Embeds – die CDN-Streams laufen direkt. */
    private val proxies = listOf(
        "",
        "https://api.codetabs.com/v1/proxy?quest=",
        "https://corsproxy.io/?url=",
        "https://api.allorigins.win/raw?url=",
        "https://cors.eu.org/"
    )

    private fun siteHeaders() = mapOf(
        "User-Agent" to ua,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "ru-RU,ru;q=0.9,en;q=0.8"
    )

    private fun embedHeaders(referer: String) = mapOf(
        "User-Agent" to ua,
        "Referer" to referer,
        "Origin" to mainUrl,
        "Accept-Language" to "ru-RU,ru;q=0.9,en;q=0.8"
    )

    // ---------------------------------------------------------------- Helpers

    private fun absolutize(raw: String, base: String): String? {
        val v = raw.trim()
        if (v.isEmpty()) return null
        if (v.startsWith("data:")) return null
        if (v.startsWith("//")) return "https:$v"
        if (v.startsWith("http://") || v.startsWith("https://")) return v
        if (v.startsWith("/")) return mainUrl + v
        return "$base/$v"
    }

    private fun JSONObject.str(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).ifBlank { null }
    }

    private fun isGeoBlocked(html: String): Boolean =
        html.contains("для вашего региона", true) ||
            html.contains("недоступно для вашего региона", true)

    private fun cleanTitle(raw: String?): String? {
        if (raw == null) return null
        val t = raw.replace('\u00A0', ' ')
            .removePrefix("Постер ")
            .removePrefix("Постер к фильму ")
            .replace(Regex("^(Смотреть|Скачать)\\s+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (t.length < 2) return null
        if (t.equals("смотреть", true)) return null
        return t
    }

    private fun imgUrl(img: Element, base: String): String? {
        for (attr in listOf("data-src", "data-original", "data-lazy-src", "src")) {
            val v = img.attr(attr).trim()
            if (v.isNotEmpty() && !v.startsWith("data:")) return absolutize(v, base)
        }
        val set = img.attr("data-srcset").ifBlank { img.attr("srcset") }
        val first = set.split(",").firstOrNull()?.trim()?.substringBefore(" ")?.trim()
        if (!first.isNullOrBlank()) return absolutize(first, base)
        return null
    }

    private fun viaProxy(proxy: String, url: String): String = when {
        proxy.isEmpty() -> url
        proxy.endsWith("?url=") -> proxy + URLEncoder.encode(url, "UTF-8")
        proxy.endsWith("?quest=") -> proxy + URLEncoder.encode(url, "UTF-8")
        else -> proxy + url
    }

    private fun withEpisode(url: String, season: Int, episode: Int): String {
        var out = url
        if (season > 0 && !out.contains("season=")) {
            out += (if (out.contains('?')) "&" else "?") + "season=$season"
        }
        if (episode > 0 && !out.contains("episode=")) {
            out += "&episode=$episode"
        }
        return out
    }

    // ------------------------------------------------------- Startseite/Suche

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
        val base = absolutize(path, "$mainUrl/") ?: return listOf("$mainUrl/")
        if (page > 1) {
            val clean = base.trimEnd('/')
            out.add("$clean/page/$page/")
        }
        out.add(base)
        return out.toList()
    }

    private suspend fun getDoc(url: String): Document? = runCatching {
        app.get(url, referer = "$mainUrl/", headers = siteHeaders()).document
    }.getOrNull()

    private fun parseCards(doc: Document, base: String): List<SearchResponse> {
        val out = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()

        val pool = doc.select(
            "a.poster[href], div.shortstory a[href], div.shortstory2 a[href], " +
                "article a[href], div.movie-item a[href], #dle-content a[href]"
        )
        val links = if (pool.isNotEmpty()) pool else doc.select("a[href]")

        for (a in links) {
            val href = absolutize(a.attr("href"), base) ?: continue
            if (!href.contains(".html")) continue
            if (href.contains("/page/") || href.contains("/xfsearch/")) continue
            if (href.contains("/actors/") || href.contains("/directors/")) continue
            if (href.contains("/collections/") || href.contains("/tags/")) continue
            if (!seen.add(href)) continue

            val img = a.selectFirst("img") ?: a.parent()?.selectFirst("img") ?: continue
            val poster = imgUrl(img, base) ?: continue

            val title = cleanTitle(
                a.selectFirst("h2")?.text()
                    ?: a.selectFirst("h3")?.text()
                    ?: img.attr("alt")
                    ?: a.attr("title")
            ) ?: continue

            val isSeries = href.contains("serial", true) || title.contains("сезон", true)
            val item = newMovieSearchResponse(
                title,
                href,
                if (isSeries) TvType.TvSeries else TvType.Movie
            )
            item.posterUrl = poster
            out.add(item)
        }
        return out
    }

    // ------------------------------------------------------------- Player-IDs

    private fun findEmbed(doc: Document): String? {
        val values = mutableListOf<String>()
        for (el in doc.select("iframe[data-src], iframe[src], link[itemprop=embedUrl], [data-src]")) {
            values.add(el.attr("data-src"))
            values.add(el.attr("src"))
            values.add(el.attr("href"))
        }
        for (raw in values) {
            val v = raw.trim()
            if (!v.contains("/embed/movie/")) continue
            if (v.contains("youtube", true) || v.contains("youtu.be", true)) continue
            val abs = if (v.startsWith("//")) "https:$v" else v
            if (abs.startsWith("http")) return abs
        }
        return null
    }

    private fun findAlloha(doc: Document): Pair<String, String>? {
        val values = mutableListOf<String>()
        for (el in doc.select("iframe[data-src], iframe[src], [data-src]")) {
            values.add(el.attr("data-src"))
            values.add(el.attr("src"))
        }
        for (v in values) {
            if (!v.contains("token_movie=")) continue
            val tm = Regex("""token_movie=([A-Za-z0-9]+)""").find(v)?.groupValues?.get(1)
            val tk = Regex("""[?&]token=(?!movie)([A-Za-z0-9]+)""").find(v)?.groupValues?.get(1)
            if (tm != null && tk != null) return tm to tk
        }
        return null
    }

    private suspend fun allohaData(tokenMovie: String, token: String, referer: String): JSONObject? {
        val url = "$allohaApi?token_movie=$tokenMovie&token=$token"
        val body = runCatching {
            app.get(url, referer = referer, headers = embedHeaders(referer), timeout = 20).text
        }.getOrNull() ?: return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (!root.optString("status").equals("success", true)) return null
        return root.optJSONObject("data")
    }

    // ---------------------------------------------------------- Collaps-Tree

    private fun sliceBalanced(text: String, start: Int): String? {
        if (start !in text.indices || text[start] != '[') return null
        var depth = 0
        var inStr: Char? = null
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (inStr != null) {
                if (c == '\\') i++
                else if (c == inStr) inStr = null
            } else {
                when (c) {
                    '"', '\'' -> inStr = c
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) return text.substring(start, i + 1)
                    }
                }
            }
            i++
        }
        return null
    }

    private fun parseSeasonTree(html: String): JSONArray? {
        val m = Regex("""seasons\s*:\s*\[""").find(html) ?: return null
        val open = html.indexOf('[', m.range.first)
        if (open < 0) return null
        val raw = sliceBalanced(html, open) ?: return null
        return runCatching { JSONArray(raw) }.getOrNull()
    }

    private fun currentSelection(html: String): Pair<Int, Int> {
        val m = Regex("""current\s*:\s*\{([\s\S]{0,200}?)\}""").find(html) ?: return 0 to 0
        val s = Regex("""season\s*:\s*"?(\d+)""").find(m.groupValues[1])?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val e = Regex("""episode\s*:\s*"?(\d+)""").find(m.groupValues[1])?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return s to e
    }

    private fun collectDirect(html: String): List<String> {
        val out = mutableListOf<String>()
        val re = Regex(
            """https?://[^\s"'<>\\]+?\.(?:m3u8|mpd|mp4)(?![A-Za-z0-9/])(?:\?[^\s"'<>\\]*)?""",
            RegexOption.IGNORE_CASE
        )
        val haystacks = mutableListOf(html)
        runCatching {
            val decoded = java.net.URLDecoder.decode(html, "UTF-8")
            if (decoded != html) haystacks.add(decoded)
        }
        for (hay in haystacks) {
            for (m in re.findAll(hay)) {
                val u = m.value.replace("\\/", "/")
                if (!out.contains(u)) out.add(u)
            }
        }
        return out
    }

    // -------------------------------------------------------------- Detailseite

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, referer = "$mainUrl/", headers = siteHeaders()).document

        val title = cleanTitle(
            doc.selectFirst("h1")?.text()
                ?: doc.selectFirst("meta[property=og:title]")?.attr("content")
        ) ?: "Kinogo"

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.let { absolutize(it, url) }
            ?: doc.selectFirst(".pmovie__poster img, img[itemprop=image]")?.let { imgUrl(it, url) }

        val plot = doc.selectFirst(".page__text")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()

        val year = Regex("""\((\d{4})\)""").find(title)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""Год выпуска:\s*</span>\s*<span>\s*(\d{4})""").find(doc.html())
                ?.groupValues?.get(1)?.toIntOrNull()

        val tags = doc.select("a[href*=/xfsearch/], li span[itemprop=genre] a")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()

        val embed = findEmbed(doc)
        val alloha = findAlloha(doc)

        val breadcrumb = doc.selectFirst(".speedbar")?.text().orEmpty()
        val isSeries = doc.selectFirst(".js-series-season") != null ||
            title.contains("сезон", true) ||
            breadcrumb.contains("Сериалы", true) ||
            doc.selectFirst("meta[itemprop=containsSeason]") != null

        if (!isSeries) {
            val data = joinData(url, 0, 0, alloha, embed)
            val res = newMovieLoadResponse(title, url, TvType.Movie, data)
            res.posterUrl = poster
            res.plot = plot
            res.year = year
            res.tags = tags
            return res
        }

        val episodes = mutableListOf<Episode>()

        if (alloha != null) {
            val info = allohaData(alloha.first, alloha.second, url)
            val seasons = info?.optJSONObject("seasons")
            if (seasons != null) {
                for (sKey in seasons.keys()) {
                    val seasonObj = seasons.optJSONObject(sKey) ?: continue
                    val sNum = seasonObj.optInt("season", sKey.toIntOrNull() ?: 0)
                    val eps = seasonObj.optJSONObject("episodes") ?: continue
                    for (eKey in eps.keys()) {
                        val epObj = eps.optJSONObject(eKey) ?: continue
                        val eNum = epObj.optInt("episode", eKey.toIntOrNull() ?: 0)
                        if (eNum <= 0) continue
                        val ep = newEpisode(joinData(url, sNum, eNum, alloha, embed))
                        ep.season = sNum
                        ep.episode = eNum
                        ep.name = "S${sNum}E$eNum"
                        ep.posterUrl = poster
                        episodes.add(ep)
                    }
                }
            }
        }

        if (episodes.isEmpty() && embed != null) {
            val html = runCatching {
                app.get(embed, referer = url, headers = embedHeaders(url), timeout = 20).text
            }.getOrNull()
            val tree = html?.let { parseSeasonTree(it) }
            if (tree != null) {
                for (i in 0 until tree.length()) {
                    val seasonObj = tree.optJSONObject(i) ?: continue
                    val sNum = seasonObj.optInt("season")
                    val eps = seasonObj.optJSONArray("episodes") ?: continue
                    for (j in 0 until eps.length()) {
                        val epObj = eps.optJSONObject(j) ?: continue
                        val eNum = epObj.optInt("episode")
                        if (sNum <= 0 || eNum <= 0) continue
                        val ep = newEpisode(joinData(url, sNum, eNum, alloha, embed))
                        ep.season = sNum
                        ep.episode = eNum
                        ep.name = "S${sNum}E$eNum"
                        ep.posterUrl = poster
                        episodes.add(ep)
                    }
                }
            }
        }

        if (episodes.isEmpty()) {
            for ((sNum, eNum) in parseSchedule(doc)) {
                val ep = newEpisode(joinData(url, sNum, eNum, alloha, embed))
                ep.season = sNum
                ep.episode = eNum
                ep.name = "S${sNum}E$eNum"
                ep.posterUrl = poster
                episodes.add(ep)
            }
        }

        if (episodes.isEmpty()) {
            val ep = newEpisode(joinData(url, 1, 1, alloha, embed))
            ep.season = 1
            ep.episode = 1
            ep.name = "Ansehen"
            ep.posterUrl = poster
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

    private fun parseSchedule(doc: Document): List<Pair<Int, Int>> {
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

    // ------------------------------------------------------------------ Links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("|")
        val pageUrl = parts.getOrNull(0).orEmpty()
        val season = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val episode = parts.getOrNull(2)?.toIntOrNull() ?: 0
        val tokenMovie = parts.getOrNull(3).orEmpty()
        val token = parts.getOrNull(4).orEmpty()
        val embed = parts.getOrNull(5).orEmpty()

        var found = false

        if (embed.isNotEmpty()) {
            found = tryEmbed(embed, pageUrl, season, episode, callback)
        }
        if (!found && tokenMovie.isNotEmpty() && token.isNotEmpty()) {
            found = tryAlloha(tokenMovie, token, pageUrl, season, episode, subtitleCallback, callback)
        }
        if (!found) {
            found = tryPageScan(pageUrl, season, episode, subtitleCallback, callback)
        }

        println("Kinogo: loadLinks season=$season episode=$episode -> $found")
        return found
    }

    /**
     * Probiert den Collaps-Embed über alle Balancer-Domains und Notfall-Proxies.
     * Der Geo-Block betrifft nur diese HTML-Seite; die m3u8-URLs der CDNs
     * funktionieren anschließend direkt.
     */
    private suspend fun tryEmbed(
        embedUrl: String,
        pageUrl: String,
        season: Int,
        episode: Int,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val host = runCatching { URI(embedUrl).host.orEmpty() }.getOrDefault("")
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
                    app.get(url, referer = pageUrl, headers = embedHeaders(pageUrl), timeout = 20).text
                }.getOrNull() ?: continue
                if (isGeoBlocked(html)) continue
                if (emitFromEmbedHtml(html, pageUrl, season, episode, callback)) {
                    println("Kinogo: Embed ok via ${if (proxy.isEmpty()) "direkt" else proxy} / ${URI(target).host}")
                    return true
                }
            }
        }
        return false
    }

    private fun emitFromEmbedHtml(
        html: String,
        pageUrl: String,
        season: Int,
        episode: Int,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val tree = parseSeasonTree(html)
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

            val eps = seasonObj?.optJSONArray("episodes")
            if (eps != null) {
                var epObj: JSONObject? = null
                for (j in 0 until eps.length()) {
                    val o = eps.optJSONObject(j) ?: continue
                    if (wantEpisode > 0 && o.optInt("episode") == wantEpisode) {
                        epObj = o
                        break
                    }
                }
                if (epObj == null && wantEpisode <= 0) epObj = eps.optJSONObject(0)

                if (epObj != null) {
                    val label = if (wantSeason > 0) "S${wantSeason}E$wantEpisode" else "Film"
                    val hls = epObj.str("hls")
                    val dash = epObj.str("dash")
                    if (hls != null) emit("Kinogo HLS", label, hls, pageUrl, callback)
                    if (dash != null) emit("Kinogo DASH", "$label (DASH)", dash, pageUrl, callback)
                    if (hls != null || dash != null) return true
                }
            }
        }

        val direct = collectDirect(html)
        if (direct.isNotEmpty()) {
            direct.forEachIndexed { i, u -> emit("Kinogo", "Quelle ${i + 1}", u, pageUrl, callback) }
            return true
        }
        return false
    }

    private suspend fun tryAlloha(
        tokenMovie: String,
        token: String,
        pageUrl: String,
        season: Int,
        episode: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val info = allohaData(tokenMovie, token, pageUrl) ?: return false

        val iframes = mutableListOf<String>()
        if (season > 0 && episode > 0) {
            val ep = info.optJSONObject("seasons")
                ?.optJSONObject(season.toString())
                ?.optJSONObject("episodes")
                ?.optJSONObject(episode.toString()) ?: return false
            ep.str("iframe")?.let { iframes.add(it) }
            val trans = ep.optJSONObject("translation")
            if (trans != null) {
                for (k in trans.keys()) {
                    val t = trans.optJSONObject(k) ?: continue
                    t.str("iframe")?.let { iframes.add(it) }
                }
            }
        } else {
            info.str("iframe")?.let { iframes.add(it) }
        }
        if (iframes.isEmpty()) return false

        // Balancer-Hosts durchprobieren, jeweils direkt und über Proxy
        val hosts = iframes.mapNotNull { runCatching { URI(it).host }.getOrNull() }.distinct()
        val targets = mutableListOf<String>()
        for (frame in iframes) {
            targets.add(frame)
            for (h in hosts) {
                for (alt in straversHosts) {
                    if (h == alt) continue
                    val swapped = frame.replaceFirst(h, alt)
                    if (!targets.contains(swapped)) targets.add(swapped)
                }
            }
        }

        var ok = false
        for (proxy in proxies) {
            for (target in targets) {
                val url = withEpisode(viaProxy(proxy, target), season, episode)
                val html = runCatching {
                    app.get(url, referer = pageUrl, headers = embedHeaders(pageUrl), timeout = 20).text
                }.getOrNull() ?: continue
                if (isGeoBlocked(html)) continue
                val direct = collectDirect(html)
                if (direct.isNotEmpty()) {
                    direct.forEachIndexed { i, u ->
                        emit("Kinogo Alloha", "Spiegel ${i + 1}", u, pageUrl, callback)
                    }
                    return true
                }
                if (runCatching { loadExtractor(url, pageUrl, subtitleCallback, callback) }
                        .getOrDefault(false)
                ) {
                    ok = true
                    return true
                }
            }
        }
        return ok
    }

    private suspend fun tryPageScan(
        pageUrl: String,
        season: Int,
        episode: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = getDoc(pageUrl) ?: return false
        val players = mutableListOf<String>()
        for (el in doc.select("iframe[data-src], iframe[src], [data-src]")) {
            for (a in listOf("data-src", "src")) {
                val v = el.attr(a).trim()
                if (v.isEmpty() || v == "#") continue
                if (v.contains("youtube", true) || v.contains("youtu.be", true)) continue
                val abs = absolutize(v, pageUrl) ?: continue
                if (players.contains(abs)) continue
                players.add(abs)
            }
        }

        for (p in players) {
            if (runCatching { loadExtractor(p, pageUrl, subtitleCallback, callback) }
                    .getOrDefault(false)
            ) return true
        }
        return false
    }

    private suspend fun emit(
        source: String,
        label: String,
        url: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ) {
        callback.invoke(
            newExtractorLink(
                source = source,
                name = label,
                url = url,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = referer
                this.headers = mutableMapOf(
                    "Referer" to referer,
                    "Origin" to mainUrl
                )
            }
        )
    }
}

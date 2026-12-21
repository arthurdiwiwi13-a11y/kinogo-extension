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
        "/" to "Новинки",
        "/filmy/" to "Фильмы",
        "/serialy/" to "Сериалы"
    )

    private val ua =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private fun headers(extra: Map<String, String> = emptyMap()) = mapOf(
        "User-Agent" to ua,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "ru-RU,ru;q=0.9,en;q=0.8"
    ) + extra

    private fun origin(url: String): String = runCatching {
        val u = URI(url)
        "${u.scheme}://${u.host}/"
    }.getOrDefault("https://cinemar.cc/")

    private fun absolutize(raw: String, base: String): String? {
        val v = raw.trim()
        if (v.isEmpty()) return null
        if (v.startsWith("http://") || v.startsWith("https://")) return v
        if (v.startsWith("//")) return "https:$v"
        if (v.startsWith("data:")) return null
        return runCatching { URI(base).resolve(v).toString() }.getOrNull()
    }

    private fun toAny(value: Any?): Any? = when (value) {
        is JSONObject -> {
            val map = LinkedHashMap<String, Any?>()
            val keys = value.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = toAny(value.opt(k))
            }
            map
        }
        is JSONArray -> {
            val list = ArrayList<Any?>()
            for (i in 0 until value.length()) list.add(toAny(value.opt(i)))
            list
        }
        JSONObject.NULL -> null
        else -> value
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

        val inBlocks = doc.select(
            "div.shortstory a[href], div.shortstory2 a[href], div.shortstory3 a[href], " +
                "div.movie-item a[href], article a[href]"
        )
        val pool = if (inBlocks.isNotEmpty()) inBlocks else doc.select("a[href$='.html'], a[href*='.html?']")

        for (a in pool) {
            val href = absolutize(a.attr("href"), base) ?: continue
            if (!href.startsWith("http")) continue
            if (!href.contains(".html")) continue
            if (href.contains("/page/")) continue
            if (href.contains("/tags/") || href.contains("/podborki") || href.contains("/user/")) continue

            val img = a.selectFirst("img") ?: a.parent()?.selectFirst("img") ?: continue
            val poster = imgUrl(img, base) ?: continue

            val raw = a.selectFirst("h2")?.text()
                ?: img.attr("alt")
                ?: a.attr("title")
                ?: a.text()

            val title = raw
                .replace('\u00A0', ' ')
                .removePrefix("Постер ")
                .removePrefix("Постер к фильму ")
                .replace(Regex("^(Смотреть|Скачать)\\s+", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s+"), " ")
                .trim()
                .removeSuffix("...")
                .trim()

            if (title.length < 2) continue
            if (title.equals("смотреть", true)) continue
            if (!seen.add(href)) continue

            val isSeries = href.contains("/serial", true) ||
                title.contains("сезон", true) ||
                a.parent()?.selectFirst("span[class*=serial]") != null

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

    // ---------- Bilder ----------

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

    private fun ogImage(doc: Document, base: String): String? {
        val meta = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?: doc.selectFirst("meta[name=twitter:image]")?.attr("content")
        if (!meta.isNullOrBlank()) return absolutize(meta, base)
        val sel = doc.selectFirst("div.poster img, .poster img, div#poster img, img[alt*=Постер]")
            ?: doc.selectFirst("img[alt*='Постер']")
        return sel?.let { imgUrl(it, base) }
    }

    // ---------- Folgen aus Auswahlfeldern ----------

    private fun selectEpisodes(doc: Document): List<Pair<String, String>> {
        val seasons = LinkedHashSet<Int>()
        val episodes = LinkedHashMap<Int, String>()

        for (sel in doc.select("select")) {
            val opts = sel.select("option")
            if (opts.isEmpty()) continue
            val isSeason = opts.any { it.text().contains("сезон", true) }
            val isEpisode = !isSeason && opts.any {
                it.text().contains("серия", true) || it.text().contains("эпизод", true)
            }

            if (isSeason) {
                for (o in opts) {
                    val n = Regex("(\\d+)").find(o.text())?.groupValues?.get(1)?.toIntOrNull() ?: continue
                    seasons.add(n)
                }
            } else if (isEpisode) {
                for (o in opts) {
                    val value = o.attr("value").trim()
                    val pair = Regex("^(\\d+)[^0-9]+(\\d+)$").find(value)
                    if (pair != null) {
                        val s = pair.groupValues[1].toIntOrNull() ?: continue
                        val e = pair.groupValues[2].toIntOrNull() ?: continue
                        seasons.add(s)
                        episodes.putIfAbsent(e, value)
                        continue
                    }
                    val n = Regex("(\\d+)").find(o.text())?.groupValues?.get(1)?.toIntOrNull() ?: continue
                    episodes.putIfAbsent(n, value)
                }
            }
        }

        if (episodes.isEmpty()) return emptyList()
        val seasonList = if (seasons.isEmpty()) listOf(1) else seasons.toList()

        val out = mutableListOf<Pair<String, String>>()
        for (s in seasonList) {
            for ((e, value) in episodes) {
                out.add("$s||$e||$value")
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
        val year = Regex("\\((\\d{4})\\)").find(title)?.groupValues?.get(1)?.toIntOrNull()
        val tags = doc?.select("a[href*=/tags/], span.genre a")?.map { it.text().trim() }
            ?.filter { it.isNotBlank() }?.distinct().orEmpty()

        val schedule = doc?.let { parseSchedule(it) } ?: emptyMap()
        val inline = doc?.let { KinogoInline.parse(it.html()) }
        val fromSelects = doc?.let { selectEpisodes(it) }.orEmpty()

        val isSeries = inline?.seasons?.isNotEmpty() == true ||
            schedule.isNotEmpty() ||
            fromSelects.isNotEmpty() ||
            doc?.selectFirst("div.js-series-season") != null ||
            title.contains("сезон", true)

        if (!isSeries) {
            val res = newMovieLoadResponse(title, url, TvType.Movie, url)
            res.posterUrl = poster
            res.plot = plot
            res.year = year
            res.tags = tags
            return res
        }

        val episodes = mutableListOf<Episode>()

        val fromPlayer = inline?.seasons.orEmpty()
        if (fromPlayer.isNotEmpty()) {
            for (season in fromPlayer.sortedBy { it.season }) {
                val eps = season.episodes.sortedBy { it.episode?.toIntOrNull() ?: 0 }
                for (e in eps) {
                    val num = e.episode?.toIntOrNull() ?: continue
                    val ep = newEpisode("$url||${season.season}||$num||")
                    ep.season = season.season
                    ep.episode = num
                    ep.name = schedule["${season.season}:$num"] ?: "Серия $num"
                    ep.posterUrl = poster
                    episodes.add(ep)
                }
            }
        }

        if (episodes.isEmpty() && schedule.isNotEmpty()) {
            for ((key, epName) in schedule) {
                val s = key.substringBefore(":").toIntOrNull() ?: continue
                val e = key.substringAfter(":").toIntOrNull() ?: continue
                val ep = newEpisode("$url||$s||$e||")
                ep.season = s
                ep.episode = e
                ep.name = epName
                ep.posterUrl = poster
                episodes.add(ep)
            }
        }

        if (episodes.isEmpty() && fromSelects.isNotEmpty()) {
            for (row in fromSelects) {
                val parts = row.split("||")
                val s = parts.getOrNull(0)?.toIntOrNull() ?: continue
                val e = parts.getOrNull(1)?.toIntOrNull() ?: continue
                val value = parts.getOrNull(2).orEmpty()
                val ep = newEpisode("$url||$s||$e||$value")
                ep.season = s
                ep.episode = e
                ep.name = schedule["$s:$e"] ?: "Серия $e"
                ep.posterUrl = poster
                episodes.add(ep)
            }
        }

        if (episodes.isEmpty()) {
            val ep = newEpisode("$url||1||1||")
            ep.season = 1
            ep.episode = 1
            ep.name = "Смотреть"
            ep.posterUrl = poster
            episodes.add(ep)
        }

        val sorted = episodes.sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))
        val res = newTvSeriesLoadResponse(title, url, TvType.TvSeries, sorted)
        res.posterUrl = poster
        res.plot = plot
        res.year = year
        res.tags = tags
        return res
    }

    private fun parseSchedule(doc: Document): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val re = Regex("(\\d+)[^0-9]+сезон[^0-9]+(\\d+)[^0-9]+серия", RegexOption.IGNORE_CASE)
        for (block in doc.select("div.js-series-season")) {
            for (tr in block.select("tr")) {
                val cells = tr.select("td")
                if (cells.size < 2) continue
                val label = cells[0].text().replace('\u00A0', ' ')
                val m = re.find(label) ?: continue
                val epName = cells[1].text().trim()
                if (epName.isNotBlank()) out["${m.groupValues[1]}:${m.groupValues[2]}"] = epName
            }
        }
        return out
    }

    // ---------- Player-Kandidaten finden ----------

    private fun playerCandidates(doc: Document, pageUrl: String): List<String> {
        val out = LinkedHashSet<String>()

        fun add(raw: String?) {
            val v = raw?.trim().orEmpty()
            if (v.isEmpty() || v == "#" || v == "0") return
            if (v.equals("null", true) || v.equals("undefined", true)) return
            val abs = absolutize(v, pageUrl) ?: return
            if (!abs.startsWith("http")) return
            val low = abs.lowercase()
            if (low.contains("youtube") || low.contains("youtu.be")) return
            if (low.contains("trailer") || low.contains("трейлер")) return
            if (low.endsWith(".jpg") || low.endsWith(".jpeg") || low.endsWith(".png") ||
                low.endsWith(".webp") || low.endsWith(".gif") || low.endsWith(".svg")
            ) return
            if (low.contains("/uploads/") || low.contains("/poster")) return
            if (low.contains("/embed") || low.contains("player") || low.contains("datavex") ||
                low.contains("cinemar") || low.contains("sevstar") || low.contains("alloha") ||
                low.contains("videocdn") || low.contains("ashdi") || low.contains("sibnet") ||
                low.contains("kodik") || low.contains("collaps") || low.contains("vk.com") ||
                low.contains("ok.ru") || low.contains(".m3u8") || low.contains(".mp4") ||
                low.contains("iframe")
            ) out.add(abs)
        }

        for (el in doc.select(
            "li[data-provider], div[data-provider], [data-src], [data-url], [data-player], " +
                "[data-file], [data-video], iframe, option, source, a[href*=embed]"
        )) {
            for (attr in listOf("data-src", "data-url", "data-player", "data-file", "data-video", "value", "src", "href")) {
                add(el.attr(attr))
            }
        }

        for (script in doc.select("script")) {
            val text = script.data() + "\n" + script.html()
            if (text.isBlank()) continue
            for (m in Regex("https?:\\\\?/\\\\?/[^\"'\\s<>()]+").findAll(text)) {
                add(m.value.replace("\\/", "/"))
            }
        }

        return out.toList()
    }

    // ---------- Links ----------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("||")
        val pageUrl = parts.getOrNull(0) ?: return false
        val season = parts.getOrNull(1)?.toIntOrNull()
        val episode = parts.getOrNull(2)?.toIntOrNull()
        val direct = parts.getOrNull(3)?.trim().orEmpty()

        var found = false

        if (direct.isNotEmpty()) {
            val directUrl = absolutize(direct, pageUrl)
            if (directUrl != null && directUrl.contains("/embed")) {
                found = tryPlayer(directUrl, pageUrl, season, episode, subtitleCallback, callback)
            }
        }

        if (!found) {
            val pageHtml = runCatching {
                app.get(pageUrl, referer = "$mainUrl/", headers = headers()).text
            }.getOrNull()

            if (pageHtml != null) {
                val directInline = KinogoInline.parse(pageHtml)
                if (directInline != null) {
                    found = emitInline(directInline, pageUrl, season, episode, subtitleCallback, callback)
                }
                if (!found) {
                    val blob = Regex("\"file\"\\s*:\\s*\"(#2[^\"]+)\"").find(pageHtml)?.groupValues?.get(1)
                    if (blob != null) {
                        val tracks = runCatching { decodeBlob(blob) }.getOrNull()
                        if (!tracks.isNullOrEmpty()) {
                            found = emitLegacy(tracks, pageUrl, season, episode, callback)
                        }
                    }
                }
                if (!found) {
                    val doc = org.jsoup.Jsoup.parse(pageHtml, pageUrl)
                    for (candidate in playerCandidates(doc, pageUrl)) {
                        if (tryPlayer(candidate, pageUrl, season, episode, subtitleCallback, callback)) {
                            found = true
                            break
                        }
                    }
                }
            }
        }

        return found
    }

    private suspend fun tryPlayer(
        playerUrl: String,
        pageUrl: String,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val html = runCatching {
            app.get(playerUrl, referer = pageUrl, headers = headers()).text
        }.getOrNull() ?: return false

        val inline = KinogoInline.parse(html)
        if (inline != null && emitInline(inline, playerUrl, season, episode, subtitleCallback, callback)) {
            return true
        }

        val blob = Regex("\"file\"\\s*:\\s*\"(#2[^\"]+)\"").find(html)?.groupValues?.get(1)
        if (blob != null) {
            val tracks = runCatching { decodeBlob(blob) }.getOrNull()
            if (!tracks.isNullOrEmpty() && emitLegacy(tracks, playerUrl, season, episode, callback)) {
                return true
            }
        }

        val m3u8 = Regex("https?://[^\"'\\s<>()]+\\.m3u8[^\"'\\s<>()]*").find(html)?.value
        if (m3u8 != null) {
            emit("Kinogo", "HLS", m3u8, origin(playerUrl), callback)
            return true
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
                this.headers = mapOf("Referer" to referer, "User-Agent" to ua)
            }
        )
    }

    private suspend fun emitInline(
        inline: KinogoInline,
        playerUrl: String,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val referer = origin(playerUrl)

        if (inline.seasons.isNotEmpty()) {
            val wantedSeason = season ?: (inline.seasons.minOfOrNull { it.season } ?: 1)
            val wantedEpisode = episode ?: 1
            val seasonBlock = inline.seasons.firstOrNull { it.season == wantedSeason } ?: return false
            val ep = seasonBlock.episodes
                .firstOrNull { it.episode?.toIntOrNull() == wantedEpisode } ?: return false
            val hls = ep.hls ?: return false

            ep.cc?.forEach { cc ->
                val u = cc.url ?: return@forEach
                subtitleCallback.invoke(SubtitleFile(cc.name ?: "Субтитры", u))
            }

            val names = ep.audio?.names.orEmpty()
            if (names.isEmpty()) {
                emit("Kinogo", "S${wantedSeason}E$wantedEpisode", hls, referer, callback)
            } else {
                names.forEach { n ->
                    emit("Kinogo · $n", "S${wantedSeason}E$wantedEpisode · $n", hls, referer, callback)
                }
            }
            return true
        }

        val film = inline.film ?: return false
        inline.subtitles.forEach { cc ->
            val u = cc.url ?: return@forEach
            subtitleCallback.invoke(SubtitleFile(cc.name ?: "Субтитры", u))
        }
        val names = inline.audioNames
        if (names.isEmpty()) {
            emit("Kinogo", "Фильм", film, referer, callback)
        } else {
            names.forEach { n -> emit("Kinogo · $n", "Фильм · $n", film, referer, callback) }
        }
        return true
    }

    // ---------- Alter Player (cinemar) ----------

    private fun decodeBlob(raw: String): List<KinogoTrack> {
        val s = raw.removePrefix("#2")
        if (s.length < 3) return emptyList()
        val delim = s.substring(0, 2).toIntOrNull()?.toChar() ?: '#'
        val chunks = s.substring(2).split(delim).map { chunk ->
            val t = chunk.last().digitToIntOrNull() ?: 0
            if (chunk.length > 32) {
                chunk.substring(2 * t, chunk.length - 3 * t - 1) + chunk.substring(0, t)
            } else chunk
        }
        var b64 = chunks.joinToString("")
        while (b64.length % 4 != 0) b64 += "="
        val json = jsUnescape(String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT)))
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = ArrayList<KinogoTrack>()
        for (i in 0 until arr.length()) out.add(track(arr.optJSONObject(i)))
        return out
    }

    private fun track(o: JSONObject?): KinogoTrack {
        if (o == null) return KinogoTrack()
        val folderArr = o.optJSONArray("folder")
        val folder = folderArr?.let { f ->
            (0 until f.length()).mapNotNull { track(f.optJSONObject(it)) }
        }
        return KinogoTrack(
            o.optString("title").ifBlank { null },
            toAny(o.opt("data")),
            folder
        )
    }

    private fun jsUnescape(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 1 < s.length) {
                if (s[i + 1] == 'u' && i + 5 < s.length) {
                    val code = s.substring(i + 2, i + 6).toIntOrNull(16)
                    if (code != null) {
                        sb.append(code.toChar())
                        i += 6
                        continue
                    }
                } else if (i + 2 < s.length) {
                    val code = s.substring(i + 1, i + 3).toIntOrNull(16)
                    if (code != null) {
                        sb.append(code.toChar())
                        i += 3
                        continue
                    }
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    private suspend fun emitLegacy(
        tracks: List<KinogoTrack>,
        playerUrl: String,
        season: Int?,
        episode: Int?,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val referer = origin(playerUrl)
        val api = "https://cinemar.cc/api/playlist/load"

        val chosen: List<KinogoTrack> = if (season != null && episode != null) {
            tracks.getOrNull(season - 1)
                ?.folder?.getOrNull(episode - 1)
                ?.folder.orEmpty()
        } else tracks

        var ok = false
        for (t in chosen) {
            val payload = t.data ?: continue
            val body = runCatching {
                app.post(
                    api,
                    referer = playerUrl,
                    headers = headers(mapOf("Content-Type" to "application/json")),
                    json = payload
                ).text
            }.getOrNull() ?: continue

            val file = Regex("\"file\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1) ?: continue
            emit("Kinogo · ${t.title ?: "Плеер"}", t.title ?: "Плеер", file, referer, callback)
            ok = true
        }
        return ok
    }
}

// ---------- Datenmodelle ----------

class KinogoInline(
    val film: String?,
    val seasons: List<KinogoSeason>,
    val audioNames: List<String>,
    val subtitles: List<KinogoSub>
) {
    companion object {
        fun parse(html: String): KinogoInline? {
            val idx = html.indexOf("makePlayer(")
            if (idx < 0) return null
            val open = idx + "makePlayer".length
            val body = balanced(html, open, '(', ')') ?: return null

            val seasons = seasons(body)
            val film = if (seasons.isEmpty()) {
                Regex("hls:\\s*\"(https?://[^\"]+)\"").find(body)?.groupValues?.get(1)
            } else null
            val audio = if (seasons.isEmpty()) names(body) else emptyList()
            val subs = if (seasons.isEmpty()) subs(body) else emptyList()
            return KinogoInline(film, seasons, audio, subs)
        }

        private fun seasons(body: String): List<KinogoSeason> {
            val json = jsonArrayAfter("seasons: ", body) ?: return emptyList()
            val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
            val out = ArrayList<KinogoSeason>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val epsArr = o.optJSONArray("episodes") ?: continue
                val eps = ArrayList<KinogoEpisode>()
                for (j in 0 until epsArr.length()) {
                    val e = epsArr.optJSONObject(j) ?: continue
                    val nArr = e.optJSONObject("audio")?.optJSONArray("names")
                    val audio = nArr?.let { n ->
                        KinogoAudio((0 until n.length()).map { n.optString(it) })
                    }
                    val cArr = e.optJSONArray("cc")
                    val cc = cArr?.let { c ->
                        (0 until c.length()).mapNotNull { k ->
                            c.optJSONObject(k)?.let { s ->
                                KinogoSub(
                                    s.optString("url").ifBlank { null },
                                    s.optString("name").ifBlank { null }
                                )
                            }
                        }
                    }
                    eps.add(
                        KinogoEpisode(
                            e.optString("episode").ifBlank { null },
                            e.optString("hls").ifBlank { null },
                            audio,
                            cc
                        )
                    )
                }
                out.add(KinogoSeason(o.optInt("season", 0), eps))
            }
            return out
        }

        private fun names(body: String): List<String> {
            val json = jsonArrayAfter("\"names\":", body) ?: return emptyList()
            val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
            return (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
        }

        private fun subs(body: String): List<KinogoSub> {
            val key = body.indexOf("\"cc\":")
            if (key < 0) return emptyList()
            val open = body.indexOf('[', key)
            if (open < 0) return emptyList()
            val json = balanced(body, open, '[', ']') ?: return emptyList()
            val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { o ->
                    KinogoSub(
                        o.optString("url").ifBlank { null },
                        o.optString("name").ifBlank { null }
                    )
                }
            }
        }

        private fun jsonArrayAfter(key: String, text: String): String? {
            val k = text.indexOf(key)
            if (k < 0) return null
            val open = text.indexOf('[', k + key.length)
            if (open < 0) return null
            return balanced(text, open, '[', ']')
        }

        private fun balanced(text: String, openIndex: Int, open: Char, close: Char): String? {
            if (openIndex !in text.indices || text[openIndex] != open) return null
            var depth = 0
            var inStr = false
            var esc = false
            val start = openIndex + 1
            var i = openIndex
            while (i < text.length) {
                val c = text[i]
                if (inStr) {
                    if (esc) esc = false
                    else if (c == '\\') esc = true
                    else if (c == '"') inStr = false
                } else {
                    when (c) {
                        '"' -> inStr = true
                        open -> depth++
                        close -> {
                            depth--
                            if (depth == 0) return text.substring(start, i)
                        }
                    }
                }
                i++
            }
            return null
        }
    }
}

class KinogoSeason(
    var season: Int = 0,
    var episodes: List<KinogoEpisode> = emptyList()
)

class KinogoEpisode(
    var episode: String? = null,
    var hls: String? = null,
    var audio: KinogoAudio? = null,
    var cc: List<KinogoSub>? = null
)

class KinogoAudio(
    var names: List<String> = emptyList(),
    var order: List<Int>? = null
)

class KinogoSub(
    var url: String? = null,
    var name: String? = null
)

class KinogoTrack(
    var title: String? = null,
    var data: Any? = null,
    var folder: List<KinogoTrack>? = null
)

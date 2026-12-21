package de.venice.kinogo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.Base64

class KinogoProvider : MainAPI() {
    override var mainUrl = "https://kinogo.gs"
    override var name = "Kinogo"
    override val hasMainPage = true
    override var lang = "ru"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36",
        "Accept-Language" to "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/films/" to "Filme",
        "$mainUrl/serial-online/" to "Serien",
        "$mainUrl/novinki/" to "Neuheiten"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val url = if (page <= 1) request.data else "${request.data.trimEnd('/')}/page/$page/"
        val document = app.get(url, headers = headers).document
        val items = parseItems(document)
        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        val response = app.post(
            "$mainUrl/index.php?do=search",
            data = mapOf(
                "do" to "search",
                "subaction" to "search",
                "story" to query
            ),
            headers = headers
        ).document
        return parseItems(response)
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url, headers = headers).document
        val title = document.selectFirst("h1")?.text()?.trim() ?: document.title().substringBefore(" - ").trim()
        val poster = extractPoster(document)
        val description = document.selectFirst("meta[name=description]")?.attr("content")?.trim() ?: ""
        val year = Regex("""\b(19|20)\d{2}\b""").find(title)?.value?.toIntOrNull()

        // Serienerkennung: Titel enthält "сезон" oder URL enthält "/serial"
        val isSeries = title.contains("сезон", true) || url.contains("/serial", true)

        return if (isSeries) {
            // Episoden aus dem Dokument extrahieren (verschiedene Methoden)
            val episodes = extractEpisodes(document, url)
            
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.posterHeaders = headers + ("Referer" to "$mainUrl/")
                this.plot = description
                this.year = year
            }
        } else {
            // Für Filme: Die "Episoden"-Daten sind die Player-URLs
            val movieLinks = extractPlayerUrls(document)
            newMovieLoadResponse(title, url, TvType.Movie, movieLinks) {
                this.posterUrl = poster
                this.posterHeaders = headers + ("Referer" to "$mainUrl/")
                this.plot = description
                this.year = year
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        // data kann eine direkte URL oder eine serialisierte Liste von URLs sein
        val urls = if (data.startsWith("[")) {
            try {
                AppUtils.parseJson<List<String>>(data)
            } catch (e: Exception) {
                listOf(data)
            }
        } else {
            listOf(data)
        }

        for (url in urls) {
            if (url.contains(".m3u8") || url.contains(".mp4")) {
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = name,
                        url = url,
                        type = if (url.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "$mainUrl/"
                        this.headers = headers
                    }
                )
                found = true
            } else {
                // Externe Player-URL (z.B. datavex.ws) laden und darin nach Video-URL suchen
                val playerDocument = app.get(url, headers = headers + ("Referer" to "$mainUrl/")).document
                val videoUrl = extractVideoUrlFromPlayer(playerDocument, url)
                if (videoUrl != null) {
                    callback.invoke(
                        newExtractorLink(
                            source = name,
                            name = name,
                            url = videoUrl,
                            type = if (videoUrl.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = "$mainUrl/"
                            this.headers = headers
                        }
                    )
                    found = true
                } else {
                    // Fallback: loadExtractor versuchen
                    if (loadExtractor(url, "$mainUrl/", subtitleCallback, callback)) {
                        found = true
                    }
                }
            }
        }
        return found
    }

    // --- Hilfsfunktionen ---

    private fun parseItems(document: Document): List<SearchResponse> {
        return document.select("a[href$='.html']").mapNotNull { link ->
            val url = fixUrlNull(link.attr("href")) ?: return@mapNotNull null
            val img = link.selectFirst("img") ?: return@mapNotNull null

            val rawTitle = img.attr("alt").trim().ifEmpty { link.text().trim() }
            val title = rawTitle.removePrefix("Постер ").trim()
            if (title.isBlank()) return@mapNotNull null

            val poster = fixUrlNull(img.attr("src")) ?: return@mapNotNull null
            val isSeries = title.contains("сезон", true)

            if (isSeries) {
                newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                    this.posterUrl = poster
                    this.posterHeaders = headers
                }
            } else {
                newMovieSearchResponse(title, url, TvType.Movie) {
                    this.posterUrl = poster
                    this.posterHeaders = headers
                }
            }
        }.distinctBy { it.url }
    }

    private fun extractPoster(document: Document): String? {
        val ogImage = document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
        if (!ogImage.isNullOrEmpty()) return fixUrlNull(ogImage)
        val img = document.selectFirst(".poster img, .short-img img, .full-img img")
        return extractImageUrl(img?.parent() ?: document.body())
    }

    private fun extractImageUrl(element: Element): String? {
        val img = element.selectFirst("img") ?: return null
        val candidates = listOf(
            img.attr("data-src"),
            img.attr("data-lazy-src"),
            img.attr("data-original"),
            img.attr("src")
        )
        for (raw in candidates) {
            val cleaned = raw.substringBefore(" ").trim()
            if (cleaned.isNotEmpty() && !cleaned.startsWith("data:") && !cleaned.contains("placeholder", true)) {
                return fixUrlNull(cleaned)
            }
        }
        return null
    }

    // Extrahiert Episoden aus dem Dokument (verschiedene Methoden)
    private fun extractEpisodes(document: Document, pageUrl: String): List<Episode> {
        val episodes = mutableListOf<Episode>()

        // Methode 1: Suche nach "Расписание сериала" und parse die Links
        val scheduleSection = document.selectFirst("div.serial-schedule, div.episodes, div.season-list")
        if (scheduleSection != null) {
            scheduleSection.select("a[href]").forEachIndexed { index, a ->
                val epUrl = fixUrl(a.attr("href"))
                val epNum = index + 1
                episodes.add(
                    newEpisode(epUrl) {
                        this.name = "Folge $epNum"
                        this.season = 1
                        this.episode = epNum
                        this.posterUrl = extractPoster(document)
                    }
                )
            }
        }

        // Methode 2: Suche in Script-Tags nach JSON-ähnlichen Episodenlisten
        if (episodes.isEmpty()) {
            val scripts = document.select("script")
            for (script in scripts) {
                val scriptData = script.data()
                // Suche nach Mustern wie "episodes": [...] oder ähnlichen
                val jsonPattern = Regex("""\[.*?\]""")
                val matches = jsonPattern.findAll(scriptData)
                for (match in matches) {
                    val jsonStr = match.value
                    if (jsonStr.contains("серия") || jsonStr.contains("episode") || jsonStr.contains("iframe")) {
                        // Versuche, die Episoden-URLs zu extrahieren
                        val urlPattern = Regex("""https?://[^"'\s]+""")
                        val urls = urlPattern.findAll(jsonStr).map { it.value }.toList()
                        if (urls.isNotEmpty()) {
                            urls.forEachIndexed { index, url ->
                                episodes.add(
                                    newEpisode(url) {
                                        this.name = "Folge ${index + 1}"
                                        this.season = 1
                                        this.episode = index + 1
                                        this.posterUrl = extractPoster(document)
                                    }
                                )
                            }
                            break
                        }
                    }
                }
                if (episodes.isNotEmpty()) break
            }
        }

        // Methode 3: Fallback - Erstelle eine einzelne Episode mit der Seiten-URL
        if (episodes.isEmpty()) {
            val playerUrls = extractPlayerUrls(document)
            if (playerUrls.isNotEmpty()) {
                episodes.add(
                    newEpisode(playerUrls) {
                        this.name = "Alle Folgen"
                        this.season = 1
                        this.episode = 1
                        this.posterUrl = extractPoster(document)
                    }
                )
            } else {
                episodes.add(
                    newEpisode(pageUrl) {
                        this.name = "Alle Folgen"
                        this.season = 1
                        this.episode = 1
                        this.posterUrl = extractPoster(document)
                    }
                )
            }
        }

        return episodes
    }

    // Extrahiert Player-URLs (Iframes oder Script-URLs)
    private fun extractPlayerUrls(document: Document): List<String> {
        val urls = mutableListOf<String>()

        // 1. Iframes
        document.select("iframe").forEach { iframe ->
            val src = iframe.attr("src").trim()
            if (src.isNotEmpty() && !src.contains("youtube") && !src.contains("trailer")) {
                urls.add(fixUrl(src))
            }
        }

        // 2. Script-Tags nach URLs durchsuchen
        if (urls.isEmpty()) {
            val html = document.html()
            val urlPatterns = listOf(
                Regex("""https?://[^"'\s<>]+\.(?:m3u8|mp4)[^"'\s<>]*"""),
                Regex("""https?://(?:api\.datavex\.ws|datavex\.ws|vk\.com|ok\.ru|sibnet\.ru)[^"'\s<>]+""")
            )
            for (pattern in urlPatterns) {
                pattern.findAll(html).forEach { match ->
                    val url = match.value.replace("\\/", "/")
                    if (!urls.contains(url)) {
                        urls.add(url)
                    }
                }
            }
        }

        // 3. Base64-kodierte URLs in Scripts finden
        if (urls.isEmpty()) {
            val scripts = document.select("script")
            for (script in scripts) {
                val data = script.data()
                // Suche nach langen Base64-Strings
                val base64Pattern = Regex("""[A-Za-z0-9+/=]{50,}""")
                val matches = base64Pattern.findAll(data)
                for (match in matches) {
                    val decoded = tryDecodeBase64(match.value)
                    if (decoded != null && (decoded.startsWith("http") || decoded.contains(".m3u8") || decoded.contains(".mp4"))) {
                        urls.add(decoded)
                    }
                }
            }
        }

        return urls.distinct()
    }

    // Extrahiert die Video-URL aus einer Player-Seite (z.B. datavex.ws)
    private fun extractVideoUrlFromPlayer(document: Document, playerUrl: String): String? {
        // 1. Suche nach direkten Video-URLs im HTML
        val html = document.html()
        val videoPatterns = listOf(
            Regex("""https?://[^"'\s<>]+\.(?:m3u8|mp4)[^"'\s<>]*"""),
            Regex("""file\s*:\s*["']([^"']+)["']"""),
            Regex("""src\s*:\s*["']([^"']+\.(?:m3u8|mp4)[^"']*)["']""")
        )
        for (pattern in videoPatterns) {
            val match = pattern.find(html)
            if (match != null) {
                val url = match.groupValues.lastOrNull() ?: match.value
                if (url.contains(".m3u8") || url.contains(".mp4")) {
                    return url.replace("\\/", "/")
                }
            }
        }

        // 2. Suche nach Base64-kodierten URLs
        val base64Pattern = Regex("""[A-Za-z0-9+/=]{40,}""")
        val matches = base64Pattern.findAll(html)
        for (match in matches) {
            val decoded = tryDecodeBase64(match.value)
            if (decoded != null && (decoded.contains(".m3u8") || decoded.contains(".mp4"))) {
                return decoded
            }
        }

        // 3. Suche nach iframes in der Player-Seite
        document.select("iframe").forEach { iframe ->
            val src = iframe.attr("src").trim()
            if (src.isNotEmpty() && (src.contains(".m3u8") || src.contains(".mp4"))) {
                return fixUrl(src)
            }
        }

        return null
    }

    private fun tryDecodeBase64(input: String): String? {
        return try {
            val decodedBytes = Base64.getDecoder().decode(input)
            String(decodedBytes)
        } catch (e: Exception) {
            null
        }
    }
}

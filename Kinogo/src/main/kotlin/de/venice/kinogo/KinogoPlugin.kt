kotlin
package de.venice.kinogo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class KinogoPlugin : MainAPI() {
    override var mainUrl = "https://kinogo.gs"
    override var name = "Kinogo"
    override val hasMainPage = true
    override var lang = "ru"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val headers = mapOf(
        "User-Agent" to userAgent,
        "Accept-Language" to "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/films/" to "Filme",
        "$mainUrl/serialy/" to "Serien",
        "$mainUrl/novinki/" to "Neuheiten"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val url = when {
            page <= 1 -> request.data
            request.data.contains("?") -> "${request.data}&page=$page"
            else -> "${request.data.trimEnd('/')}/page/$page/"
        }
        val document = app.get(url, headers = headers).document
        val items = parseItems(document)
        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val urls = listOf(
            "$mainUrl/search/?q=$encoded",
            "$mainUrl/index.php?do=search&subaction=search&story=$encoded"
        )
        for (url in urls) {
            val document = app.get(url, headers = headers).document
            val items = parseItems(document)
            if (items.isNotEmpty()) return items
        }
        return emptyList()
    }

    override suspend fun load(url: String): LoadResponse? {
        val cleanUrl = url.substringBefore("#")
        val document = app.get(cleanUrl, headers = headers).document

        val title = document.select("h1").firstOrNull()?.text()?.trim()
            ?: document.title().substringBefore(" - ").trim()

        val poster = extractPoster(document)
        val description = document.select("meta[name=description]").attr("content").trim()
            .ifEmpty { document.select(".prestory, .description, .full-text").text().trim() }

        val year = Regex("""\b(19|20)\d{2}\b""").find(title + " " + document.text())?.value?.toIntOrNull()
        val isSeries = detectSeries(cleanUrl, document)

        return if (isSeries) {
            val episodes = extractEpisodes(document, cleanUrl, poster, description)
            newTvSeriesLoadResponse(title, cleanUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.posterHeaders = headers + ("Referer" to "$mainUrl/")
                this.plot = description
                this.year = year
            }
        } else {
            newMovieLoadResponse(title, cleanUrl, TvType.Movie, cleanUrl) {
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

        if (data.startsWith("http") && (data.contains(".m3u8") || data.contains(".mp4"))) {
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = name,
                    url = data,
                    type = if (data.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = "$mainUrl/"
                    this.headers = headers
                }
            )
            return true
        }

        val baseUrl = data.substringBefore("#")
        val fragment = data.substringAfter("#", "")
        val fragmentParams = fragment.split("&").mapNotNull {
            val parts = it.split("=")
            if (parts.size == 2) parts[0] to parts[1] else null
        }.toMap()

        val selectedVoice = fragmentParams["voice"]?.let { java.net.URLDecoder.decode(it, "UTF-8") }
        val document = app.get(baseUrl, headers = headers).document

        val candidates = linkedMapOf<String, String>()

        document.select("iframe").forEach { iframe ->
            val src = listOf("src", "data-src", "data-lazy-src")
                .map { iframe.attr(it).trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("about:") }
            if (src != null && isAllowedPlayerUrl(src)) {
                candidates[fixUrl(src)] = selectedVoice ?: "Player"
            }
        }

        document.select("[data-src], [data-player], [data-url], [data-file], [data-video]").forEach { el ->
            val attr = listOf("data-src", "data-player", "data-url", "data-file", "data-video")
                .map { el.attr(it).trim() }
                .firstOrNull { it.startsWith("http") || it.contains(".m3u8") || it.contains(".mp4") || it.contains("iframe") }
            if (attr != null && isAllowedPlayerUrl(attr)) {
                val fixed = fixUrl(attr)
                val label = el.text().trim().ifEmpty { selectedVoice ?: "Player" }
                candidates[fixed] = label
            }
        }

        document.select("video source, video").forEach { video ->
            val src = video.attr("src").trim().ifEmpty { video.attr("data-src").trim() }
            if (src.isNotEmpty() && isAllowedPlayerUrl(src)) {
                candidates[fixUrl(src)] = selectedVoice ?: "Video"
            }
        }

        val html = document.html()
        val regexUrls = listOf(
            Regex("""https?://[^"'\s<>]+\.(?:m3u8|mp4)[^"'\s<>]*"""),
            Regex("""https?://(?:alloha|kodik|videocdn|sibnet|vk\.com|vkvideo|ok\.ru|mail\.ru|rutube|collaps|ashdi|hdvb|videospider|moonwalk|kinoplay|kinokrad|bazon)[^"'\s<>]+""")
        )
        regexUrls.forEach { regex ->
            regex.findAll(html).forEach { match ->
                val candidate = match.value.replace("\\/", "/").trim()
                if (isAllowedPlayerUrl(candidate)) {
                    candidates[fixUrl(candidate)] = selectedVoice ?: "Player"
                }
            }
        }

        for ((linkUrl, rawLabel) in candidates) {
            if (linkUrl.contains(".m3u8") || linkUrl.contains(".mp4")) {
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "$name - $rawLabel",
                        url = linkUrl,
                        type = if (linkUrl.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "$mainUrl/"
                        this.headers = headers
                    }
                )
                found = true
            } else {
                val loaded = loadExtractor(linkUrl, "$mainUrl/", subtitleCallback, callback)
                if (loaded) found = true
            }
        }

        return found
    }

    private fun parseItems(document: Document): List<SearchResponse> {
        val elements = document.select(
            "div.short-story, article.short-story, div.movie-item, div.short-item, div.news-item"
        )
        return elements.mapNotNull { element ->
            val linkEl = element.select("a").firstOrNull { it.attr("href").isNotBlank() } ?: return@mapNotNull null
            val url = fixUrlNull(linkEl.attr("href")) ?: return@mapNotNull null
            if (!url.startsWith(mainUrl)) return@mapNotNull null

            val title = element.select(".short-title, .movie-title, h2, h3").text().trim()
                .ifEmpty { linkEl.attr("title").trim() }
                .ifEmpty { linkEl.text().trim() }
            if (title.isBlank()) return@mapNotNull null

            val poster = extractImageUrl(element)
            val isSeries = isSeriesItem(url, element, title)

            if (isSeries) {
                newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                    this.posterUrl = poster
                    this.posterHeaders = headers + ("Referer" to "$mainUrl/")
                }
            } else {
                newMovieSearchResponse(title, url, TvType.Movie) {
                    this.posterUrl = poster
                    this.posterHeaders = headers + ("Referer" to "$mainUrl/")
                }
            }
        }.distinctBy { it.url }
    }

    private fun isSeriesItem(url: String, element: Element?, title: String): Boolean {
        if (url.contains("/serial", true) || url.contains("/series", true)) return true
        val combined = (element?.text() ?: "") + " " + title
        return combined.contains("сериал", true) ||
            combined.contains("сезон", true) ||
            combined.contains("серия", true)
    }

    private fun detectSeries(url: String, document: Document): Boolean {
        if (url.contains("/serial", true) || url.contains("/series", true)) return true

        val text = document.text()
        val hasSeasonSelect = document.select("select").any { select ->
            select.text().contains("сезон", true) || select.attr("name").contains("season", true)
        }
        val hasEpisodeSelect = document.select("select").any { select ->
            select.text().contains("серия", true) || select.attr("name").contains("episode", true)
        }
        val hasSeriesBlocks = document.select(
            "div.season, .serial-schedule, .episodes, .season-list, .episodes-list, [data-season]"
        ).isNotEmpty()

        return hasSeasonSelect || hasEpisodeSelect || hasSeriesBlocks ||
            text.contains("Расписание сериала", true) ||
            text.contains("все серии сезона", true)
    }

    private fun extractEpisodes(
        document: Document,
        pageUrl: String,
        poster: String?,
        description: String?
    ): List<Episode> {
        val result = mutableListOf<Episode>()

        val voices = document.select("select").firstOrNull { select ->
            val txt = select.text()
            txt.contains("NovaFilm", true) || txt.contains("Fox", true) ||
                txt.contains("Eng.Original", true) || txt.contains("Двоголосий", true) ||
                txt.contains("Плеер", true)
        }?.select("option")?.map { it.text().trim() }?.filter { it.isNotEmpty() }?.distinct()
            ?: emptyList()

        val episodeLinks = document.select(
            ".serial-schedule a[href], .episodes a[href], .season a[href], a.episode[href], a[href*='episode'], a[href*='season']"
        ).filter { it.text().contains("серия", true) || it.text().contains("эпизод", true) }

        if (episodeLinks.isNotEmpty()) {
            episodeLinks.forEachIndexed { index, a ->
                val text = a.text().trim()
                val epNumber = Regex("""(\d+)""").find(text)?.value?.toIntOrNull() ?: (index + 1)
                val seasonNumber = findSeasonNumber(a, index)
                val href = a.attr("href").trim()
                val epUrl = when {
                    href.startsWith("http") -> "$href#season=$seasonNumber&episode=$epNumber"
                    href.startsWith("#") -> "$pageUrl$href"
                    else -> fixUrl(href) + "#season=$seasonNumber&episode=$epNumber"
                }
                result.add(
                    newEpisode(epUrl) {
                        this.name = "Staffel $seasonNumber - Folge $epNumber"
                        this.season = seasonNumber
                        this.episode = epNumber
                        this.posterUrl = poster
                        this.description = description
                    }
                )
            }
            return result.distinctBy { it.data }
        }

        val seasonOptions = document.select("select").firstOrNull { select ->
            select.text().contains("сезон", true) || select.attr("name").contains("season", true)
        }?.select("option")?.mapNotNull { opt ->
            Regex("""(\d+)""").find(opt.text())?.value?.toIntOrNull()
        }?.distinct()?.ifEmpty { listOf(1) } ?: listOf(1)

        val episodeOptions = document.select("select").firstOrNull { select ->
            select.text().contains("серия", true) || select.attr("name").contains("episode", true)
        }?.select("option")?.mapNotNull { opt ->
            Regex("""(\d+)""").find(opt.text())?.value?.toIntOrNull()
        }?.distinct()?.ifEmpty { listOf(1) } ?: listOf(1)

        val voiceList = voices.ifEmpty { listOf("default") }

        for (season in seasonOptions) {
            for (episode in episodeOptions) {
                val encodedVoice = URLEncoder.encode(voiceList.first(), "UTF-8")
                val epUrl = "$pageUrl#season=$season&episode=$episode&voice=$encodedVoice"
                result.add(
                    newEpisode(epUrl) {
                        this.name = "Staffel $season - Folge $episode"
                        this.season = season
                        this.episode = episode
                        this.posterUrl = poster
                        this.description = description
                    }
                )
            }
        }

        if (result.isEmpty()) {
            result.add(
                newEpisode("$pageUrl#season=1&episode=1") {
                    this.name = "Staffel 1 - Folge 1"
                    this.season = 1
                    this.episode = 1
                    this.posterUrl = poster
                    this.description = description
                }
            )
        }

        return result
    }

    private fun findSeasonNumber(element: Element, fallback: Int): Int {
        var current: Element? = element.parent()
        while (current != null) {
            val header = current.select("h2, h3, .season-title, .title").text()
            val match = Regex("""(\d+)\s*сезон""", RegexOption.IGNORE_CASE).find(header)
            if (match != null) return match.groupValues[1].toIntOrNull() ?: fallback
            current = current.parent()
        }
        return 1
    }

    private fun extractPoster(document: Document): String? {
        val ogImage = document.select("meta[property=og:image]").attr("content").trim()
        if (ogImage.isNotEmpty() && !ogImage.contains("placeholder", true)) {
            return fixUrlNull(ogImage)
        }
        val container = document.select(".poster, .short-img, .full-img, .movie-poster").firstOrNull()
        if (container != null) {
            val img = extractImageUrl(container)
            if (img != null) return img
        }
        return extractImageUrl(document.body())
    }

    private fun extractImageUrl(element: Element): String? {
        val img = element.select("img").firstOrNull() ?: return null
        val candidates = listOf(
            img.attr("data-src"),
            img.attr("data-original"),
            img.attr("data-lazy-src"),
            img.attr("data-srcset"),
            img.attr("srcset"),
            img.attr("src")
        )
        for (raw in candidates) {
            val cleaned = raw.substringBefore(" ").trim()
            if (cleaned.isNotEmpty() &&
                !cleaned.startsWith("data:") &&
                !cleaned.contains("placeholder", true) &&
                !cleaned.contains("lazy", true) &&
                !cleaned.endsWith(".gif", true)
            ) {
                return fixUrlNull(cleaned)
            }
        }
        val style = element.attr("style")
        val bgMatch = Regex("""url\(['"]?(https?://[^'")]+)['"]?\)""").find(style)
        return bgMatch?.groupValues?.getOrNull(1)?.let { fixUrlNull(it) }
    }

    private fun isAllowedPlayerUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.isBlank()) return false
        if (lower.contains("youtube.com") || lower.contains("youtu.be") ||
            lower.contains("trailer") || lower.contains("трейлер") ||
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
            lower.endsWith(".png") || lower.endsWith(".webp") ||
            lower.endsWith(".css") || lower.endsWith(".js")
        ) return false
        return true
    }
}

package de.venice.kinogo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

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
            // Da die Seite die Episoden per JS lädt, erstellen wir eine einzelne "Episode" (die Seite selbst)
            val episodes = listOf(
                newEpisode(url) {
                    this.name = "Alle Folgen"
                    this.season = 1
                    this.episode = 1
                    this.posterUrl = poster
                }
            )
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.posterHeaders = headers + ("Referer" to "$mainUrl/")
                this.plot = description
                this.year = year
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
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
        val document = app.get(data, headers = headers).document

        // 1. Iframes durchsuchen
        document.select("iframe").forEach { iframe ->
            val src = iframe.attr("src").trim()
            if (src.isNotEmpty() && !src.contains("youtube") && !src.contains("trailer")) {
                loadExtractor(fixUrl(src), "$mainUrl/", subtitleCallback, callback)
                found = true
            }
        }

        // 2. Video-Tags durchsuchen
        document.select("video source, video").forEach { video ->
            val src = video.attr("src").trim().ifEmpty { video.attr("data-src").trim() }
            if (src.isNotEmpty() && (src.contains(".m3u8") || src.contains(".mp4"))) {
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = name,
                        url = fixUrl(src),
                        type = if (src.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "$mainUrl/"
                        this.headers = headers
                    }
                )
                found = true
            }
        }

        // 3. Regex für m3u8/mp4 in Skripten
        val html = document.html()
        Regex("""https?://[^"'\s<>]+\.(?:m3u8|mp4)[^"'\s<>]*""").findAll(html).forEach { match ->
            val videoUrl = match.value.replace("\\/", "/")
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
        }

        return found
    }

    private fun parseItems(document: Document): List<SearchResponse> {
        // Suche alle Links, die auf .html enden und ein Bild enthalten
        return document.select("a[href$='.html']").mapNotNull { link ->
            val url = fixUrlNull(link.attr("href")) ?: return@mapNotNull null
            // Nur Links, die ein Bild enthalten (Filmkacheln)
            val img = link.selectFirst("img") ?: return@mapNotNull null

            // Titel aus dem alt-Attribut des Bildes (z.B. "Постер Мстители: Доктор Дум (2026)")
            val rawTitle = img.attr("alt").trim().ifEmpty { link.text().trim() }
            val title = rawTitle.removePrefix("Постер ").trim()
            if (title.isBlank()) return@mapNotNull null

            // Poster-URL
            val poster = fixUrlNull(img.attr("src")) ?: return@mapNotNull null

            // Serienerkennung: Titel enthält "сезон"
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
}

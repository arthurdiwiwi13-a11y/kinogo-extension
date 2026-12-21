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
        val encoded = URLEncoder.encode(query, "UTF-8")
        val document = app.get("$mainUrl/index.php?do=search&subaction=search&story=$encoded", headers = headers).document
        return parseItems(document)
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url, headers = headers).document
        val title = document.selectFirst("h1")?.text()?.trim() ?: document.title().substringBefore(" - ").trim()
        val poster = extractPoster(document)
        val description = document.selectFirst("meta[name=description]")?.attr("content")?.trim() ?: ""
        val year = Regex("""\b(19|20)\d{2}\b""").find(title)?.value?.toIntOrNull()

        // Serienerkennung: URL enthält "/serial" ODER Titel enthält "сезон"
        val isSeries = url.contains("/serial", true) || title.contains("сезон", true)

        return if (isSeries) {
            val episodes = extractEpisodes(document, url)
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
            if (src.isNotEmpty()) {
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
        return document.select("div.short-story, article.short-story, div.movie-item").mapNotNull { element ->
            val linkEl = element.selectFirst("a[href]") ?: return@mapNotNull null
            val url = fixUrlNull(linkEl.attr("href")) ?: return@mapNotNull null
            val title = element.selectFirst(".short-title, h2, h3")?.text()?.trim() ?: linkEl.text().trim()
            if (title.isBlank()) return@mapNotNull null
            val poster = extractImageUrl(element)
            val isSeries = url.contains("/serial", true) || title.contains("сезон", true)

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

    private fun extractEpisodes(document: Document, pageUrl: String): List<Episode> {
        val episodes = mutableListOf<Episode>()

        // 1. Falls eine Episodenliste im HTML vorhanden ist (z. B. "Расписание сериала")
        val episodeElements = document.select("div.serial-schedule a, div.episodes a, a[href*='episode']")
        episodeElements.forEachIndexed { index, a ->
            val epUrl = fixUrl(a.attr("href"))
            val epNum = index + 1
            episodes.add(
                newEpisode(epUrl) {
                    this.name = "Folge $epNum"
                    this.episode = epNum
                    this.season = 1
                    this.posterUrl = extractPoster(document)
                }
            )
        }

        // 2. Falls keine Episoden gefunden wurden, aber es eine Serie ist: Dummy-Episode mit der Seiten-URL
        if (episodes.isEmpty()) {
            episodes.add(
                newEpisode(pageUrl) {
                    this.name = "Staffel 1 - Folge 1"
                    this.season = 1
                    this.episode = 1
                    this.posterUrl = extractPoster(document)
                }
            )
        }

        return episodes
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

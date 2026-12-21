package de.venice.kinogo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class KinogoProvider : MainAPI() {
    override var mainUrl = "https://kinogo.gs"
    override var name = "Kinogo"
    override var lang = "ru"

    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.Cartoon
    )

    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private fun headers(ref: String? = null): Map<String, String> {
        val m = mutableMapOf(
            "User-Agent" to ua,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "ru-RU,ru;q=0.9,en;q=0.8"
        )
        if (!ref.isNullOrBlank()) m["Referer"] = ref
        return m
    }

    override val mainPage = listOf(
        MainPageData("Новинки", "$mainUrl/novinki/"),
        MainPageData("Фильмы", "$mainUrl/filmy/"),
        MainPageData("Сериалы", "$mainUrl/serialy/"),
        MainPageData("Мультфильмы", "$mainUrl/multfilmy/"),
        MainPageData("Аниме", "$mainUrl/anime/"),
        MainPageData("HD 1080", "$mainUrl/hd/")
    )

    // ---------- Karten parsen ----------

    private val postRegex = Regex("""^https?://[^/]+/(\d+)-[^/]+\.html$""")

    private fun parseCard(anchor: Element): SearchResponse? {
        val href = anchor.attr("href").substringBefore("#").trim()
        if (href.isBlank()) return null
        val url = fixUrlNull(href) ?: return null
        if (!postRegex.matches(url)) return null

        val container = anchor.closest(
            ".shortstory, .movie-item, .th-item, article, .short, .shortstory-item"
        ) ?: anchor.parent() ?: return null

        val title = container.selectFirst("h2 a, .th-title, .short-title, a[title]")
            ?.text()?.trim()
            ?.ifBlank { anchor.attr("title").trim() }
            ?.ifBlank { anchor.selectFirst("img")?.attr("alt")?.trim().orEmpty() }
            ?.ifBlank { null }
            ?: return null

        val poster = container.selectFirst("img")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        }?.let { fixUrlNull(it) }

        val isSeries = url.contains("serial") || container.selectFirst(".th-series, .series")
            ?.text()?.contains("ери") == true ||
            container.text().contains("сериал", true)

        return if (isSeries) {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) { this.posterUrl = poster }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) { this.posterUrl = poster }
        }
    }

    private fun parseCards(document: Document): List<SearchResponse> =
        document.select("a[href]")
            .mapNotNull { parseCard(it) }
            .distinctBy { it.url }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else "${request.data}page/$page/"
        val doc = try {
            app.get(url, headers = headers()).document
        } catch (_: Exception) {
            return newHomePageResponse(request.name, emptyList())
        }
        val cards = parseCards(doc)
        return newHomePageResponse(request.name, cards, cards.isNotEmpty())
    }

    // ---------- Suche ----------

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val attempts = listOf(
            app.get("$mainUrl/index.php?do=search&subaction=search&story=$encoded",
                headers = headers()),
            app.post("$mainUrl/index.php?do=search",
                data = mapOf("do" to "search", "subaction" to "search", "story" to query),
                headers = headers())
        )
        for (resp in attempts) {
            try {
                val cards = parseCards(resp.document)
                if (cards.isNotEmpty()) return cards
            } catch (_: Exception) {
            }
        }
        return emptyList()
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    // ---------- Details ----------

    private fun episodeLinks(document: Document, baseUrl: String): List<String> {
        val direct = document.select("#series a[href], .series-block a[href], #episodes a[href]")
            .mapNotNull { fixUrlNull(it.attr("href").substringBefore("#")) }
            .filter { postRegex.matches(it) }
            .distinct()
        if (direct.isNotEmpty()) return direct

        val id = Regex("""/(\d+)-""").find(baseUrl)?.groupValues?.get(1) ?: return emptyList()
        val count = document.select("#series option, .series-block option").size
        if (count <= 1) return emptyList()
        return (1..count).map { "$baseUrl?series=$it" }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = try {
            app.get(url, headers = headers()).document
        } catch (_: Exception) {
            return null
        }

        val title = doc.selectFirst("h1, h1[itemprop=name], meta[property=og:title]")
            ?.let { if (it.tagName() == "meta") it.attr("content") else it.text() }
            ?.substringBefore(" (")
            ?.trim()
            ?: return null

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.let { fixUrlNull(it) }
            ?: doc.selectFirst(".poster img, .pimg img")?.let {
                fixUrlNull(it.attr("data-src").ifBlank { it.attr("src") })
            }

        val description = doc.selectFirst("div[itemprop=description], .full-text, #desc")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")?.trim()

        val year = Regex("""(\d{4})""")
            .find(doc.selectFirst("[href*=year], .year, [itemprop=dateCreated]")?.text().orEmpty())
            ?.groupValues?.get(1)?.toIntOrNull()

        val tags = doc.select("a[href*=tag], .genre a").map { it.text().trim() }
            .filter { it.isNotBlank() }

        val episodes = episodeLinks(doc, url)

        return if (episodes.size > 1) {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.plot = description
                this.year = year
                this.tags = tags
                this.episodes = episodes.mapIndexed { i, link ->
                    newEpisode(link) {
                        this.name = "Folge ${i + 1}"
                        this.episode = i + 1
                        this.posterUrl = poster
                    }
                }
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = description
                this.year = year
                this.tags = tags
            }
        }
    }

    // ---------- Links ----------

    private fun collectSources(document: Document, base: String, out: MutableList<Pair<String, String?>>) {
        document.select("iframe[src], iframe[data-src], embed[src]").forEach { el ->
            val src = el.attr("src").ifBlank { el.attr("data-src") }.trim()
            if (src.startsWith("http") || src.startsWith("//")) {
                val clean = if (src.startsWith("//")) "https:$src" else src
                out.add(clean to el.attr("data-quality").ifBlank { el.attr("title") })
            }
        }
        document.select("[data-src*=/embed/], [data-iframe]").forEach { el ->
            val src = el.attr("data-iframe").ifBlank { el.attr("data-src") }.trim()
            if (src.startsWith("http")) out.add(src to el.attr("data-quality"))
        }
        val html = document.html()
        Regex("""https?://[^"'\s<>]+\.mp4[^"'\s<>]*""").findAll(html).forEach {
            out.add(it.value.replace("\\/", "/") to null)
        }
        Regex("""file\s*:\s*["']([^"']+\.mp4[^"']*)["']""").findAll(html).forEach {
            out.add(it.groupValues[1].replace("\\/", "/") to null)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val found = mutableListOf<Pair<String, String?>>()
        val seen = mutableSetOf<String>()

        suspend fun probe(pageUrl: String, depth: Int) {
            if (depth > 2 || !seen.add(pageUrl)) return
            val doc = try {
                app.get(pageUrl, headers = headers(data)).document
            } catch (_: Exception) {
                return
            }
            val local = mutableListOf<Pair<String, String?>>()
            collectSources(doc, pageUrl, local)
            for ((src, quality) in local) {
                if (src.contains("kinogo")) {
                    probe(src, depth + 1)
                } else {
                    found.add(src to quality)
                }
            }
        }

        probe(data, 0)

        var any = false
        for ((src, quality) in found.distinctBy { it.first }) {
            if (src.contains(".mp4")) {
                callback(
                    newExtractorLink("Kinogo", "Kinogo", src, ExtractorLinkType.VIDEO) {
                        this.referer = data
                        this.quality = getQualityFromName(quality.orEmpty())
                    }
                )
                any = true
            } else {
                try {
                    if (loadExtractor(src, data, subtitleCallback, callback)) any = true
                } catch (_: Exception) {
                }
            }
        }
        return any
    }
}

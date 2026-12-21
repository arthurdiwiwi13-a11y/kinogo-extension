class KinogoPlugin : MainAPI() {
    override var mainUrl = "https://kinogo.gs"
    override var name = "Kinogo"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    // 1. Suche: Film oder Serie erkennen
    override suspend fun search(query: String): List<SearchResponse>? {
        // ... Hier deine Logik zum Scrapen der Suchergebnisse ...
        return document.select("div.short-story").mapNotNull { element ->
            val title = element.select("div.short-title").text()
            val url = fixUrlNull(element.select("a").attr("href")) ?: return@mapNotNull null
            val poster = fixUrlNull(element.select("img").attr("src"))

            // Entscheide anhand der URL, ob es ein Film oder eine Serie ist
            val isSeries = url.contains("/series/") || url.contains("/serial/")
            
            if (isSeries) {
                // WICHTIG: TvSeriesSearchResponse für Serien!
                newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                    this.posterUrl = poster
                    // Poster-Headers hier setzen, falls nötig
                    this.posterHeaders = mapOf("Referer" to mainUrl)
                }
            } else {
                newMovieSearchResponse(title, url, TvType.Movie) {
                    this.posterUrl = poster
                    this.posterHeaders = mapOf("Referer" to mainUrl)
                }
            }
        }
    }

    // 2. Load: Serien mit Staffeln/Folgen füllen
    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url).document
        val title = document.select("h1").text()
        val poster = fixUrlNull(document.select("div.poster img").attr("src"))

        // Prüfen, ob es eine Serie ist (z.B. anhand der URL oder des Seiteninhalts)
        val isSeries = url.contains("/series/") || url.contains("/serial/") || document.select("div.season").isNotEmpty()

        return if (isSeries) {
            // Episoden aus der Seite extrahieren
            val episodes = document.select("div.season").flatMap { seasonElement ->
                val seasonNumber = seasonElement.select("h2").text().filter { it.isDigit() }.toIntOrNull() ?: 1
                seasonElement.select("div.episode").mapIndexed { index, epElement ->
                    val epNumber = index + 1
                    val epUrl = fixUrlNull(epElement.select("a").attr("href")) ?: return@mapIndexed null
                    newEpisode(epUrl) {
                        this.name = "Staffel $seasonNumber, Folge $epNumber"
                        this.season = seasonNumber
                        this.episode = epNumber
                    }
                }.filterNotNull()
            }

            // WICHTIG: TvSeriesLoadResponse mit Episodenliste!
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.posterHeaders = mapOf("Referer" to mainUrl)
            }
        } else {
            // Film-LoadResponse
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.posterHeaders = mapOf("Referer" to mainUrl)
            }
        }
    }

    // 3. LoadLinks: Stream-URL finden
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data).document
        // Finde den iframe oder den Player-Link
        val iframeUrl = fixUrlNull(document.select("iframe").attr("src")) ?: return false
        
        // Extrahiere die eigentliche Video-URL (z.B. .m3u8 oder .mp4)
        // Dies ist ein Beispiel: Oft ist die URL in einem JavaScript versteckt.
        // Hier musst du die genaue Logik für kinogo.gs implementieren.
        val videoUrl = ... // z.B. durch Regex aus dem iframe-Inhalt extrahieren

        if (videoUrl != null) {
            callback(
                newExtractorLink(
                    source = name,
                    name = name,
                    url = videoUrl,
                    type = ExtractorLinkType.M3U8 // oder VIDEO
                ) {
                    this.referer = mainUrl
                    this.headers = mapOf("Referer" to mainUrl, "User-Agent" to "Mozilla/5.0...")
                }
            )
            return true
        }
        return false
    }
}

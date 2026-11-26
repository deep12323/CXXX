package com.xxxclub

import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class XXXClubProvider(private val pluginContext: Context? = null) : MainAPI() {

    companion object {
        private const val PREFS_NAME = "XXXClubPrefs"
        private const val KEY_DOMAIN = "active_domain"
        const val DEFAULT_DOMAIN = "https://xxxclub.to"
        val OFFICIAL_DOMAINS = listOf(
            "https://xxxclub.to",
            "https://xxxclub.cc",
            "https://xxxclub.me"
        )
        private const val FALLBACK_POSTER = "https://imgxclub.com/p/logo.png"
        private const val HONEYPOT_TOKEN = "839183183190101"

        private val QUALITY_REGEX = Regex(
            """\b(2160p|4k|1440p|1080p|720p|480p|360p)\b""",
            RegexOption.IGNORE_CASE
        )
        private val YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2})\b""")
        private val HASH_FROM_DOWNLOAD_REGEX = Regex("""/torrents/download/([0-9a-fA-F]{40}|[A-Za-z2-7]{32})""")

        fun getSavedDomain(context: Context?): String {
            val saved = context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.getString(KEY_DOMAIN, DEFAULT_DOMAIN)
                ?.trim()
                ?.removeSuffix("/")
            return if (!saved.isNullOrBlank() && saved.startsWith("http")) saved else DEFAULT_DOMAIN
        }

        fun saveDomain(context: Context?, domain: String) {
            val clean = domain.trim().removeSuffix("/")
            context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                ?.edit()
                ?.putString(KEY_DOMAIN, clean)
                ?.apply()
        }
    }

    override var mainUrl = getSavedDomain(pluginContext)
    override var name = "XXXClub"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.NSFW, TvType.Torrent)
    override var lang = "en"

    private val nextPageCache = ConcurrentHashMap<String, String>()

    private val requestHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    override val mainPage = mainPageOf(
        "/torrents/browse/all/" to "Latest Torrents",
        "/torrents/topten/" to "Top 10 Trending",
        "/torrents/top100/" to "Top 100 Torrents",
        "/torrents/catalog/" to "Movies Catalog",
        "/torrents/browse/4/" to "2160p / 4K UHD",
        "/torrents/browse/2/" to "1080p FullHD",
        "/torrents/browse/1/" to "720p HD",
        "/torrents/browse/0/" to "480p SD",
        "/torrents/browse/3/" to "Movies / DVD / WEB",
        "/torrents/browse/6/" to "VR / Virtual Reality",
        "/torrents/browse/7/" to "Pack / MegaPack",
        "/torrents/top100/4/" to "Top 100 • 4K UHD",
        "/torrents/top100/2/" to "Top 100 • 1080p",
        "/torrents/top100/3/" to "Top 100 • Movies",
        "/torrents/top100/6/" to "Top 100 • VR",
        "/torrents/top100/7/" to "Top 100 • MegaPack"
    )

    private fun cleanText(raw: String): String {
        return raw.replace("\u00A0", " ")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
    }

    private fun upgradePosterUrl(rawUrl: String?): String {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isBlank()) return FALLBACK_POSTER
        val resolved = resolveUrl(trimmed)
        return resolved.replace("imgxclub.com/ps/", "imgxclub.com/p/")
    }

    private fun resolveUrl(href: String, baseOverride: String = mainUrl): String {
        val base = baseOverride.removeSuffix("/")
        val trimmed = href.trim()
        return when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("/") -> "$base$trimmed"
            else -> "$base/$trimmed"
        }
    }

    private fun rewriteToActiveHost(url: String): String {
        val base = mainUrl.removeSuffix("/")
        val path = url.replaceFirst(Regex("""^https?://[^/]+"""), "")
        return if (path.startsWith("/")) "$base$path" else "$base/$path"
    }

    private fun isHoneypotLink(el: Element): Boolean {
        val style = el.attr("style").lowercase()
        val href = el.attr("href")
        return el.hasClass("page-link") ||
            style.contains("-9999") ||
            href.contains(HONEYPOT_TOKEN)
    }

    private fun detectQualityInt(text: String): Int {
        val m = QUALITY_REGEX.find(text)?.groupValues?.get(1)?.lowercase() ?: return Qualities.Unknown.value
        return when (m) {
            "2160p", "4k" -> Qualities.P2160.value
            "1440p" -> Qualities.P1440.value
            "1080p" -> Qualities.P1080.value
            "720p" -> Qualities.P720.value
            "480p" -> Qualities.P480.value
            "360p" -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }

    private suspend fun fetchWithFallback(pathOrUrl: String): Pair<String, Document>? {
        val candidates = if (pathOrUrl.startsWith("http://") || pathOrUrl.startsWith("https://")) {
            val active = rewriteToActiveHost(pathOrUrl)
            val path = pathOrUrl.replaceFirst(Regex("""^https?://[^/]+"""), "")
            (listOf(active) + OFFICIAL_DOMAINS.map { "$it$path" }).distinct()
        } else {
            val normalizedPath = if (pathOrUrl.startsWith("/")) pathOrUrl else "/$pathOrUrl"
            (listOf(mainUrl.removeSuffix("/")) + OFFICIAL_DOMAINS).distinct().map { "$it$normalizedPath" }
        }

        for (candidateUrl in candidates) {
            try {
                val resp = app.get(candidateUrl, headers = requestHeaders, timeout = 15L)
                if (resp.isSuccessful && resp.text.contains("XXXClub", ignoreCase = true)) {
                    return candidateUrl to Jsoup.parse(resp.text, candidateUrl)
                }
            } catch (_: Throwable) {
                // Try next mirror
            }
        }
        return null
    }

    private fun parseBrowseTableItems(doc: Document): List<SearchResponse> {
        val items = mutableListOf<SearchResponse>()
        val rows = doc.select("div.browsetableinside ul li, div.divtableinside ul li")
        for (li in rows) {
            val detailsAnchor = li.select("a[href*='/torrents/details/']")
                .firstOrNull { !isHoneypotLink(it) } ?: continue
            val href = detailsAnchor.attr("href").trim()
            val title = cleanText(detailsAnchor.text())
            if (href.isBlank() || title.isBlank()) continue

            val fullUrl = resolveUrl(href)
            val imgSrc = li.selectFirst("img.floaterimg")?.attr("src")
            val poster = upgradePosterUrl(imgSrc)

            items.add(
                newMovieSearchResponse(title, fullUrl, TvType.NSFW) {
                    this.posterUrl = poster
                    this.quality = getQualityFromString(title)
                }
            )
        }
        return items
    }

    private fun parseTop10Items(doc: Document): List<SearchResponse> {
        val items = mutableListOf<SearchResponse>()
        for (card in doc.select("div.top-10-flex a.file-card")) {
            val href = card.attr("href").trim()
            val title = cleanText(card.selectFirst("h4.title")?.text().orEmpty())
            if (href.isBlank() || title.isBlank()) continue

            val poster = upgradePosterUrl(card.selectFirst("img.poster")?.attr("src"))
            items.add(
                newMovieSearchResponse(title, resolveUrl(href), TvType.NSFW) {
                    this.posterUrl = poster
                    this.quality = getQualityFromString(title)
                }
            )
        }
        return items
    }

    private fun parseCatalogItems(doc: Document): List<SearchResponse> {
        val items = mutableListOf<SearchResponse>()
        for (anchor in doc.select("div.cataloginside span a[href*='/torrents/details/']")) {
            if (isHoneypotLink(anchor)) continue
            val href = anchor.attr("href").trim()
            val title = cleanText(anchor.text())
            if (href.isBlank() || title.isBlank()) continue

            val poster = upgradePosterUrl(anchor.selectFirst("img.catalogimg")?.attr("src"))
            items.add(
                newMovieSearchResponse(title, resolveUrl(href), TvType.NSFW) {
                    this.posterUrl = poster
                    this.quality = getQualityFromString(title)
                }
            )
        }
        return items
    }

    private fun extractNextPageUrl(doc: Document): String? {
        val anchors = doc.select("div.browsepagination a")
        val realNext = anchors.firstOrNull { a ->
            !isHoneypotLink(a) &&
                a.text().trim().equals("Next Page", ignoreCase = true) &&
                a.attr("href").isNotBlank()
        } ?: return null
        return resolveUrl(realNext.attr("href").trim())
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val path = request.data.trim()
        val cacheKey = "main:$path"

        val targetPathOrUrl = if (page <= 1) {
            path
        } else {
            nextPageCache["$cacheKey:$page"] ?: return newHomePageResponse(
                list = HomePageList(request.name, emptyList(), isHorizontalImages = false),
                hasNext = false
            )
        }

        val (_, doc) = fetchWithFallback(targetPathOrUrl) ?: return null

        val items = when {
            path.contains("/topten") -> parseTop10Items(doc)
            path.contains("/catalog") -> parseCatalogItems(doc)
            else -> parseBrowseTableItems(doc)
        }

        val nextUrl = extractNextPageUrl(doc)
        if (nextUrl != null) {
            nextPageCache["$cacheKey:${page + 1}"] = nextUrl
        }

        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = items,
                isHorizontalImages = false
            ),
            hasNext = nextUrl != null
        )
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val trimmed = query.trim()
        // xxxclub.to requires at least one word > 2 characters
        val hasValidWord = trimmed.split(Regex("""\s+""")).any { it.length >= 3 }
        if (!hasValidWord) return newSearchResponseList(emptyList(), false)

        val cacheKey = "search:${trimmed.lowercase()}"
        val targetPathOrUrl = if (page <= 1) {
            val encoded = URLEncoder.encode(trimmed, "UTF-8").replace("+", "%20")
            "/torrents/search/all/$encoded"
        } else {
            nextPageCache["$cacheKey:$page"] ?: return newSearchResponseList(emptyList(), false)
        }

        val (_, doc) = fetchWithFallback(targetPathOrUrl)
            ?: return newSearchResponseList(emptyList(), false)

        val items = parseBrowseTableItems(doc)
        val nextUrl = extractNextPageUrl(doc)
        if (nextUrl != null) {
            nextPageCache["$cacheKey:${page + 1}"] = nextUrl
        }

        return newSearchResponseList(items, nextUrl != null)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        return search(query, 1)?.items
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    private data class HtmlTorrentFile(val fileName: String, val sizeLabel: String)

    /**
     * Wraps torrent payload in a JSON string starting with `{"` so CloudStream's
     * MainAPI.fixUrl() does not prepend `mainUrl/` onto `magnet:?` URIs.
     */
    private fun encodePayload(
        magnetUrl: String,
        fileId: Int? = null,
        fileName: String? = null,
        quality: Int? = null
    ): String {
        return org.json.JSONObject().apply {
            put("magnet", magnetUrl)
            if (fileId != null) put("fileId", fileId)
            if (!fileName.isNullOrBlank()) put("fileName", fileName)
            if (quality != null) put("quality", quality)
        }.toString()
    }

    override suspend fun load(url: String): LoadResponse? {
        val (resolvedUrl, doc) = fetchWithFallback(url) ?: return null
        val detailsDiv = doc.selectFirst("div.detailsdiv") ?: return null

        val title = cleanText(detailsDiv.selectFirst("h1")?.text().orEmpty()).ifBlank { "XXXClub" }
        val poster = upgradePosterUrl(detailsDiv.selectFirst("img.detailsposter")?.attr("src"))

        var category: String? = null
        var fileSizeLabel: String? = null
        var addedDate: String? = null
        var seeders: String? = null
        var leechers: String? = null
        var uploader: String? = null
        var downloads: String? = null

        for (li in detailsDiv.select("div.detailsdescr ul li")) {
            if (li.hasClass("downloadboxlist")) continue
            val spans = li.select("> span")
            if (spans.size < 3) continue
            val label = cleanText(spans[0].text()).lowercase()
            val valueSpan = spans[2]
            val value = cleanText(valueSpan.text())
            when {
                label.contains("category") -> if (value.isNotBlank()) category = value
                label == "size" -> if (value.isNotBlank()) fileSizeLabel = value
                label.contains("added") -> if (value.isNotBlank()) addedDate = value
                label.contains("peers") -> {
                    seeders = valueSpan.selectFirst("font.see")?.text()?.trim()
                    leechers = valueSpan.selectFirst("font.lee")?.text()?.trim()
                }
                label.contains("uploader") -> if (value.isNotBlank()) uploader = value
                label.contains("downloads") -> if (value.isNotBlank()) downloads = value
            }
        }

        val year = addedDate?.let { YEAR_REGEX.find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?: YEAR_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull()

        // Extract Magnet link or synthesize from .torrent hash
        var magnetUrl = detailsDiv.selectFirst("a.mg-link[href^='magnet:'], a[href^='magnet:']")
            ?.attr("href")
            ?.trim()
            .orEmpty()

        if (magnetUrl.isBlank()) {
            val dlHref = detailsDiv.selectFirst("a[href*='/torrents/download/']")?.attr("href").orEmpty()
            val hash = HASH_FROM_DOWNLOAD_REGEX.find(dlHref)?.groupValues?.get(1)
            if (!hash.isNullOrBlank()) {
                magnetUrl = TorrentStreamHelper.buildMagnet(hash, title)
            }
        } else {
            magnetUrl = TorrentStreamHelper.enrichMagnetTrackers(magnetUrl, title)
        }

        // Parse HTML file list (.filestable)
        val htmlFiles = mutableListOf<HtmlTorrentFile>()
        val fileRows = detailsDiv.select("div.filestable ul li")
        for (idx in 1 until fileRows.size) {
            val spans = fileRows[idx].select("> span")
            if (spans.size < 2) continue
            val fname = cleanText(spans[0].text())
            val fsize = cleanText(spans[1].text())
            if (fname.isBlank() || fname.contains(".pad", ignoreCase = true)) continue
            val ext = fname.substringAfterLast('.', "").lowercase()
            if (ext in TorrentStreamHelper.VIDEO_EXTENSIONS) {
                htmlFiles.add(HtmlTorrentFile(fname, fsize))
            }
        }

        // Parse Cast & Synopsis from .description
        val descEl = detailsDiv.selectFirst("div.description")
        val actors = mutableListOf<ActorData>()
        var synopsisText: String? = null

        if (descEl != null) {
            val descHtml = descEl.html()
            val plainText = Jsoup.parse(
                descHtml.replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
            ).text()

            val lines = plainText.lines().map { cleanText(it) }
            var mode = ""
            val castBuf = mutableListOf<String>()
            val synopsisBuf = mutableListOf<String>()

            for (line in lines) {
                if (line.isBlank()) continue
                when {
                    line.startsWith("Cast", ignoreCase = true) && line.contains(":") -> {
                        mode = "cast"
                        val inline = line.substringAfter(":").trim()
                        if (inline.isNotBlank()) castBuf.add(inline)
                    }
                    line.startsWith("Synopsis", ignoreCase = true) && line.contains(":") -> {
                        mode = "synopsis"
                        val inline = line.substringAfter(":").trim()
                        if (inline.isNotBlank()) synopsisBuf.add(inline)
                    }
                    mode == "cast" -> castBuf.add(line)
                    mode == "synopsis" -> synopsisBuf.add(line)
                    else -> synopsisBuf.add(line)
                }
            }

            for (castLine in castBuf) {
                for (actorName in castLine.split(",")) {
                    val trimmedActor = cleanText(actorName)
                    if (trimmedActor.length in 2..60) {
                        actors.add(ActorData(Actor(trimmedActor, null)))
                    }
                }
            }

            if (synopsisBuf.isNotEmpty()) {
                synopsisText = synopsisBuf.joinToString("\n\n")
            }
        }

        val summaryParts = mutableListOf<String>()
        if (fileSizeLabel != null) summaryParts.add("Size: $fileSizeLabel")
        if (seeders != null || leechers != null) {
            summaryParts.add("Peers: ${seeders ?: "0"}S / ${leechers ?: "0"}L")
        }
        if (category != null) summaryParts.add("Category: $category")
        if (uploader != null) summaryParts.add("Uploader: $uploader")
        if (downloads != null) summaryParts.add("Downloads: $downloads")
        if (addedDate != null) summaryParts.add("Added: $addedDate")

        val plotBuilder = StringBuilder()
        if (summaryParts.isNotEmpty()) plotBuilder.append(summaryParts.joinToString(" • "))
        if (!synopsisText.isNullOrBlank()) {
            if (plotBuilder.isNotEmpty()) plotBuilder.append("\n\n")
            plotBuilder.append(synopsisText)
        }
        val plotText = plotBuilder.toString().ifBlank { null }

        val tags = mutableListOf<String>()
        if (category != null) tags.add(category)
        if (fileSizeLabel != null) tags.add(fileSizeLabel)
        QUALITY_REGEX.find(title)?.groupValues?.get(1)?.let { tags.add(it.uppercase()) }
        if (seeders != null) tags.add("Seeds: $seeders")

        val qualityTag = detectQualityInt(title)

        // Resolve via TorrServer when available to expose split scenes/packs as Episodes
        if (magnetUrl.isNotBlank()) {
            val session = TorrentStreamHelper.resolveTorrServerSession(
                context = pluginContext,
                magnetUrl = magnetUrl,
                title = title,
                maxWaitSeconds = 5
            )

            if (session != null && session.files.size > 1) {
                val episodes = session.files.mapIndexed { idx, file ->
                    val sizeStr = TorrentStreamHelper.formatFileSize(file.length)
                    val epLabel = TorrentStreamHelper.cleanVideoDisplayName(file.path)
                    newEpisode(encodePayload(magnetUrl, fileId = file.id, quality = qualityTag)) {
                        this.name = if (sizeStr.isNotBlank()) "$epLabel [$sizeStr]" else epLabel
                        this.episode = idx + 1
                    }
                }
                return newTvSeriesLoadResponse(title, resolvedUrl, TvType.NSFW, episodes) {
                    this.posterUrl = poster
                    this.year = year
                    this.plot = plotText
                    this.tags = tags.distinct()
                    this.actors = actors
                }
            }

            if (session != null && session.files.size == 1) {
                val singleFile = session.files.first()
                return newMovieLoadResponse(
                    title,
                    resolvedUrl,
                    TvType.NSFW,
                    encodePayload(magnetUrl, fileId = singleFile.id, quality = qualityTag)
                ) {
                    this.posterUrl = poster
                    this.year = year
                    this.plot = plotText
                    this.tags = tags.distinct()
                    this.actors = actors
                }
            }

            // Fallback to HTML .filestable when TorrServer isn't running or timed out during load()
            val sortedHtmlFiles = htmlFiles.sortedWith { a, b ->
                TorrentStreamHelper.naturalOrderComparator.compare(a.fileName, b.fileName)
            }
            if (sortedHtmlFiles.size > 1) {
                val episodes = sortedHtmlFiles.mapIndexed { idx, hf ->
                    val epLabel = TorrentStreamHelper.cleanVideoDisplayName(hf.fileName)
                    newEpisode(encodePayload(magnetUrl, fileName = hf.fileName, quality = qualityTag)) {
                        this.name = if (hf.sizeLabel.isNotBlank()) "$epLabel [${hf.sizeLabel}]" else epLabel
                        this.episode = idx + 1
                    }
                }
                return newTvSeriesLoadResponse(title, resolvedUrl, TvType.NSFW, episodes) {
                    this.posterUrl = poster
                    this.year = year
                    this.plot = plotText
                    this.tags = tags.distinct()
                    this.actors = actors
                }
            }
        }

        val fallbackData = if (magnetUrl.isNotBlank()) encodePayload(magnetUrl, quality = qualityTag) else ""
        return newMovieLoadResponse(title, resolvedUrl, TvType.NSFW, fallbackData) {
            this.posterUrl = poster
            this.year = year
            this.plot = plotText
            this.tags = tags.distinct()
            this.actors = actors
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (data.isBlank()) return false

        var rawMagnet = ""
        var targetFileId: Int? = null
        var targetFileName: String? = null
        var fallbackQuality = Qualities.Unknown.value

        val trimmedData = data.trim()
        if (trimmedData.startsWith("{")) {
            val json = runCatching { org.json.JSONObject(trimmedData) }.getOrNull()
            if (json != null) {
                rawMagnet = json.optString("magnet", "")
                if (json.has("fileId")) targetFileId = json.optInt("fileId")
                targetFileName = json.optString("fileName").takeIf { it.isNotBlank() }
                if (json.has("quality")) fallbackQuality = json.optInt("quality", Qualities.Unknown.value)
            }
        } else {
            rawMagnet = trimmedData
                .substringBefore("#fileId=")
                .substringBefore("#fileName=")
                .substringBefore("#quality=")

            if (trimmedData.contains("#fileId=")) {
                targetFileId = trimmedData.substringAfter("#fileId=").substringBefore("#").toIntOrNull()
            }
            if (trimmedData.contains("#fileName=")) {
                targetFileName = TorrentStreamHelper.decodeParam(
                    trimmedData.substringAfter("#fileName=").substringBefore("#")
                )
            }
            if (trimmedData.contains("#quality=")) {
                fallbackQuality = trimmedData.substringAfter("#quality=").toIntOrNull() ?: Qualities.Unknown.value
            }
        }

        val cleanMagnet = TorrentStreamHelper.enrichMagnetTrackers(rawMagnet)
        if (!cleanMagnet.startsWith("magnet:", ignoreCase = true)) return false

        val resolved = TorrentStreamHelper.resolveWithDiagnostics(
            context = pluginContext,
            magnetUrl = cleanMagnet,
            title = "XXXClub",
            maxWaitSeconds = 35
        )
        val session = resolved.session

        var resolvedFileId: Int? = targetFileId
        val matchedFiles = if (session != null && session.files.isNotEmpty()) {
            when {
                targetFileId != null -> session.files.filter { it.id == targetFileId }.ifEmpty { session.files }
                targetFileName != null -> {
                    val baseTarget = targetFileName.substringAfterLast('/')
                    val baseNoExt = baseTarget.substringBeforeLast('.')
                    session.files.filter {
                        it.fileName.equals(baseTarget, ignoreCase = true) ||
                            it.path.equals(targetFileName, ignoreCase = true) ||
                            it.path.endsWith("/$targetFileName", ignoreCase = true) ||
                            (baseNoExt.isNotBlank() && it.fileName.contains(baseNoExt, ignoreCase = true))
                    }.ifEmpty { session.files }
                }
                else -> session.files
            }
        } else {
            emptyList()
        }

        if (resolvedFileId == null && matchedFiles.isNotEmpty() && (targetFileName != null || matchedFiles.size == 1)) {
            resolvedFileId = matchedFiles.firstOrNull()?.id
        }

        if (session == null) {
            val err = resolved.error
            if (err != null && err.contains("HTTP", ignoreCase = true)) {
                throw ErrorLoadingException(err)
            }
        }

        val magnetWithIndex = if (resolvedFileId != null) "$cleanMagnet&index=$resolvedFileId" else cleanMagnet
        val magnetLabel = if (matchedFiles.size == 1) {
            val f = matchedFiles.first()
            val sizeStr = TorrentStreamHelper.formatFileSize(f.length)
            val label = TorrentStreamHelper.cleanVideoDisplayName(f.path)
            if (sizeStr.isNotBlank()) "Magnet • $label [$sizeStr]" else "Magnet • $label"
        } else {
            "Magnet (BitTorrent)"
        }

        callback(
            newExtractorLink(
                source = this.name,
                name = magnetLabel,
                url = magnetWithIndex,
                type = ExtractorLinkType.MAGNET
            ) {
                this.referer = ""
                this.quality = fallbackQuality
            }
        )

        if (session != null && matchedFiles.isNotEmpty()) {
            for (file in matchedFiles) {
                val streamUrl = TorrentStreamHelper.buildStreamUrl(
                    serverUrl = session.serverUrl,
                    fileName = file.fileName,
                    hash = session.hash,
                    fileId = file.id
                )
                val sizeStr = TorrentStreamHelper.formatFileSize(file.length)
                val label = TorrentStreamHelper.cleanVideoDisplayName(file.path)
                val displayName = if (sizeStr.isNotBlank()) "TorrServer • $label [$sizeStr]" else "TorrServer • $label"
                val fileQuality = detectQualityInt(file.path).takeIf { it != Qualities.Unknown.value }
                    ?: fallbackQuality

                callback(
                    newExtractorLink(
                        source = this.name,
                        name = displayName,
                        url = streamUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = ""
                        this.quality = fileQuality
                    }
                )
            }
        }

        return true
    }
}

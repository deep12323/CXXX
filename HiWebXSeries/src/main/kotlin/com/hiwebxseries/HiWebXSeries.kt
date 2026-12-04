package com.hiwebxseries

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.*
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

class HiWebXSeries : MainAPI() {
    override var mainUrl = "https://hiwebxseries.hot"
    override var name = "HiWebXSeries"
    override val hasMainPage = true
    override var lang = "hi"
    override val hasDownloadSupport = true
    override val hasChromecastSupport = true
    override val supportedTypes = setOf(TvType.NSFW)
    override val vpnStatus = VPNStatus.MightBeNeeded

    private val cfKiller by lazy { CloudflareKiller() }

    private suspend fun cfGetDoc(url: String, referer: String = "$mainUrl/"): Document {
        val resp = runCatching { app.get(url, referer = referer, timeout = 20) }.getOrNull()
        if (resp != null && resp.isSuccessful && !resp.text.contains("Just a moment", ignoreCase = true)) {
            return resp.document
        }
        return app.get(url, referer = referer, interceptor = cfKiller, timeout = 60).document
    }

    override val mainPage = mainPageOf(
        "" to "Latest",
        "short-films" to "Short Films",
        "series" to "Series",
        "categories" to "Categories",
    )

    private fun Element.toVideoResult(): SearchResponse? {
        val anchor = this.selectFirst("a") ?: return null
        val url = anchor.attr("href").takeIf { it.isNotBlank() } ?: return null
        val title = this.selectFirst("h2.vtitle")?.text()
            ?: anchor.selectFirst("img")?.attr("alt") ?: ""
        if (title.isBlank()) return null
        val posterUrl = anchor.selectFirst("img")?.attr("src")

        return newMovieSearchResponse(title, url, TvType.NSFW) {
            this.posterUrl = fixUrlNull(posterUrl)
        }
    }

    private fun Element.toSeriesResult(): SearchResponse? {
        val url = this.attr("href").takeIf { it.isNotBlank() } ?: return null
        val title = this.selectFirst("span.name")?.text() ?: ""
        if (title.isBlank()) return null
        val style = this.attr("style")
        val posterUrl = if (style.contains("url(")) style.substringAfter("url(").substringBefore(")").trim('\'', '"') else null

        return newMovieSearchResponse(title, url, TvType.NSFW) {
            this.posterUrl = fixUrlNull(posterUrl)
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = when {
            request.data.isEmpty() && page == 1 -> "$mainUrl/"
            request.data.isEmpty() -> "$mainUrl/page/$page/"
            page == 1 -> "$mainUrl/${request.data}/"
            else -> "$mainUrl/${request.data}/page/$page/"
        }
        val document = cfGetDoc(url)

        val home = when (request.data) {
            "" -> document.select("li.godx-box").mapNotNull { it.toVideoResult() }
            else -> document.select("a.video.blk").mapNotNull { it.toSeriesResult() }
        }
        val hasNext = document.select("link[rel=next]").isNotEmpty() && home.isNotEmpty()
        return newHomePageResponse(HomePageList(request.name, home, true), hasNext)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val document = cfGetDoc("$mainUrl/search/$query")
        val searchResult: List<SearchResponse> =
            document.select("li.godx-box").mapNotNull { it.toVideoResult() }
        return searchResult.toNewSearchResponseList()
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = cfGetDoc(url)

        if (url.contains("/series/") || url.contains("/playlist/") ||
            url.contains("/short-film/") || url.contains("/category/")
        ) {
            val title = doc.selectFirst("h1.relt")?.text()?.removePrefix("All ")?.removeSuffix(" Videos")
                ?: doc.selectFirst("meta[property=og:title]")?.attr("content") ?: "$name"
            val episodes = doc.select("li.godx-box").mapNotNull { box ->
                val anchor = box.selectFirst("a") ?: return@mapNotNull null
                val epUrl = anchor.attr("href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val epTitle = box.selectFirst("h2.vtitle")?.text() ?: ""
                val epPoster = anchor.selectFirst("img")?.attr("src")
                val epNum = Regex("""Episode\s*(\d+)""").find(epTitle)?.groupValues?.get(1)?.toIntOrNull()

                newEpisode(epUrl) {
                    this.name = epTitle
                    this.posterUrl = fixUrlNull(epPoster)
                    this.episode = epNum ?: 0
                }
            }
            if (episodes.isNotEmpty()) {
                return newTvSeriesLoadResponse(title, url, TvType.NSFW, episodes) {
                    this.posterUrl = fixUrlNull(doc.selectFirst("meta[property=og:image]")?.attr("content"))
                }
            }
        }

        val title = doc.selectFirst("h1")?.text()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.substringBefore("»") ?: "$name"
        val poster = fixUrlNull(doc.selectFirst("meta[property=og:image]")?.attr("content"))
        val description = doc.selectFirst("meta[name=description]")?.attr("content")?.trim()

        return newMovieLoadResponse(title.trim(), url, TvType.NSFW, url) {
            this.posterUrl = poster
            this.plot = description
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = cfGetDoc(data)
        val cfHeaders = runCatching { cfKiller.getCookieHeaders(mainUrl).toMap() }.getOrDefault(emptyMap())
        document.select("video source").mapNotNull { source ->
            val src = source.attr("src").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val quality = source.attr("size").toIntOrNull() ?: Qualities.Unknown.value

            callback.invoke(
                newExtractorLink(name, "$name ${source.attr("size")}p", src) {
                    this.referer = data
                    this.headers = cfHeaders
                    this.quality = quality
                    this.type = ExtractorLinkType.VIDEO
                }
            )
        }
        return true
    }
}

package com.Phisher98

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

class CornHubProvider : MainAPI() {
    private val globalTvType = TvType.NSFW
    override var mainUrl              = "https://www.pornhub.com"
    override var name                 = "CornHub"
    override val hasMainPage          = true
    override var lang                 = "en"
    override val hasQuickSearch       = false
    override val hasDownloadSupport   = true
    override val hasChromecastSupport = true
    override val supportedTypes       = setOf(TvType.NSFW)
    override val vpnStatus            = VPNStatus.MightBeNeeded

    override val mainPage = mainPageOf(
        "${mainUrl}/video?o=mr&hd=1&page="           to "Recently Featured",
        "${mainUrl}/video?o=tr&t=w&hd=1&page="       to "Top Rated",
        "${mainUrl}/video?o=mv&t=w&hd=1&page="       to "Most Viewed",
        "${mainUrl}/video?o=ht&t=w&hd=1&page="       to "Hottest",
        "${mainUrl}/video?p=professional&hd=1&page=" to "Professional",
        "${mainUrl}/video?o=lg&hd=1&page="           to "Longest",
        "${mainUrl}/video?p=homemade&hd=1&page="     to "Homemade",
        "${mainUrl}/video?o=cm&t=w&hd=1&page="       to "Newest",
    )

    private val cookies = mapOf(
        "hasVisited" to "1",
        "accessAgeDisclaimerPH" to "1",
        "age_verified" to "1",
        "platform" to "pc"
    )

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    private fun extractOrigin(url: String): String {
        return try {
            val uri = URI(url)
            if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) {
                "${uri.scheme}://${uri.host}"
            } else {
                mainUrl
            }
        } catch (_: Exception) {
            mainUrl
        }
    }

    private fun Element.toVideoSearchResponse(baseOrigin: String = mainUrl): SearchResponse? {
        val anchor = selectFirst("span.title a, a[href*=view_video], div.phimage a, a") ?: return null
        val rawHref = anchor.attr("href").trim()
        if (rawHref.isBlank() || rawHref == "#" || rawHref.startsWith("javascript:")) return null

        val link = when {
            rawHref.startsWith("http://") || rawHref.startsWith("https://") -> rawHref
            rawHref.startsWith("//") -> "https:$rawHref"
            rawHref.startsWith("/") -> "$baseOrigin$rawHref"
            else -> fixUrlNull(rawHref) ?: return null
        }

        val title = selectFirst("span.title a")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: anchor.attr("title").trim().takeIf { it.isNotBlank() }
            ?: selectFirst("div.phimage a")?.attr("title")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null

        val img = fetchImgUrl(selectFirst("img"))
        return newMovieSearchResponse(
            name = title,
            url = link,
            type = globalTvType,
        ) {
            this.posterUrl = img
        }
    }

    private fun parseVideoList(document: Document, baseOrigin: String = mainUrl): List<SearchResponse> {
        val items = document.select("div.sectionWrapper div.wrap")
            .ifEmpty { document.select("li.pcVideoListItem, li.videoblock") }
        return items.mapNotNull { it.toVideoSearchResponse(baseOrigin) }.distinctBy { it.url }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val categoryData = request.data
        val categoryName = request.name
        val pagedLink = if (page > 0) categoryData + page else categoryData
        val response = app.get(pagedLink, headers = defaultHeaders, cookies = cookies)
        val baseOrigin = extractOrigin(response.url)
        val home = parseVideoList(response.document, baseOrigin)
        if (home.isEmpty()) {
            throw ErrorLoadingException("No homepage data found!")
        }
        return newHomePageResponse(
            list = HomePageList(
                name = categoryName,
                list = home,
                isHorizontalImages = true
            ),
            hasNext = true
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/video/search?search=$encoded"
        val response = app.get(url, headers = defaultHeaders, cookies = cookies)
        return parseVideoList(response.document, extractOrigin(response.url))
    }

    override suspend fun load(url: String): LoadResponse {
        val response = app.get(url, headers = defaultHeaders, cookies = cookies)
        val soup = response.document
        val baseOrigin = extractOrigin(response.url)
        val title = soup.selectFirst(".title span, h1.title")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: soup.selectFirst("head meta[property=og:title]")?.attr("content")?.trim()
            ?: ""
        val poster = fetchImgUrl(soup.selectFirst("div.video-wrapper .mainPlayerDiv img"))
            ?: soup.selectFirst("head meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }
        val tags = soup.select("div.categoriesWrapper a")
            .mapNotNull { it.text().trim().replace(", ", "").takeIf { t -> t.isNotBlank() } }

        val actors = soup.select("div.video-wrapper div.video-info-row.userRow div.userInfo div.usernameWrap a")
            .mapNotNull { it.text().trim().takeIf { a -> a.isNotBlank() } }

        val relatedVideo = soup.select("li.fixedSizeThumbContainer, ul#recommendedVideos li.pcVideoListItem, ul#relatedVideosCenter li.pcVideoListItem")
            .mapNotNull { it.toVideoSearchResponse(baseOrigin) }
            .distinctBy { it.url }

        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = poster
            this.plot = title
            this.tags = tags
            addActors(actors)
            this.recommendations = relatedVideo
        }
    }

    private fun extractFlashvarsJson(document: Document): JSONObject? {
        val flashvarsRegex = Regex("""var\s+flashvars_\d+\s*=\s*(\{.*?\})\s*;""", RegexOption.DOT_MATCHES_ALL)
        for (script in document.select("script")) {
            val data = script.data()
            if (!data.contains("mediaDefinitions")) continue
            val candidate = flashvarsRegex.find(data)?.groupValues?.get(1)
                ?: data.substringAfter("=", "").substringBeforeLast(";").trim()
            if (candidate.startsWith("{")) {
                try {
                    return JSONObject(candidate)
                } catch (_: Exception) {
                }
            }
        }
        return null
    }

    private suspend fun emitMediaDefinitions(
        mediaDefinitions: JSONArray,
        baseOrigin: String,
        refererUrl: String,
        callback: (ExtractorLink) -> Unit,
        allowNestedGetMedia: Boolean = true
    ): Boolean {
        var found = false
        for (i in 0 until mediaDefinitions.length()) {
            val item = mediaDefinitions.optJSONObject(i) ?: continue
            val rawUrl = item.optString("videoUrl").trim()
            if (rawUrl.isBlank()) continue

            val videoUrl = when {
                rawUrl.startsWith("http://") || rawUrl.startsWith("https://") -> rawUrl
                rawUrl.startsWith("//") -> "https:$rawUrl"
                rawUrl.startsWith("/") -> "$baseOrigin$rawUrl"
                else -> "$baseOrigin/$rawUrl"
            }

            if (allowNestedGetMedia && videoUrl.contains("/video/get_media")) {
                val resText = runCatching {
                    app.get(
                        url = videoUrl,
                        headers = defaultHeaders + ("Referer" to refererUrl),
                        cookies = cookies
                    ).text.trim()
                }.getOrNull()
                if (!resText.isNullOrBlank() && resText.startsWith("[")) {
                    val nested = runCatching { JSONArray(resText) }.getOrNull()
                    if (nested != null && emitMediaDefinitions(nested, baseOrigin, refererUrl, callback, false)) {
                        found = true
                    }
                    continue
                }
            }

            val qualityObj = item.opt("quality")
            val parsedQuality = if (qualityObj != null && qualityObj !is JSONArray) {
                Regex("(\\d+)").find(qualityObj.toString())?.groupValues?.get(1)
                    ?.let { getQualityFromName(it) } ?: Qualities.Unknown.value
            } else {
                Qualities.Unknown.value
            }

            val format = item.optString("format").lowercase()
            if (format == "hls" || videoUrl.contains(".m3u8")) {
                val generated = runCatching {
                    M3u8Helper.generateM3u8(
                        source = name,
                        streamUrl = videoUrl,
                        referer = "$baseOrigin/",
                        headers = defaultHeaders
                    )
                }.getOrDefault(emptyList())

                if (generated.isNotEmpty()) {
                    generated.forEach(callback)
                    found = true
                } else {
                    callback(
                        newExtractorLink(
                            source = name,
                            name = name,
                            url = videoUrl,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.quality = parsedQuality
                            this.referer = "$baseOrigin/"
                        }
                    )
                    found = true
                }
            } else {
                callback(
                    newExtractorLink(
                        source = name,
                        name = name,
                        url = videoUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.quality = parsedQuality
                        this.referer = "$baseOrigin/"
                    }
                )
                found = true
            }
        }
        return found
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val request = app.get(url = data, headers = defaultHeaders, cookies = cookies)
        val baseOrigin = extractOrigin(request.url)
        val flashvars = extractFlashvarsJson(request.document) ?: return false
        val mediaDefinitions = flashvars.optJSONArray("mediaDefinitions") ?: return false
        return emitMediaDefinitions(mediaDefinitions, baseOrigin, request.url, callback)
    }

    private fun fetchImgUrl(imgsrc: Element?): String? {
        if (imgsrc == null) return null
        val attrs = listOf("data-src", "data-thumb_url", "data-mediumthumb", "src", "data-mediabook")
        for (attr in attrs) {
            val value = imgsrc.attr(attr).trim()
            if (value.isNotBlank() && !value.startsWith("data:")) {
                return if (value.startsWith("//")) "https:$value" else value
            }
        }
        return null
    }
}

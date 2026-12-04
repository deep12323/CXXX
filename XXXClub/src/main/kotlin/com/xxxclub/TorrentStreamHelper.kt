package com.xxxclub

import java.net.URLDecoder
import java.net.URLEncoder

object TorrentStreamHelper {

    private val FALLBACK_TRACKERS = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "http://tracker.opentrackr.org:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://open.demonii.com:1337/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://tracker.bittor.pw:1337/announce",
        "udp://tracker.qu.ax:6969/announce",
        "http://tracker.qu.ax:6969/announce",
        "udp://tracker.dler.org:6969/announce",
        "http://tracker2.dler.org:80/announce",
        "udp://tracker.openbittorrent.com:6969/announce",
        "http://tracker.openbittorrent.com:80/announce",
        "udp://explodie.org:6969/announce",
        "udp://tracker.tiny-vps.com:6969/announce",
        "udp://p4p.arenabg.com:1337/announce",
        "https://tracker.tamersunion.org:443/announce",
        "udp://tracker.cyberia.is:6969/announce",
        "udp://tracker.moeking.me:6969/announce",
        "udp://retracker.lanta-net.ru:2710/announce"
    )

    private val BTIH_REGEX = Regex("""xt=urn:btih:([0-9a-fA-F]{40}|[A-Za-z2-7]{32})""", RegexOption.IGNORE_CASE)
    private val DN_REGEX = Regex("""[?&]dn=([^&]+)""", RegexOption.IGNORE_CASE)
    private val TR_REGEX = Regex("""[?&]tr=([^&]+)""", RegexOption.IGNORE_CASE)

    fun buildMagnet(infoHash: String, title: String, pageTrackers: List<String> = emptyList()): String {
        val cleanHash = infoHash.trim().lowercase()
        val encodedTitle = runCatching {
            URLEncoder.encode(title.trim().ifBlank { "XXXClub" }, "UTF-8").replace("+", "%20")
        }.getOrNull() ?: "XXXClub"
        val sb = StringBuilder("magnet:?xt=urn:btih:$cleanHash&dn=$encodedTitle")

        val seen = mutableSetOf<String>()
        for (tr in (pageTrackers + FALLBACK_TRACKERS)) {
            val cleanTr = tr.trim()
            if (cleanTr.isBlank()) continue
            val key = cleanTr.lowercase()
            if (seen.add(key)) {
                val encodedTr = runCatching { URLEncoder.encode(cleanTr, "UTF-8") }.getOrNull() ?: cleanTr
                sb.append("&tr=").append(encodedTr)
            }
        }
        return sb.toString()
    }

    fun normalizeMagnetUri(uri: String, fallbackTitle: String = "XXXClub"): String {
        val trimmed = uri.trim()
        val idx = trimmed.indexOf("magnet:?", ignoreCase = true)
        val rawMagnet = if (idx >= 0) {
            "magnet:?" + trimmed.substring(idx + "magnet:?".length)
        } else {
            trimmed
        }

        val hash = BTIH_REGEX.find(rawMagnet)?.groupValues?.get(1)
        if (hash.isNullOrBlank()) {
            return rawMagnet.replace(" ", "%20")
        }

        val rawDn = DN_REGEX.find(rawMagnet)?.groupValues?.get(1)
        val decodedDn = if (!rawDn.isNullOrBlank()) {
            runCatching { URLDecoder.decode(rawDn, "UTF-8") }.getOrDefault(rawDn)
        } else {
            fallbackTitle
        }

        val trackers = TR_REGEX.findAll(rawMagnet).mapNotNull { m ->
            val rawTr = m.groupValues[1].trim()
            if (rawTr.isBlank()) null
            else runCatching { URLDecoder.decode(rawTr, "UTF-8") }.getOrDefault(rawTr)
        }.toList()

        return buildMagnet(hash, decodedDn, trackers)
    }

    fun enrichMagnetTrackers(magnetUrl: String, fallbackTitle: String = "XXXClub"): String {
        return normalizeMagnetUri(magnetUrl, fallbackTitle)
    }
}

package com.xxxclub

import android.content.Context
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.net.URLDecoder
import java.net.URLEncoder

data class TorrentVideoFile(
    val id: Int,
    val path: String,
    val length: Long,
    val extension: String
) {
    val fileName: String get() = path.substringAfterLast('/')
}

data class TorrServerSession(
    val serverUrl: String,
    val hash: String,
    val files: List<TorrentVideoFile>
)

data class TorrServerResolveResult(
    val session: TorrServerSession?,
    val serverUrl: String?,
    val error: String?
)

object TorrentStreamHelper {

    val VIDEO_EXTENSIONS = setOf(
        "mp4", "mkv", "avi", "wmv", "mov", "flv", "webm", "m4v", "ts", "mpg", "mpeg", "vob",
        "m2ts", "mts", "divx", "3gp", "ogm", "iso"
    )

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

    @Volatile
    private var activeServerUrl: String? = null

    @Volatile
    private var configuredUrl: String? = null

    @Volatile
    private var lastActiveHash: String? = null

    @Volatile
    private var keepAliveJob: Job? = null

    fun prewarmAsync(context: Context) {
        val appCtx = context.applicationContext ?: context
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { getOrStartTorrServer(appCtx) }
        }
    }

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

    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format("%.2f GB", bytes / gb)
            bytes >= mb -> String.format("%.1f MB", bytes / mb)
            bytes >= kb -> String.format("%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    fun cleanVideoDisplayName(rawPath: String): String {
        val name = rawPath.substringAfterLast('/')
        return name.substringBeforeLast('.').ifBlank { name }
    }

    val naturalOrderComparator = Comparator<String> { a, b ->
        var ia = 0
        var ib = 0
        while (ia < a.length && ib < b.length) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isDigit() && cb.isDigit()) {
                var endA = ia
                while (endA < a.length && a[endA].isDigit()) endA++
                var endB = ib
                while (endB < b.length && b[endB].isDigit()) endB++

                val numA = a.substring(ia, endA).trimStart('0').ifEmpty { "0" }
                val numB = b.substring(ib, endB).trimStart('0').ifEmpty { "0" }
                if (numA.length != numB.length) return@Comparator numA.length.compareTo(numB.length)
                val cmp = numA.compareTo(numB)
                if (cmp != 0) return@Comparator cmp

                ia = endA
                ib = endB
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return@Comparator cmp
                ia++
                ib++
            }
        }
        a.length.compareTo(b.length)
    }

    suspend fun resolveTorrServerSession(
        context: Context?,
        magnetUrl: String,
        title: String,
        maxWaitSeconds: Int
    ): TorrServerSession? {
        return resolveWithDiagnostics(context, magnetUrl, title, maxWaitSeconds).session
    }

    suspend fun resolveWithDiagnostics(
        context: Context?,
        magnetUrl: String,
        title: String,
        maxWaitSeconds: Int
    ): TorrServerResolveResult {
        return try {
            val serverUrl = getOrStartTorrServer(context)
                ?: return TorrServerResolveResult(null, null, "TorrServer failed to start or is unreachable")

            val (addJson, addErr) = addTorrentJson(serverUrl, magnetUrl, title)
            if (addJson == null) {
                return TorrServerResolveResult(null, serverUrl, addErr ?: "TorrServer rejected torrent")
            }

            val hash = addJson.optString("hash").takeIf { it.isNotBlank() }
                ?: return TorrServerResolveResult(null, serverUrl, "TorrServer returned empty torrent hash")

            startKeepAliveHeartbeat(serverUrl, hash)

            val immediateFiles = extractVideoFilesFromJson(addJson)
            if (immediateFiles.isNotEmpty()) {
                return TorrServerResolveResult(TorrServerSession(serverUrl, hash, immediateFiles), serverUrl, null)
            }

            val files = waitForVideoFiles(serverUrl, hash, maxWaitSeconds)
            if (files.isEmpty()) {
                return TorrServerResolveResult(
                    null,
                    serverUrl,
                    "Timed out waiting for torrent metadata (${maxWaitSeconds}s)"
                )
            }
            TorrServerResolveResult(TorrServerSession(serverUrl, hash, files), serverUrl, null)
        } catch (t: Throwable) {
            TorrServerResolveResult(null, activeServerUrl, t.message ?: t.javaClass.simpleName)
        }
    }

    fun buildStreamUrl(serverUrl: String, fileName: String, hash: String, fileId: Int): String {
        val encodedName = runCatching {
            URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
        }.getOrNull() ?: "video.mp4"
        return "$serverUrl/stream/$encodedName?link=$hash&index=$fileId&play"
    }

    private fun candidateClassLoaders(context: Context?): List<ClassLoader> {
        return listOfNotNull(
            context?.classLoader,
            context?.applicationContext?.classLoader,
            Thread.currentThread().contextClassLoader,
            TorrentStreamHelper::class.java.classLoader
        ).distinct()
    }

    private fun findClass(name: String, context: Context?): Class<*>? {
        for (cl in candidateClassLoaders(context)) {
            val cls = runCatching { Class.forName(name, true, cl) }.getOrNull()
            if (cls != null) return cls
        }
        return null
    }

    private suspend fun isServerAlive(url: String): Boolean {
        return try {
            app.get("$url/echo", timeout = 1L).code == 200
        } catch (_: Throwable) {
            false
        }
    }

    private fun getInbuiltUrlFromReflection(context: Context?): String? {
        val torrentClass = findClass("com.lagradost.cloudstream3.ui.player.Torrent", context) ?: return null
        return try {
            val field: Field = torrentClass.getDeclaredField("TORRENT_SERVER_URL")
            field.isAccessible = true
            val url = field.get(null) as? String
            url?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun setInbuiltUrlViaReflection(context: Context?, url: String) {
        val torrentClass = findClass("com.lagradost.cloudstream3.ui.player.Torrent", context) ?: return
        runCatching {
            val field = torrentClass.getDeclaredField("TORRENT_SERVER_URL")
            field.isAccessible = true
            field.set(null, url)
        }
    }

    private fun injectTrackers(context: Context?) {
        val torrServerClass = findClass("torrServer.TorrServer", context) ?: return
        runCatching {
            val addTrackersMethod = torrServerClass.getDeclaredMethod("addTrackers", String::class.java)
            addTrackersMethod.isAccessible = true
            addTrackersMethod.invoke(null, FALLBACK_TRACKERS.joinToString("\n"))
        }
    }

    private fun startInbuiltTorrServer(context: Context): String? {
        return try {
            findClass("go.Seq", context)?.let { seqClass ->
                runCatching { seqClass.getDeclaredMethod("load").invoke(null) }
            }
            val torrServerClass = findClass("torrServer.TorrServer", context) ?: return null
            val startMethod: Method = torrServerClass.getDeclaredMethod(
                "startTorrentServer",
                String::class.java,
                Long::class.javaPrimitiveType
            )
            val port = startMethod.invoke(null, context.cacheDir.absolutePath, 0L) as? Long ?: return null
            if (port <= 0) return null

            val url = "http://127.0.0.1:$port"
            setInbuiltUrlViaReflection(context, url)
            injectTrackers(context)
            url
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun getOrStartTorrServer(context: Context?): String? {
        activeServerUrl?.let { url ->
            if (isServerAlive(url)) return url
        }

        getInbuiltUrlFromReflection(context)?.let { url ->
            if (isServerAlive(url)) {
                activeServerUrl = url
                injectTrackers(context)
                return url
            }
        }

        val externalUrl = "http://127.0.0.1:8090"
        if (isServerAlive(externalUrl)) {
            activeServerUrl = externalUrl
            return externalUrl
        }

        if (context != null) {
            val appCtx = context.applicationContext ?: context
            val bootedUrl = startInbuiltTorrServer(appCtx)
            if (bootedUrl != null) {
                for (i in 1..20) {
                    if (isServerAlive(bootedUrl)) {
                        activeServerUrl = bootedUrl
                        return bootedUrl
                    }
                    delay(150)
                }
            }
        }
        return null
    }

    private fun startKeepAliveHeartbeat(serverUrl: String, hash: String) {
        lastActiveHash = hash
        keepAliveJob?.cancel()
        keepAliveJob = CoroutineScope(Dispatchers.IO).launch {
            while (lastActiveHash == hash) {
                runCatching {
                    val getPayload = JSONObject().apply {
                        put("action", "get")
                        put("hash", hash)
                    }
                    app.post("$serverUrl/torrents", json = getPayload, timeout = 3L)
                }
                delay(3500)
            }
        }
    }

    private suspend fun addTorrentJson(serverUrl: String, magnetUrl: String, title: String): Pair<JSONObject?, String?> {
        return try {
            val payload = JSONObject().apply {
                put("action", "add")
                put("link", magnetUrl)
                put("title", title)
                put("save_to_db", false)
            }
            val resp = app.post("$serverUrl/torrents", json = payload, timeout = 12L)
            val body = resp.text
            if (body.isBlank()) {
                return null to "TorrServer HTTP ${resp.code} (empty response)"
            }
            JSONObject(body) to null
        } catch (t: Throwable) {
            null to (t.message ?: t.javaClass.simpleName)
        }
    }

    private fun extractVideoFilesFromJson(json: JSONObject): List<TorrentVideoFile> {
        if (!json.has("file_stats")) return emptyList()
        val stats = json.optJSONArray("file_stats") ?: return emptyList()
        if (stats.length() == 0) return emptyList()

        val allFiles = mutableListOf<TorrentVideoFile>()
        for (i in 0 until stats.length()) {
            val item = stats.optJSONObject(i) ?: continue
            val path = item.optString("path")
            if (path.isBlank() || path.contains(".pad", ignoreCase = true)) continue
            val ext = path.substringAfterLast('.', "").lowercase()
            allFiles.add(
                TorrentVideoFile(
                    id = item.optInt("id", i + 1),
                    path = path,
                    length = item.optLong("length", 0L),
                    extension = ext
                )
            )
        }
        val videoFiles = allFiles.filter { it.extension in VIDEO_EXTENSIONS }
        val chosen = videoFiles.ifEmpty { allFiles }
        return chosen.sortedWith { a, b -> naturalOrderComparator.compare(a.path, b.path) }
    }

    private suspend fun waitForVideoFiles(
        serverUrl: String,
        hash: String,
        maxWaitSeconds: Int
    ): List<TorrentVideoFile> {
        val maxAttempts = (maxWaitSeconds * 2).coerceAtLeast(1)
        for (attempt in 1..maxAttempts) {
            delay(500)
            try {
                val payload = JSONObject().apply {
                    put("action", "get")
                    put("hash", hash)
                }
                val respText = app.post("$serverUrl/torrents", json = payload, timeout = 5L).text
                if (respText.isBlank()) continue
                val files = extractVideoFilesFromJson(JSONObject(respText))
                if (files.isNotEmpty()) return files
            } catch (_: Throwable) {
                // Retry until timeout
            }
        }
        return emptyList()
    }

    fun decodeParam(value: String): String {
        return runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
    }
}

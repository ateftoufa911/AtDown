package com.atdown.app.engine

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.atdown.app.model.VideoItem
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import java.util.concurrent.TimeUnit

object VideoAnalyzer {

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val ignoredIframeHosts = listOf(
        "googletagmanager.com",
        "doubleclick.net",
        "googlesyndication.com",
        "google.com/recaptcha",
        "gstatic.com",
        "facebook.com/plugins",
        "platform.twitter.com/widgets",
        "accounts.google.com",
        "cookiebot.com",
        "onetrust.com"
    )

    private val directMediaExtRegex = Regex(
        """https?://[^\s"'<>\\]+\.(?:mp4|m3u8|webm|mpd|mov|mkv)(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE
    )

    private val knownEmbedRegex = Regex(
        """https?://(?:www\.)?(?:youtube\.com/embed/|youtube-nocookie\.com/embed/|player\.vimeo\.com/video/|dailymotion\.com/embed/video/|youtu\.be/)[^\s"'<>\\]+""",
        RegexOption.IGNORE_CASE
    )

    suspend fun analyzePage(
        context: Context,
        rawUrl: String,
        onStatus: (String) -> Unit
    ): List<VideoItem> = withContext(Dispatchers.IO) {
        EngineManager.ensureInitialized(context)

        val pageUrl = normalizeUrl(rawUrl)
        val found = LinkedHashMap<String, VideoItem>()

        // 1. Extraction directe via yt-dlp (gère pages simples, playlists et extracteur générique)
        onStatus("Analyse de la page avec yt-dlp…")
        val directItems = runCatching { extractWithYtDlp(pageUrl, pageUrl, allowPlaylist = true) }
            .getOrDefault(emptyList())

        for (item in directItems) {
            val resolved = if (item.durationSeconds <= 0L && item.url.isNotBlank() && directItems.size <= 15) {
                runCatching {
                    extractWithYtDlp(item.url, pageUrl, allowPlaylist = false).firstOrNull()
                }.getOrNull() ?: item
            } else {
                item
            }
            addUnique(found, resolved)
        }

        // 2. Scan HTML complet pour vidéos embarquées/hébergées sur d'autres sites (<video>, <source>, <iframe>, liens)
        onStatus("Recherche des vidéos intégrées et externes…")
        val candidates = runCatching { scrapeVideoCandidates(pageUrl) }.getOrDefault(emptyList())

        var inspected = 0
        for (candidate in candidates) {
            if (inspected >= 20) break
            val key = canonicalKey(candidate)
            if (found.containsKey(key)) continue
            if (candidate == pageUrl && found.isNotEmpty()) continue

            inspected++
            onStatus("Analyse de la source externe ($inspected/${candidates.size.coerceAtMost(20)})…")

            val extracted = runCatching {
                extractWithYtDlp(candidate, pageUrl, allowPlaylist = false)
            }.getOrDefault(emptyList())

            if (extracted.isNotEmpty()) {
                for (item in extracted) {
                    val withDuration = if (item.durationSeconds <= 0L && isDirectStreamUrl(item.url)) {
                        item.copy(durationSeconds = probeDurationFallback(item.url, pageUrl))
                    } else {
                        item
                    }
                    addUnique(found, withDuration)
                }
            } else if (isDirectStreamUrl(candidate)) {
                val duration = probeDurationFallback(candidate, pageUrl)
                val fallbackTitle = Uri.parse(candidate).lastPathSegment
                    ?.substringBefore('?')
                    ?.takeIf { it.isNotBlank() }
                    ?: "Vidéo détectée"
                addUnique(
                    found,
                    VideoItem(
                        id = candidate.hashCode().toString(),
                        title = fallbackTitle,
                        url = candidate,
                        refererUrl = pageUrl,
                        durationSeconds = duration,
                        sourceHost = hostOf(candidate)
                    )
                )
            }
        }

        found.values.toList()
    }

    private fun extractWithYtDlp(
        targetUrl: String,
        refererUrl: String,
        allowPlaylist: Boolean
    ): List<VideoItem> {
        val request = YoutubeDLRequest(targetUrl).apply {
            addOption("--dump-single-json")
            addOption("--no-warnings")
            addOption("--ignore-errors")
            if (allowPlaylist) {
                addOption("--flat-playlist")
            } else {
                addOption("--no-playlist")
            }
            if (refererUrl.isNotBlank() && refererUrl != targetUrl) {
                addOption("--referer", refererUrl)
            }
        }

        val response = YoutubeDL.getInstance().execute(request)
        val rawOut = response.out.trim()
        val jsonStart = rawOut.indexOf('{')
        if (jsonStart < 0) return emptyList()

        val root = JSONObject(rawOut.substring(jsonStart))
        val results = mutableListOf<VideoItem>()

        if (root.has("entries")) {
            val entries = root.optJSONArray("entries")
            if (entries != null) {
                for (i in 0 until entries.length()) {
                    val entry = entries.optJSONObject(i) ?: continue
                    val entryUrl = entry.optString("webpage_url")
                        .ifBlank { entry.optString("url") }
                        .ifBlank { targetUrl }
                    val title = entry.optString("title")
                        .ifBlank { entry.optString("id", "Vidéo ${i + 1}") }
                    val duration = parseDuration(entry)
                    val id = entry.optString("id").ifBlank { entryUrl }
                    results.add(
                        VideoItem(
                            id = id,
                            title = title,
                            url = entryUrl,
                            refererUrl = refererUrl,
                            durationSeconds = duration,
                            sourceHost = hostOf(entryUrl)
                        )
                    )
                }
            }
        } else if (root.has("id") || root.has("title") || root.has("url")) {
            val videoUrl = root.optString("webpage_url")
                .ifBlank { targetUrl }
            val title = root.optString("title")
                .ifBlank { root.optString("id", "Vidéo") }
            val duration = parseDuration(root)
            val id = root.optString("id").ifBlank { videoUrl }
            results.add(
                VideoItem(
                    id = id,
                    title = title,
                    url = videoUrl,
                    refererUrl = refererUrl,
                    durationSeconds = duration,
                    sourceHost = hostOf(videoUrl)
                )
            )
        }

        return results
    }

    private fun scrapeVideoCandidates(pageUrl: String): List<String> {
        val req = Request.Builder()
            .url(pageUrl)
            .header("User-Agent", USER_AGENT)
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val contentType = resp.header("Content-Type").orEmpty().lowercase()
            if (contentType.isNotEmpty() &&
                !contentType.contains("html") &&
                !contentType.contains("xml") &&
                !contentType.contains("text")
            ) {
                return emptyList()
            }

            val finalUrl = resp.request.url.toString()
            val bodyBytes = resp.body?.bytes() ?: return emptyList()
            val html = bodyBytes.take(3_000_000).toByteArray().toString(Charsets.UTF_8)

            val doc = Jsoup.parse(html, finalUrl)
            val candidates = LinkedHashSet<String>()

            fun addCandidate(raw: String?) {
                if (raw.isNullOrBlank()) return
                val clean = raw.trim()
                if (!clean.startsWith("http://") && !clean.startsWith("https://")) return
                if (ignoredIframeHosts.any { clean.contains(it, ignoreCase = true) }) return
                candidates.add(clean)
            }

            // <video> & <source>
            for (el in doc.select("video[src], source[src]")) {
                addCandidate(el.absUrl("src"))
            }
            for (el in doc.select("video[data-src], source[data-src]")) {
                addCandidate(el.absUrl("data-src"))
            }

            // <iframe> externes
            for (el in doc.select("iframe[src]")) {
                addCandidate(el.absUrl("src"))
            }
            for (el in doc.select("iframe[data-src]")) {
                addCandidate(el.absUrl("data-src"))
            }

            // Balises OpenGraph / Twitter
            for (el in doc.select("meta[property=og:video], meta[property=og:video:url], meta[property=og:video:secure_url], meta[name=twitter:player]")) {
                addCandidate(el.absUrl("content").ifBlank { el.attr("content") })
            }

            // Liens directs ou liens vers plateformes vidéo
            for (el in doc.select("a[href]")) {
                val href = el.absUrl("href")
                if (isDirectStreamUrl(href) || isKnownVideoHost(href)) {
                    addCandidate(href)
                }
            }

            // URLs vidéo dans scripts / HTML brut
            for (match in directMediaExtRegex.findAll(html)) {
                addCandidate(match.value)
            }
            for (match in knownEmbedRegex.findAll(html)) {
                addCandidate(match.value)
            }

            return candidates.toList()
        }
    }

    private fun probeDurationFallback(videoUrl: String, refererUrl: String): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            val headers = hashMapOf("User-Agent" to USER_AGENT)
            if (refererUrl.isNotBlank()) headers["Referer"] = refererUrl
            retriever.setDataSource(videoUrl, headers)
            val ms = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            ms / 1000L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun parseDuration(obj: JSONObject): Long {
        val sec = obj.optDouble("duration", -1.0)
        if (!sec.isNaN() && sec > 0) return sec.toLong()
        return 0L
    }

    private fun addUnique(map: LinkedHashMap<String, VideoItem>, item: VideoItem) {
        val key = canonicalKey(item.url)
        val existing = map[key]
        if (existing == null) {
            map[key] = item
        } else if (existing.durationSeconds <= 0L && item.durationSeconds > 0L) {
            map[key] = item
        }
    }

    private fun canonicalKey(url: String): String {
        return url.trim().removeSuffix("/").lowercase()
    }

    private fun isDirectStreamUrl(url: String): Boolean {
        val path = url.substringBefore('?').lowercase()
        return path.endsWith(".mp4") ||
            path.endsWith(".m3u8") ||
            path.endsWith(".webm") ||
            path.endsWith(".mpd") ||
            path.endsWith(".mov") ||
            path.endsWith(".mkv")
    }

    private fun isKnownVideoHost(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("youtube.com/watch") ||
            lower.contains("youtu.be/") ||
            lower.contains("vimeo.com/") ||
            lower.contains("dailymotion.com/video") ||
            lower.contains("twitch.tv/videos") ||
            lower.contains("rumble.com/") ||
            lower.contains("streamable.com/")
    }

    private fun hostOf(url: String): String {
        return Uri.parse(url).host?.removePrefix("www.") ?: "Source web"
    }

    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }
}

package com.telegraphvault.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

object TelegraphParser {

    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 15; SM-S948B) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val urlRegex = Regex("https?://[^\\s<>\"']+", RegexOption.IGNORE_CASE)
    private val illegalCharsRegex = Regex("[\\\\/:*?\"<>|\\r\\n\\t]+")
    private val multiSpaceRegex = Regex("\\s+")

    fun extractUrl(rawText: String?): String? {
        if (rawText.isNullOrBlank()) return null
        val trimmed = rawText.trim()
        val match = urlRegex.find(trimmed)?.value
        if (match != null) {
            return match.trimEnd('.', ',', ')', ']', ';', '!')
        }
        val lower = trimmed.lowercase(Locale.US)
        if (lower.contains("telegra.ph/") || lower.contains("graph.org/") ||
            lower.contains("te.legra.ph/") || lower.contains("tgraph.io/")
        ) {
            return "https://$trimmed"
        }
        return null
    }

    suspend fun fetchAlbum(
        context: Context,
        rawInput: String,
        includeVideos: Boolean = true
    ): TelegraphAlbum = withContext(Dispatchers.IO) {
        val cleanUrl = extractUrl(rawInput)
            ?: throw IllegalArgumentException("সঠিক Telegraph লিংক পাওয়া যায়নি।")

        val parsedHttpUrl = cleanUrl.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("URL ফরম্যাট সঠিক নয়: $cleanUrl")

        val host = parsedHttpUrl.host.lowercase(Locale.US)
        val origin = "${parsedHttpUrl.scheme}://${parsedHttpUrl.host}"
        val encodedPath = parsedHttpUrl.encodedPath.trimStart('/')

        var rawTitle = ""
        var author: String? = null
        val collected = LinkedHashMap<String, MediaType>()

        // Layer 1: Official Telegraph / Graph JSON API (fastest, uncompressed source URLs)
        if (encodedPath.isNotEmpty() && (host.endsWith("telegra.ph") || host.endsWith("graph.org"))) {
            val apiBase = if (host.endsWith("graph.org")) {
                "https://api.graph.org"
            } else {
                "https://api.telegra.ph"
            }
            val apiUrl = "$apiBase/getPage/$encodedPath?return_content=true"
            runCatching {
                val apiResult = fetchFromApi(apiUrl, origin, includeVideos)
                if (apiResult != null) {
                    rawTitle = apiResult.first
                    author = apiResult.second
                    collected.putAll(apiResult.third)
                }
            }
        }

        // Layer 2: Full HTML Jsoup fallback (supports mirrors, tgraph.io, and lazy-loaded embeds)
        if (collected.isEmpty()) {
            val htmlResult = fetchFromHtml(cleanUrl, includeVideos)
            if (rawTitle.isBlank()) rawTitle = htmlResult.first
            if (author.isNullOrBlank()) author = htmlResult.second
            collected.putAll(htmlResult.third)
        }

        if (collected.isEmpty()) {
            throw IllegalStateException("এই টেলিগ্রাফ পোস্টে কোনো ছবি বা ভিডিও পাওয়া যায়নি।")
        }

        val finalTitle = rawTitle.ifBlank { fallbackTitleFromUrl(cleanUrl) }
        val items = collected.entries.mapIndexed { idx, entry ->
            MediaItem(
                index = idx,
                url = entry.key,
                type = entry.value,
                isAlreadySaved = DownloadLedger.isStillPresentOnDevice(context, entry.key)
            )
        }

        TelegraphAlbum(
            sourceUrl = cleanUrl,
            title = finalTitle,
            author = author,
            items = items
        )
    }

    private fun fetchFromApi(
        apiUrl: String,
        origin: String,
        includeVideos: Boolean
    ): Triple<String, String?, LinkedHashMap<String, MediaType>>? {
        val req = Request.Builder()
            .url(apiUrl)
            .header("User-Agent", USER_AGENT)
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string() ?: return null
            val root = JSONObject(body)
            if (!root.optBoolean("ok", false)) return null

            val result = root.optJSONObject("result") ?: return null
            val title = result.optString("title", "").trim()
            val author = result.optString("author_name", "").trim().takeIf { it.isNotEmpty() }
            val contentArray = result.optJSONArray("content")

            val media = LinkedHashMap<String, MediaType>()
            if (contentArray != null) {
                extractNodes(contentArray, origin, includeVideos, media)
            }
            return Triple(title, author, media)
        }
    }

    private fun extractNodes(
        nodes: JSONArray,
        origin: String,
        includeVideos: Boolean,
        out: LinkedHashMap<String, MediaType>
    ) {
        for (i in 0 until nodes.length()) {
            val item = nodes.opt(i)
            if (item is JSONObject) {
                val tag = item.optString("tag", "").lowercase(Locale.US)
                val attrs = item.optJSONObject("attrs")
                when (tag) {
                    "img" -> {
                        val src = attrs?.optString("src", "")?.trim().orEmpty()
                        resolveUrl(src, origin)?.let { out.putIfAbsent(it, MediaType.IMAGE) }
                    }

                    "video", "source" -> {
                        if (includeVideos) {
                            val src = attrs?.optString("src", "")?.trim().orEmpty()
                            resolveUrl(src, origin)?.let { out.putIfAbsent(it, MediaType.VIDEO) }
                        }
                    }
                }
                val children = item.optJSONArray("children")
                if (children != null) {
                    extractNodes(children, origin, includeVideos, out)
                }
            }
        }
    }

    private fun fetchFromHtml(
        sourceUrl: String,
        includeVideos: Boolean
    ): Triple<String, String?, LinkedHashMap<String, MediaType>> {
        val req = Request.Builder()
            .url(sourceUrl)
            .header("User-Agent", USER_AGENT)
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("পেজ লোড ব্যর্থ হয়েছে (HTTP ${resp.code})")
            }
            val html = resp.body?.string()
                ?: throw IllegalStateException("পেজ থেকে কোনো ডেটা পাওয়া যায়নি।")
            val finalUrl = resp.request.url.toString()
            val doc = Jsoup.parse(html, finalUrl)

            val rawTitle = doc.selectFirst("article h1")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
                    ?.takeIf { it.isNotEmpty() }
                ?: doc.title()
                    .replace(" – Telegraph", "")
                    .replace(" — Telegraph", "")
                    .trim()

            val author = doc.selectFirst("address a, address")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }

            val media = LinkedHashMap<String, MediaType>()
            val container = doc.selectFirst("article, .tl_article_content") ?: doc.body()

            for (el in container.select("img, video, source")) {
                when (el.tagName().lowercase(Locale.US)) {
                    "img" -> {
                        val abs = el.absUrl("src").ifBlank { el.absUrl("data-src") }.trim()
                        if (abs.startsWith("http://") || abs.startsWith("https://")) {
                            media.putIfAbsent(abs, MediaType.IMAGE)
                        }
                    }

                    "video", "source" -> {
                        if (includeVideos) {
                            val abs = el.absUrl("src").trim()
                            if (abs.startsWith("http://") || abs.startsWith("https://")) {
                                media.putIfAbsent(abs, MediaType.VIDEO)
                            }
                        }
                    }
                }
            }

            return Triple(rawTitle, author, media)
        }
    }

    private fun resolveUrl(src: String, origin: String): String? {
        if (src.isBlank() || src.startsWith("data:")) return null
        return when {
            src.startsWith("http://") || src.startsWith("https://") -> src
            src.startsWith("//") -> "https:$src"
            src.startsWith("/") -> "$origin$src"
            else -> "$origin/$src"
        }
    }

    private fun fallbackTitleFromUrl(url: String): String {
        val seg = url.toHttpUrlOrNull()?.pathSegments?.lastOrNull()?.takeIf { it.isNotBlank() }
        return seg?.replace("-", " ")
            ?: ("Telegraph_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()))
    }

    fun sanitizeFolderName(rawTitle: String): String {
        val cleaned = rawTitle
            .replace(illegalCharsRegex, " ")
            .replace(multiSpaceRegex, " ")
            .trim()
            .trim('.')
            .trim()

        val limited = if (cleaned.length > 64) cleaned.substring(0, 64).trim().trim('.') else cleaned
        return limited.ifBlank {
            "Telegraph_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        }
    }
}

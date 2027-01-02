package com.ambox.app

import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * Shared provider utilities ported from original CloudStream plugins:
 * - P.A.C.K.E.R JS unpacker (3isk & Asia2TV)
 * - Base64 / Custom Base64 / RC4 helpers (3isk & MyCima)
 * - Media URL & quality detection
 * - Cancellable OkHttp request execution
 * - Arabic/English title normalization & fuzzy match scoring
 */
object ProviderUtils {

    const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    val sharedClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(9, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    val noRedirectClient: OkHttpClient by lazy {
        sharedClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val BLOCKED_HOST_HINTS = listOf(
        "doubleclick", "googlesyndication", "google-analytics", "googletagmanager",
        "facebook.com/tr", "adservice", "popads", "propellerads", "exoclick",
        "cloudflareinsights", "yandex.ru/metrika", "favicon"
    )

    fun isBlockedAdUrl(url: String): Boolean {
        val low = url.lowercase()
        return BLOCKED_HOST_HINTS.any { low.contains(it) }
    }

    fun urlEncode(value: String): String = try {
        URLEncoder.encode(value, "UTF-8")
    } catch (_: Exception) {
        value.replace(" ", "+")
    }

    fun originOf(url: String): String = try {
        val uri = URI(url.trim())
        val scheme = uri.scheme?.takeIf { it.isNotBlank() } ?: "https"
        val host = uri.host ?: return ""
        val port = if (uri.port != -1 && uri.port != 80 && uri.port != 443) ":${uri.port}" else ""
        "$scheme://$host$port"
    } catch (_: Exception) {
        ""
    }

    fun normalizeUrl(raw: String, baseUrl: String): String {
        val trimmed = raw.trim().replace("\\/", "/").replace("&amp;", "&")
        if (trimmed.isBlank() || trimmed.startsWith("javascript:", true) || trimmed.startsWith("data:", true)) {
            return ""
        }
        if (trimmed.startsWith("//")) return "https:$trimmed"
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
        val origin = originOf(baseUrl).ifBlank { baseUrl.trimEnd('/') }
        return if (trimmed.startsWith("/")) "$origin$trimmed" else "$origin/$trimmed"
    }

    fun decodeBase64Safe(input: String): String {
        val clean = input.trim()
            .replace("\n", "")
            .replace("\r", "")
            .replace(" ", "")
        if (clean.isBlank()) return ""
        val padded = when (clean.length % 4) {
            2 -> "$clean=="
            3 -> "$clean="
            else -> clean
        }
        return try {
            String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Exception) {
            try {
                String(Base64.decode(padded, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
            } catch (_: Exception) {
                ""
            }
        }
    }

    /**
     * Custom Base64 alphabet decoder used by MyCima/WeCima obfuscated URLs.
     */
    fun customB64Decode(input: String): ByteArray {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val clean = input.trim().replace("=", "")
        val out = ArrayList<Byte>(clean.length)
        var buffer = 0
        var bits = 0
        for (ch in clean) {
            val idx = alphabet.indexOf(ch)
            if (idx < 0) continue
            buffer = (buffer shl 6) or idx
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.add(((buffer shr bits) and 0xFF).toByte())
            }
        }
        return out.toByteArray()
    }

    /**
     * RC4 stream cipher helper ported from MyCimaProvider.kt.
     */
    fun rc4(key: ByteArray, data: ByteArray): ByteArray {
        if (key.isEmpty()) return data
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0..255) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val tmp = s[i]; s[i] = s[j]; s[j] = tmp
        }
        val out = ByteArray(data.size)
        var i = 0; j = 0
        for (k in data.indices) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val tmp = s[i]; s[i] = s[j]; s[j] = tmp
            val t = (s[i] + s[j]) and 0xFF
            out[k] = ((data[k].toInt() and 0xFF) xor s[t]).toByte()
        }
        return out
    }

    /**
     * Decode MyCima/WeCima "wecima" encoded URL strings if present.
     */
    fun decodeWecimaUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
        if (trimmed.startsWith("//")) return "https:$trimmed"
        val cleaned = trimmed.replace("aHR0c", "aHR0c")
        val idx = cleaned.indexOf("aHR0c")
        if (idx >= 0) {
            val dec = decodeBase64Safe(cleaned.substring(idx))
            if (dec.startsWith("http", true)) return dec
        }
        val plain = decodeBase64Safe(trimmed)
        return if (plain.startsWith("http", true)) plain else trimmed
    }

    /**
     * JavaScript P.A.C.K.E.R unpacker (handles base 2..62) ported from 3isk & Asia2TV.
     */
    fun unpackPacker(source: String): String {
        val result = StringBuilder()
        val pattern = Pattern.compile(
            """eval\(function\(p,a,c,k,e,[dr]\)\{.*?\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""",
            Pattern.DOTALL
        )
        val matcher = pattern.matcher(source)
        while (matcher.find()) {
            try {
                val payload = jsUnescape(matcher.group(1) ?: continue)
                val radix = (matcher.group(2) ?: "36").toIntOrNull()?.coerceIn(2, 62) ?: 36
                val count = (matcher.group(3) ?: "0").toIntOrNull() ?: 0
                val keywords = (matcher.group(4) ?: "").split("|")
                val tokenPattern = Pattern.compile("""\b([0-9a-zA-Z]+)\b""")
                val tm = tokenPattern.matcher(payload)
                val sb = StringBuffer()
                while (tm.find()) {
                    val word = tm.group(1) ?: continue
                    val idx = fromBaseN(word, radix)
                    val replacement = if (idx in 0 until count && idx < keywords.size && keywords[idx].isNotEmpty()) {
                        keywords[idx]
                    } else {
                        word
                    }
                    tm.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(replacement))
                }
                tm.appendTail(sb)
                result.append(sb.toString()).append('\n')
            } catch (_: Exception) {
                // Ignore malformed packer snippet
            }
        }
        return result.toString()
    }

    private fun fromBaseN(word: String, radix: Int): Int {
        val chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        var value = 0
        for (ch in word) {
            val digit = chars.indexOf(ch)
            if (digit < 0 || digit >= radix) return -1
            value = value * radix + digit
        }
        return value
    }

    private fun jsUnescape(input: String): String = input
        .replace("\\'", "'")
        .replace("\\\"", "\"")
        .replace("\\n", "\n")
        .replace("\\r", "\r")
        .replace("\\/", "/")
        .replace("\\\\", "\\")

    /**
     * Extract direct HLS/MP4 media URLs from HTML/JS/unpacked scripts.
     */
    fun extractDirectMediaUrls(text: String, baseUrl: String = ""): List<String> {
        val found = LinkedHashSet<String>()
        val unpacked = if (text.contains("eval(function(p,a,c,k,e,")) unpackPacker(text) else ""
        val combined = "$text\n$unpacked"

        // Hex-escaped m3u8/mp4 (MyCima Extractor.kt)
        val hexRe = Regex("""\\x([0-9a-fA-F]{2})""")
        val unhexed = if (combined.contains("\\x68\\x74\\x74\\x70")) {
            hexRe.replace(combined) { it.groupValues[1].toInt(16).toChar().toString() }
        } else combined

        val mediaRegex = Regex("""https?:\\?/\\?/[^\s"'<>\\)]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\)]*)?""", RegexOption.IGNORE_CASE)
        mediaRegex.findAll(unhexed).forEach { m ->
            val u = normalizeUrl(m.value, baseUrl)
            if (u.isNotBlank() && !isBlockedAdUrl(u)) found.add(u)
        }

        // Quoted file:"..." or src:"..." pointing to m3u8/mp4
        val fileRegex = Regex("""(?:file|src|source|hls|url)\s*[:=]\s*["']([^"']+\.(?:m3u8|mp4)[^"']*)["']""", RegexOption.IGNORE_CASE)
        fileRegex.findAll(unhexed).forEach { m ->
            val u = normalizeUrl(m.groupValues[1], baseUrl)
            if (u.isNotBlank() && !isBlockedAdUrl(u)) found.add(u)
        }

        return found.toList()
    }

    fun extractIframeUrls(html: String, baseUrl: String): List<String> {
        val found = LinkedHashSet<String>()
        val re = Regex("""<iframe[^>]+(?:src|data-src|data-lazy-src)\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        re.findAll(html).forEach { m ->
            val u = normalizeUrl(m.groupValues[1], baseUrl)
            if (u.isNotBlank() && !isBlockedAdUrl(u) && !u.endsWith(".jpg", true) && !u.endsWith(".png", true)) {
                found.add(u)
            }
        }
        return found.toList()
    }

    fun detectPlaybackType(url: String, hint: String = ""): PlaybackType {
        val low = url.lowercase()
        val h = hint.lowercase()
        return when {
            h == "hls" || low.contains(".m3u8") || low.contains("mpegurl") || low.contains("/hls/") -> PlaybackType.HLS
            h == "mp4" || low.contains(".mp4") || low.contains("mime=video/mp4") -> PlaybackType.MP4
            else -> PlaybackType.EMBED
        }
    }

    fun parseQualityFromText(text: String): String {
        val low = text.lowercase()
        return when {
            low.contains("2160") || low.contains("4k") || low.contains("uhd") -> "4K"
            low.contains("1080") || low.contains("fhd") -> "1080p"
            low.contains("720") || Regex("""\bhd\b""").containsMatchIn(low) -> "720p"
            low.contains("480") || Regex("""\bsd\b""").containsMatchIn(low) -> "480p"
            low.contains("360") -> "360p"
            low.contains("240") -> "240p"
            else -> "متعدد"
        }
    }

    fun cleanTitleForSearch(raw: String): String {
        return raw
            .replace(Regex("""\b(19|20)\d{2}\b"""), " ")
            .replace(Regex("""(فيلم|مسلسل|انمي|أنمي|مترجم|مدبلج|كامل|اون لاين|أون لاين|بجودة|HD|FHD|4K|WEB-DL|BluRay)""", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("""[:\-–—_•|()\[\]]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun normalizeForMatch(s: String): String {
        return cleanTitleForSearch(s)
            .lowercase()
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ة', 'ه')
            .replace('ى', 'ي')
            .replace(Regex("""[^\p{L}\p{N}\s]"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    fun titleMatchScore(query: String, candidate: String): Int {
        val q = normalizeForMatch(query)
        val c = normalizeForMatch(candidate)
        if (q.isBlank() || c.isBlank()) return 0
        if (q == c) return 100
        if (c.contains(q)) return 80
        val qTokens = q.split(" ").filter { it.length >= 2 }
        if (qTokens.isEmpty()) return 0
        val hits = qTokens.count { c.contains(it) }
        return ((hits * 70) / qTokens.size).coerceIn(0, 79)
    }

    fun executeGet(
        url: String,
        headers: Map<String, String> = emptyMap(),
        cancelToken: CancelToken? = null,
        client: OkHttpClient = sharedClient
    ): HttpResult? {
        if (cancelToken?.isCancelled() == true) return null
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", headers["User-Agent"] ?: DEFAULT_UA)
            .header("Accept", headers["Accept"] ?: "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", headers["Accept-Language"] ?: "ar,en-US;q=0.8,en;q=0.7")
        headers.forEach { (k, v) ->
            if (!k.equals("User-Agent", true) && !k.equals("Accept", true) && !k.equals("Accept-Language", true)) {
                builder.header(k, v)
            }
        }
        val call = client.newCall(builder.build())
        cancelToken?.register(call)
        return try {
            call.execute().use { res ->
                HttpResult(
                    code = res.code,
                    body = res.body?.string().orEmpty(),
                    finalUrl = res.request.url.toString(),
                    location = res.header("Location").orEmpty(),
                    contentType = res.header("Content-Type").orEmpty()
                )
            }
        } catch (_: IOException) {
            null
        } catch (_: Exception) {
            null
        } finally {
            cancelToken?.unregister(call)
        }
    }

    fun executePostForm(
        url: String,
        formBody: String,
        headers: Map<String, String> = emptyMap(),
        cancelToken: CancelToken? = null,
        contentType: String = "application/x-www-form-urlencoded; charset=UTF-8",
        client: OkHttpClient = sharedClient
    ): HttpResult? {
        if (cancelToken?.isCancelled() == true) return null
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", headers["User-Agent"] ?: DEFAULT_UA)
            .post(formBody.toRequestBody(contentType.toMediaType()))
        headers.forEach { (k, v) ->
            if (!k.equals("User-Agent", true)) builder.header(k, v)
        }
        val call = client.newCall(builder.build())
        cancelToken?.register(call)
        return try {
            call.execute().use { res ->
                HttpResult(
                    code = res.code,
                    body = res.body?.string().orEmpty(),
                    finalUrl = res.request.url.toString(),
                    location = res.header("Location").orEmpty(),
                    contentType = res.header("Content-Type").orEmpty()
                )
            }
        } catch (_: Exception) {
            null
        } finally {
            cancelToken?.unregister(call)
        }
    }

    /**
     * Resolve common embed redirects safely while preserving Referer & User-Agent.
     */
    fun resolveRedirectOnce(
        url: String,
        referer: String = "",
        userAgent: String = DEFAULT_UA,
        cancelToken: CancelToken? = null
    ): String {
        val headers = mutableMapOf("User-Agent" to userAgent)
        if (referer.isNotBlank()) headers["Referer"] = referer
        val res = executeGet(url, headers, cancelToken, noRedirectClient) ?: return url
        return if (res.code in 300..399 && res.location.isNotBlank()) {
            normalizeUrl(res.location, url)
        } else {
            res.finalUrl.ifBlank { url }
        }
    }

    data class HttpResult(
        val code: Int,
        val body: String,
        val finalUrl: String,
        val location: String,
        val contentType: String
    ) {
        val isSuccess: Boolean get() = code in 200..299
    }
}

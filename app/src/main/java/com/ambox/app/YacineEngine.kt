package com.ambox.app

import android.content.Context
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/**
 * Fully repaired native Yacine TV engine ported from Yacintv.zip.
 * - Centralized HTTPS-first domain resolver used uniformly by ALL endpoints
 * - Validates Firebase Remote Config endpoints before saving as active
 * - Tracks dead DNS hosts with cooldown so defunct domains are never hammered as primary
 * - Persists last known good categories/channels cache and returns cached flag offline
 * - Classifies errors internally (Logcat + diagnostic) and returns clean Arabic user messages
 * - Never disables SSL certificate verification
 */
class YacineEngine(private val context: Context) {

    companion object {
        private const val TAG = "YacineEngine"
        private const val PREFS_NAME = "ambox_yacine_prefs"
        private const val PREF_SAVED_DOMAIN_KEY = "YACINE_SAVED_DOMAIN_URL"
        private const val PREF_CACHED_HOME_KEY = "YACINE_CACHED_HOME_JSON"
        private const val PREF_CACHED_HOME_TS_KEY = "YACINE_CACHED_HOME_TS"

        private const val FB_PROJECT_ID = "ycntv-7a08e"
        private const val FB_PROJECT_NUMBER = "692330584196"
        private const val FB_APP_ID = "1:692330584196:android:68ea9f0c920aa17904cad1"
        private const val FB_API_KEY = "AIzaSyDRKL14PPiXzk7qNUNLgV2IsjasxNpWLeU"
        private const val FB_PKG = "ver3.ycntivi.off"
        private const val FB_CERT = "E404353443FB03A54702D53E2C7563D791D92559"

        private const val DEFAULT_MAIN_URL = "https://def11.ycnapi.com/api"
        private const val FALLBACK_URL = "https://deft.yacinelive.com/api"
        private const val BASE_KEY = "c!xZj+N9&G@Ev@vw"
        private const val DEFAULT_REFERER = "https://yacinneeee.live/"
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private const val MEMORY_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val DEAD_HOST_COOLDOWN_MS = 10 * 60 * 1000L

        @Volatile private var cachedUrl: String = ""
        @Volatile private var cachedEtag: String? = null
        @Volatile private var cachedFid: String? = null
        @Volatile private var cachedToken: String? = null
        @Volatile private var cachedHomeJson: String? = null
        @Volatile private var cachedHomeTs: Long = 0L

        @Volatile private var lastErrorType: String = "none"
        @Volatile private var lastDiagnostic: String = ""
        private val deadHosts = ConcurrentHashMap<String, Long>()
    }

    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private fun hostOf(url: String): String = try {
        URI(url).host.orEmpty().lowercase()
    } catch (_: Exception) {
        ""
    }

    private fun isHostInCooldown(url: String): Boolean {
        val host = hostOf(url)
        if (host.isBlank()) return false
        val failedAt = deadHosts[host] ?: return false
        if (System.currentTimeMillis() - failedAt > DEAD_HOST_COOLDOWN_MS) {
            deadHosts.remove(host)
            return false
        }
        return true
    }

    private fun markHostDead(url: String) {
        val host = hostOf(url)
        if (host.isNotBlank()) deadHosts[host] = System.currentTimeMillis()
    }

    private fun clearHostDead(url: String) {
        val host = hostOf(url)
        if (host.isNotBlank()) deadHosts.remove(host)
    }

    private fun normalizeApiBase(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isBlank()) return ""
        val withScheme = when {
            trimmed.startsWith("https://", true) -> trimmed
            trimmed.startsWith("http://", true) -> trimmed.replaceFirst("http://", "https://", ignoreCase = true)
            else -> "https://$trimmed"
        }
        return if (withScheme.endsWith("/api", true)) withScheme else "$withScheme/api"
    }

    private fun getSavedApiUrl(): String {
        val mem = cachedUrl
        if (mem.isNotBlank()) return mem
        return prefs.getString(PREF_SAVED_DOMAIN_KEY, "")?.takeIf { it.isNotBlank() }?.also {
            cachedUrl = it
        }.orEmpty()
    }

    private fun saveApiUrl(url: String) {
        val norm = normalizeApiBase(url)
        if (norm.isBlank()) return
        cachedUrl = norm
        clearHostDead(norm)
        prefs.edit().putString(PREF_SAVED_DOMAIN_KEY, norm).apply()
    }

    private fun recordError(type: String, detail: String) {
        lastErrorType = type
        lastDiagnostic = detail
        Log.w(TAG, "[$type] $detail")
    }

    private fun userFriendlyMessage(type: String): String = when (type) {
        "dns", "offline", "timeout" -> "تعذر الاتصال بخدمة البث حاليًا. جارٍ التحقق من الاتصال وإعادة محاولة المزامنة."
        "http_403", "http_404" -> "خدمة البث غير متاحة مؤقتًا من المصدر الخارجي. اضغط إعادة المحاولة لاحقًا."
        "firebase" -> "تعذر تحديث نطاق البث تلقائيًا حاليًا. تأكد من اتصال الإنترنت وحاول مجددًا."
        "decrypt" -> "تعذر قراءة بيانات القنوات من المصدر حاليًا."
        "empty" -> "لا توجد قنوات متاحة حاليًا من المصدر."
        else -> "تعذر الاتصال بخدمة البث حاليًا."
    }

    private fun generateFid(): String {
        val randomBytes = ByteArray(17)
        SecureRandom().nextBytes(randomBytes)
        randomBytes[0] = ((randomBytes[0].toInt() and 0x0F) or 0x70).toByte()
        return Base64.encodeToString(
            randomBytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        ).take(22)
    }

    private fun getFirebaseToken(fid: String): String? {
        val url = "https://firebaseinstallations.googleapis.com/v1/projects/$FB_PROJECT_ID/installations"
        val jsonBody = JSONObject()
            .put("fid", fid)
            .put("appId", FB_APP_ID)
            .put("authVersion", "FIS_v2")
            .put("sdkVersion", "a:18.0.0")
            .toString()

        val request = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("X-Android-Package", FB_PKG)
            .header("X-Android-Cert", FB_CERT)
            .header("x-goog-api-key", FB_API_KEY)
            .header(
                "x-firebase-client",
                "H4sIAAAAAAAA_6tWykhNLCpJSk0sKVayio7VUSpLLSrOzM9TslIyUqoFAFyivEQfAAAA"
            )
            .header(
                "User-Agent",
                "Dalvik/2.1.0 (Linux; U; Android 16; RMX5061 Build/BP2A.250605.015)"
            )
            .post(jsonBody.toRequestBody("application/json".toMediaType()))
            .build()

        return try {
            client.newCall(request).execute().use { res ->
                if (res.isSuccessful) {
                    val body = res.body?.string().orEmpty()
                    JSONObject(body).optJSONObject("authToken")?.optString("token")?.takeIf { it.isNotBlank() }
                } else {
                    recordError("firebase", "Firebase token HTTP ${res.code}")
                    null
                }
            }
        } catch (e: Exception) {
            recordError("firebase", "Firebase token exception: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private suspend fun syncDynamicApiUrl(forceFresh: Boolean = false): String? = withContext(Dispatchers.IO) {
        var fid = cachedFid
        var token = cachedToken

        if (forceFresh || fid.isNullOrEmpty() || token.isNullOrEmpty()) {
            fid = generateFid()
            token = getFirebaseToken(fid)
            if (!token.isNullOrEmpty()) {
                cachedFid = fid
                cachedToken = token
            }
        }
        if (token.isNullOrEmpty() || fid.isNullOrEmpty()) return@withContext null

        val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val currentTimeIso = isoFormat.format(Date())

        val url =
            "https://firebaseremoteconfig.googleapis.com/v1/projects/$FB_PROJECT_NUMBER/namespaces/firebase:fetch"
        val jsonPayload = JSONObject()
            .put("appVersion", "3.1")
            .put("firstOpenTime", currentTimeIso)
            .put("timeZone", "Africa/Algiers")
            .put("appInstanceIdToken", token)
            .put("languageCode", "ar-DZ")
            .put("appBuild", "4")
            .put("appInstanceId", fid)
            .put("countryCode", "DZ")
            .put("analyticsUserProperties", JSONObject())
            .put("appId", FB_APP_ID)
            .put("platformVersion", "36")
            .put("sdkVersion", "22.0.0")
            .put("packageName", FB_PKG)
            .toString()

        val reqBuilder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("X-Goog-Api-Key", FB_API_KEY)
            .header("X-Android-Package", FB_PKG)
            .header("X-Android-Cert", FB_CERT)
            .header("X-Goog-Firebase-Installations-Auth", token)
            .header("X-Firebase-RC-Fetch-Type", "BASE/1")
            .header(
                "User-Agent",
                "Dalvik/2.1.0 (Linux; U; Android 16; RMX5061 Build/BP2A.250605.015)"
            )
            .post(jsonPayload.toRequestBody("application/json".toMediaType()))

        if (!forceFresh && !cachedEtag.isNullOrBlank()) {
            reqBuilder.header("If-None-Match", cachedEtag!!)
        }

        try {
            client.newCall(reqBuilder.build()).execute().use { res ->
                res.header("ETag")?.let { cachedEtag = it }
                if (res.code == 304) {
                    return@withContext getSavedApiUrl().takeIf { it.isNotBlank() }
                }
                if (res.isSuccessful) {
                    val body = res.body?.string().orEmpty()
                    val obj = JSONObject(body)
                    val rawDomain = obj.optJSONObject("entries")?.optString("defaults").orEmpty()
                    if (rawDomain.isNotBlank()) {
                        return@withContext normalizeApiBase(rawDomain)
                    }
                    // Also handle case where state=NO_CHANGE but saved URL exists
                    return@withContext getSavedApiUrl().takeIf { it.isNotBlank() }
                } else {
                    recordError("firebase", "RemoteConfig HTTP ${res.code}")
                }
            }
        } catch (e: Exception) {
            recordError("firebase", "RemoteConfig error: ${e.javaClass.simpleName}: ${e.message}")
        }
        null
    }

    private fun decrypt(encryptedText: String, tHeader: String): String {
        return try {
            val fullKey = (BASE_KEY + tHeader).toByteArray(Charsets.UTF_8)
            val decodedBytes = Base64.decode(encryptedText.trim(), Base64.DEFAULT)
            val result = ByteArray(decodedBytes.size)
            for (i in decodedBytes.indices) {
                result[i] = (decodedBytes[i].toInt() xor fullKey[i % fullKey.size].toInt()).toByte()
            }
            String(result, Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    private fun executeYacineRequest(baseUrl: String, path: String): JSONObject? {
        val cleanBase = baseUrl.trimEnd('/')
        val cleanPath = path.trimStart('/')
        val fullUrl = "$cleanBase/$cleanPath"
        return try {
            val request = Request.Builder()
                .url(fullUrl)
                .header("User-Agent", "okhttp/4.12.0")
                .header("Accept", "application/json")
                .build()

            client.newCall(request).execute().use { response ->
                when {
                    response.code == 200 -> {
                        val body = response.body?.string().orEmpty()
                        val tHeader = response.header("t").orEmpty()
                        if (body.isBlank()) {
                            recordError("decrypt", "Empty body from $fullUrl")
                            return null
                        }
                        val decrypted = decrypt(body, tHeader)
                        if (decrypted.isBlank()) {
                            recordError("decrypt", "Decryption failed for $fullUrl")
                            return null
                        }
                        clearHostDead(cleanBase)
                        JSONObject(decrypted)
                    }
                    response.code == 403 -> {
                        recordError("http_403", "HTTP 403 on $fullUrl")
                        null
                    }
                    response.code == 404 -> {
                        recordError("http_404", "HTTP 404 on $fullUrl")
                        null
                    }
                    else -> {
                        recordError("http_${response.code}", "HTTP ${response.code} on $fullUrl")
                        null
                    }
                }
            }
        } catch (e: UnknownHostException) {
            markHostDead(cleanBase)
            recordError("dns", "UnknownHostException: ${e.message} | $fullUrl")
            null
        } catch (e: SocketTimeoutException) {
            recordError("timeout", "Timeout on $fullUrl")
            null
        } catch (e: Exception) {
            recordError("offline", "${e.javaClass.simpleName}: ${e.message} | $fullUrl")
            null
        }
    }

    /**
     * Centralized domain selection & request path shared by ALL Yacine TV calls
     * (categories, channels, and channel/{id}).
     * Strict HTTPS-first; validates Remote Config domain with a real request before persisting.
     */
    private suspend fun fetchYacine(path: String, forceSyncFirst: Boolean = false): JSONObject? =
        withContext(Dispatchers.IO) {
            val orderedCandidates = LinkedHashSet<String>()

            if (forceSyncFirst) {
                syncDynamicApiUrl(forceFresh = true)?.let { orderedCandidates.add(it) }
            }

            val saved = getSavedApiUrl()
            if (saved.isNotBlank() && !isHostInCooldown(saved)) {
                orderedCandidates.add(saved)
            }
            if (!isHostInCooldown(DEFAULT_MAIN_URL)) {
                orderedCandidates.add(DEFAULT_MAIN_URL)
            }

            // Try active HTTPS candidates first
            for (base in orderedCandidates) {
                val res = executeYacineRequest(base, path)
                if (res != null) {
                    saveApiUrl(base)
                    return@withContext res
                }
            }

            // Refresh dynamic endpoint via Firebase Remote Config if not already tried
            if (!forceSyncFirst) {
                val dynamic = syncDynamicApiUrl(forceFresh = false)
                if (!dynamic.isNullOrBlank() && !orderedCandidates.contains(dynamic)) {
                    val res = executeYacineRequest(dynamic, path)
                    if (res != null) {
                        saveApiUrl(dynamic)
                        return@withContext res
                    }
                }
            }

            // Last-resort fallback only if not already marked DNS-dead
            if (!isHostInCooldown(FALLBACK_URL) && !orderedCandidates.contains(FALLBACK_URL)) {
                val res = executeYacineRequest(FALLBACK_URL, path)
                if (res != null) {
                    saveApiUrl(FALLBACK_URL)
                    return@withContext res
                }
            }

            null
        }

    private fun loadPersistedHome(): JSONObject? {
        val raw = prefs.getString(PREF_CACHED_HOME_KEY, "")?.takeIf { it.isNotBlank() } ?: return null
        return try {
            JSONObject(raw).put("cached", true)
        } catch (_: Exception) {
            null
        }
    }

    private fun persistHome(json: String) {
        cachedHomeJson = json
        cachedHomeTs = System.currentTimeMillis()
        prefs.edit()
            .putString(PREF_CACHED_HOME_KEY, json)
            .putLong(PREF_CACHED_HOME_TS_KEY, cachedHomeTs)
            .apply()
    }

    suspend fun getHomeJson(forceRefresh: Boolean = false): String = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (!forceRefresh && !cachedHomeJson.isNullOrBlank() && now - cachedHomeTs < MEMORY_CACHE_TTL_MS) {
            return@withContext cachedHomeJson!!
        }

        lastErrorType = "none"
        lastDiagnostic = ""

        val categoriesResp = fetchYacine("categories", forceSyncFirst = forceRefresh)
        val categoriesArr = categoriesResp?.optJSONArray("data")

        if (categoriesArr == null || categoriesArr.length() == 0) {
            val type = if (lastErrorType == "none") "empty" else lastErrorType
            val persisted = loadPersistedHome()
            if (persisted != null) {
                return@withContext persisted
                    .put("status", "cached")
                    .put("errorType", type)
                    .put("message", "تعذر التحديث الآن — يتم عرض آخر قائمة قنوات محفوظة.")
                    .put("diagnostic", lastDiagnostic)
                    .toString()
            }
            return@withContext JSONObject()
                .put("status", "error")
                .put("errorType", type)
                .put("message", userFriendlyMessage(type))
                .put("diagnostic", lastDiagnostic)
                .put("categories", JSONArray())
                .toString()
        }

        val catList = (0 until categoriesArr.length()).mapNotNull { categoriesArr.optJSONObject(it) }
        val builtCategories = coroutineScope {
            catList.map { cat ->
                async {
                    val catId = cat.optString("id")
                    val catName = cat.optString("name").ifBlank { "باقة" }
                    val chResp = fetchYacine("categories/$catId/channels")
                    val chArr = chResp?.optJSONArray("data") ?: JSONArray()
                    val channels = JSONArray()
                    for (i in 0 until chArr.length()) {
                        val c = chArr.optJSONObject(i) ?: continue
                        channels.put(
                            JSONObject()
                                .put("id", c.optString("id"))
                                .put("name", c.optString("name").ifBlank { "قناة" })
                                .put("logo", c.optString("logo"))
                                .put("category", catName)
                        )
                    }
                    if (channels.length() == 0) null
                    else JSONObject()
                        .put("id", catId)
                        .put("name", catName)
                        .put("channels", channels)
                }
            }.awaitAll().filterNotNull()
        }

        val outCats = JSONArray()
        builtCategories.forEach { outCats.put(it) }

        if (outCats.length() == 0) {
            return@withContext JSONObject()
                .put("status", "error")
                .put("errorType", "empty")
                .put("message", userFriendlyMessage("empty"))
                .put("diagnostic", lastDiagnostic)
                .put("categories", JSONArray())
                .toString()
        }

        val json = JSONObject()
            .put("status", "ok")
            .put("cached", false)
            .put("source", "yacine")
            .put("categories", outCats)
            .toString()

        persistHome(json)
        json
    }

    private fun resolveDirectStreamUrl(rawUrl: String, rawReferer: String, userAgent: String): String {
        if (!rawUrl.contains("varie-redirect.com", true)) return rawUrl
        return try {
            val uri = URI(rawUrl)
            val host = uri.host ?: return rawUrl
            val isHttps = rawUrl.startsWith("https://", true)
            val port = if (uri.port != -1) uri.port else (if (isHttps) 443 else 80)
            val path = (if (uri.rawPath.isNullOrEmpty()) "/" else uri.rawPath) +
                (if (uri.rawQuery != null) "?${uri.rawQuery}" else "")

            val socket = if (isHttps) {
                HttpsURLConnection.getDefaultSSLSocketFactory().createSocket(host, port)
            } else {
                Socket(host, port)
            }
            socket.soTimeout = 7000
            val rawRequest = "GET $path HTTP/1.1\r\n" +
                "Host: $host\r\n" +
                "User-Agent: $userAgent\r\n" +
                "Referer: $rawReferer\r\n" +
                "accept: */*\r\n" +
                "Connection: close\r\n\r\n"

            socket.getOutputStream().write(rawRequest.toByteArray(Charsets.UTF_8))
            socket.getOutputStream().flush()
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            var line: String?
            var location: String? = null
            while (reader.readLine().also { line = it } != null) {
                if (line.isNullOrEmpty()) break
                if (line!!.startsWith("Location:", true)) {
                    location = line!!.substring(9).trim()
                    break
                }
            }
            socket.close()
            location ?: rawUrl
        } catch (_: Exception) {
            rawUrl
        }
    }

    suspend fun getChannelStreamsJson(channelId: String): String = withContext(Dispatchers.IO) {
        if (channelId.isBlank()) {
            return@withContext JSONObject()
                .put("status", "error")
                .put("message", "معرّف القناة غير صالح.")
                .put("streams", JSONArray())
                .toString()
        }

        lastErrorType = "none"
        lastDiagnostic = ""

        val resp = fetchYacine("channel/$channelId", forceSyncFirst = false)
        val arr = resp?.optJSONArray("data")
        if (arr == null || arr.length() == 0) {
            val type = if (lastErrorType == "none") "empty" else lastErrorType
            return@withContext JSONObject()
                .put("status", "error")
                .put("errorType", type)
                .put("message", userFriendlyMessage(type))
                .put("diagnostic", lastDiagnostic)
                .put("streams", JSONArray())
                .toString()
        }

        val streams = JSONArray()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val rawUrl = s.optString("url").replace("www.elahmad.coo", "www.elahmad.com").trim()
            if (rawUrl.isBlank()) continue

            val headersObj = JSONObject()
            val hIn = s.optJSONObject("headers")
            hIn?.keys()?.forEach { k ->
                val v = hIn.optString(k)
                if (v.isNotBlank()) headersObj.put(k, v)
            }
            val ua = headersObj.optString("User-Agent").ifBlank { DEFAULT_UA }
            val ref = headersObj.optString("Referer").ifBlank { DEFAULT_REFERER }
            headersObj.put("User-Agent", ua)
            headersObj.put("Referer", ref)
            val finalUrl = resolveDirectStreamUrl(rawUrl, ref, ua)
            val pType = ProviderUtils.detectPlaybackType(finalUrl).wire

            streams.put(
                JSONObject()
                    .put("id", "yacine_$i")
                    .put("engine", "yacine")
                    .put("sourceName", "ياسين تيفي")
                    .put("sourceColor", ProviderId.YACINE.badgeColor)
                    .put("name", s.optString("name").ifBlank { "سيرفر بث ${i + 1}" })
                    .put("url", finalUrl)
                    .put("type", pType)
                    .put("isLive", true)
                    .put("referer", ref)
                    .put("userAgent", ua)
                    .put("headers", headersObj)
            )
        }

        JSONObject()
            .put("status", if (streams.length() > 0) "ok" else "error")
            .put("message", if (streams.length() > 0) "" else userFriendlyMessage("empty"))
            .put("streams", streams)
            .toString()
    }

    suspend fun getMatchesScheduleJson(dateOffsetDays: Int = 0): String = withContext(Dispatchers.IO) {
        // Keep clean empty schedule structure without inventing fake matches
        JSONObject()
            .put("status", "ok")
            .put("offset", dateOffsetDays)
            .put("source", "yacine")
            .put("matches", JSONArray())
            .toString()
    }
}

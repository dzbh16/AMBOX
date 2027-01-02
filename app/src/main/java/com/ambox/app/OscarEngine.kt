package com.ambox.app

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.ByteArrayInputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class OscarEngine(context: Context) {

    companion object {
        private const val TAG = "OscarEngine"
        const val NAME = "Oscar TV"
        const val MAIN_URL = "https://brightpebblenorthfield.shop"
        const val PLAY_UA = "TDMuaHLS990"
        const val LIVE_UA = "OSCARTV2021"
        const val DEFAULT_COOKIE = "ot=itpud5t.OUQB-Kb-taxmpyChVBpTjE94NpU"
        private const val ATTESTATION_HASH = "6e2fcda8631eb49ebcba4ca8ef4c597abe84654c7d3e8096db32bdd21ecf763f"
        private const val PKG_NAME = "com.drama.mp4"
        private const val DEFAULT_AUTH_TOKEN = "196886a6e022e0c8fa5f592e441f6cb6ecb166ef0ec997c490fc00b6f24f1351"
        private const val PREFS_NAME = "oscar_engine_prefs"
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val jsonMediaType = "application/json; charset=UTF-8".toMediaType()

    private var authToken: String = DEFAULT_AUTH_TOKEN
    private val deviceId: String = prefs.getString("oscar_device_id", null) ?: run {
        val id = UUID.randomUUID().toString()
        prefs.edit().putString("oscar_device_id", id).apply()
        id
    }

    private var v3PrivateKey: PrivateKey? = null
    private var v3KeyId: String? = null
    private var v3DeviceSecret: String? = null
    private var v3AuthToken: String? = null

    @Volatile
    private var useV3AsPrimary = false

    @Volatile
    private var isV3Initializing = false

    private fun decodeResponseBody(bytes: ByteArray): String {
        if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            return try {
                GZIPInputStream(ByteArrayInputStream(bytes)).bufferedReader(Charsets.UTF_8).use {
                    it.readText()
                }
            } catch (_: Exception) {
                String(bytes, Charsets.UTF_8)
            }
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun xorBytes(data: ByteArray, key: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        for (i in data.indices) {
            out[i] = (data[i].toInt() xor key[i % key.size].toInt()).toByte()
        }
        return out
    }

    private fun sha256Hex(bytes: ByteArray): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun generateSignature(path: String, ts: String, nonce: String): String {
        val part1 = "$ATTESTATION_HASH|$PKG_NAME".toByteArray(Charsets.UTF_8)
        val xor1 = xorBytes(part1, "OscarTV".toByteArray(Charsets.UTF_8))
        val rev1 = xor1.reversedArray()
        val xor2 = xorBytes(rev1, "IronGuard".toByteArray(Charsets.UTF_8))

        var h = MessageDigest.getInstance("SHA-256").digest(xor2)
        h = MessageDigest.getInstance("SHA-256").digest(h)
        h = MessageDigest.getInstance("SHA-256").digest(h)

        val payload = "$path|$ts|$nonce".toByteArray(Charsets.UTF_8)
        val ipad = ByteArray(64) { 0x36 }
        val opad = ByteArray(64) { 0x5c }
        for (i in h.indices) {
            ipad[i] = (h[i].toInt() xor 0x36).toByte()
            opad[i] = (h[i].toInt() xor 0x5c).toByte()
        }

        val inner = MessageDigest.getInstance("SHA-256").digest(ipad + payload)
        val finalHash = MessageDigest.getInstance("SHA-256").digest(opad + inner)
        return finalHash.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        val len = clean.length
        val data = ByteArray(len / 2)
        var i = 0
        while (i + 1 < len) {
            data[i / 2] = ((Character.digit(clean[i], 16) shl 4) +
                    Character.digit(clean[i + 1], 16)).toByte()
            i += 2
        }
        return data
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun imgUrl(path: String?): String {
        if (path.isNullOrBlank() || path == "null") return ""
        return when {
            path.startsWith("http://") || path.startsWith("https://") -> path
            path.startsWith("//") -> "https:$path"
            path.startsWith("/") -> "$MAIN_URL$path"
            else -> "$MAIN_URL/$path"
        }
    }

    private fun pickPoster(vararg candidates: String?): String {
        for (c in candidates) {
            val url = imgUrl(c)
            if (url.isNotBlank()) return url
        }
        return ""
    }

    private fun JSONObject.optStringClean(key: String): String {
        if (!has(key) || isNull(key)) return ""
        val v = optString(key, "").trim()
        return if (v == "null") "" else v
    }

    private fun JSONObject.optDoubleSafe(key: String): Double {
        if (!has(key) || isNull(key)) return 0.0
        return optString(key, "0").toDoubleOrNull() ?: 0.0
    }

    private fun JSONObject.optIntSafe(key: String): Int {
        if (!has(key) || isNull(key)) return 0
        return optString(key, "0").toIntOrNull() ?: optInt(key, 0)
    }

    private fun stripHtml(raw: String): String {
        if (raw.isBlank()) return ""
        return try {
            Jsoup.parse(raw).text().trim()
        } catch (_: Exception) {
            raw.trim()
        }
    }

    private fun httpGetBytes(url: String, headers: Map<String, String>): ByteArray {
        val builder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> builder.header(k, v) }
        httpClient.newCall(builder.build()).execute().use { resp ->
            return resp.body?.bytes() ?: ByteArray(0)
        }
    }

    private fun httpPostBytes(url: String, headers: Map<String, String>, body: String): ByteArray {
        val builder = Request.Builder()
            .url(url)
            .post(body.toRequestBody(jsonMediaType))
        headers.forEach { (k, v) -> builder.header(k, v) }
        httpClient.newCall(builder.build()).execute().use { resp ->
            return resp.body?.bytes() ?: ByteArray(0)
        }
    }

    private suspend fun ensureV3Initialized() = withContext(Dispatchers.IO) {
        if (v3KeyId != null && v3DeviceSecret != null && v3PrivateKey != null) return@withContext
        if (isV3Initializing) {
            var waitCount = 0
            while (isV3Initializing && waitCount < 30) {
                delay(150)
                waitCount++
            }
            if (v3KeyId != null && v3DeviceSecret != null && v3PrivateKey != null) return@withContext
        }
        isV3Initializing = true
        try {
            // Step 1: Optional anonymous auth token
            try {
                val anonPath = "/api/auth/anonymous.php"
                val tsA = (System.currentTimeMillis() / 1000).toString()
                val nonceA = UUID.randomUUID().toString().replace("-", "").take(8)
                val anonBody = JSONObject()
                    .put("device_id", deviceId)
                    .put("platform", "phone")
                    .put("app_version", "1.1.7")
                    .toString()
                val headersA = mapOf(
                    "x-device-id" to deviceId,
                    "x-iron-sig" to generateSignature(anonPath, tsA, nonceA),
                    "x-iron-ts" to tsA,
                    "x-iron-nonce" to nonceA,
                    "content-type" to "application/json; charset=UTF-8",
                    "user-agent" to "okhttp/4.12.0"
                )
                val anonResp = decodeResponseBody(httpPostBytes("$MAIN_URL$anonPath", headersA, anonBody))
                val anonJson = JSONObject(anonResp)
                val newToken = anonJson.optJSONObject("data")?.optStringClean("token")
                if (!newToken.isNullOrBlank()) {
                    authToken = newToken
                }
            } catch (e: Exception) {
                Log.w(TAG, "Anonymous auth skipped: ${e.message}")
            }

            // Step 2: Generate EC secp256r1 keypair
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"))
            val keyPair = kpg.generateKeyPair()
            v3PrivateKey = keyPair.private

            val b64Pub = Base64.encodeToString(keyPair.public.encoded, Base64.NO_WRAP)
            val formattedPubKey = "-----BEGIN PUBLIC KEY-----\n" +
                    b64Pub.chunked(64).joinToString("\n") +
                    "\n-----END PUBLIC KEY-----\n"

            // Step 3: Challenge
            val challengePath = "/api/v3/devices/challenge.php"
            val ts1 = (System.currentTimeMillis() / 1000).toString()
            val nonce1 = UUID.randomUUID().toString().replace("-", "").take(8)
            val headers1 = mapOf(
                "authorization" to "Bearer $authToken",
                "x-device-id" to deviceId,
                "x-iron-sig" to generateSignature(challengePath, ts1, nonce1),
                "x-iron-ts" to ts1,
                "x-iron-nonce" to nonce1,
                "content-type" to "application/json; charset=UTF-8",
                "user-agent" to "okhttp/4.12.0"
            )
            val chalBody = JSONObject().put("device_id", deviceId).toString()
            val chalResp = decodeResponseBody(httpPostBytes("$MAIN_URL$challengePath", headers1, chalBody))
            val challenge = JSONObject(chalResp).optStringClean("challenge")
            if (challenge.isBlank()) {
                throw IllegalStateException("Failed to obtain V3 challenge")
            }

            // Step 4: Register
            val registerPath = "/api/v3/devices/register.php"
            val ts2 = (System.currentTimeMillis() / 1000).toString()
            val nonce2 = UUID.randomUUID().toString().replace("-", "").take(8)
            val attestJson = JSONObject()
                .put("file", ATTESTATION_HASH)
                .put("raw", ATTESTATION_HASH)
                .put("pm", ATTESTATION_HASH)
                .put("hook", 0)
                .put("acf", "ok")
                .toString()
            val regBody = JSONObject()
                .put("app_version", "1.1.7")
                .put("attest", attestJson)
                .put("attest_chain", JSONArray())
                .put("challenge", challenge)
                .put("device_id", deviceId)
                .put("platform", "android")
                .put("public_key", formattedPubKey)
                .toString()
            val headers2 = mapOf(
                "authorization" to "Bearer $authToken",
                "x-device-id" to deviceId,
                "x-iron-sig" to generateSignature(registerPath, ts2, nonce2),
                "x-iron-ts" to ts2,
                "x-iron-nonce" to nonce2,
                "content-type" to "application/json; charset=UTF-8",
                "user-agent" to "okhttp/4.12.0"
            )
            val regResp = decodeResponseBody(httpPostBytes("$MAIN_URL$registerPath", headers2, regBody))
            val regJson = JSONObject(regResp)
            v3KeyId = regJson.optStringClean("key_id").ifBlank { null }
            v3DeviceSecret = regJson.optStringClean("device_secret").ifBlank { null }
            v3AuthToken = regJson.optStringClean("hot_token")
                .ifBlank { regJson.optStringClean("token") }
                .ifBlank { regJson.optStringClean("access_token") }
                .ifBlank { authToken }
            Log.d(TAG, "V3 Auth initialized: keyId=${v3KeyId?.take(10)}")
        } catch (e: Exception) {
            Log.e(TAG, "V3 Auth initialization failed: ${e.message}")
        } finally {
            isV3Initializing = false
        }
    }

    private fun decryptV3Response(encryptedJson: String, ts: String, nonce: String, keyId: String): String {
        val secret = v3DeviceSecret ?: return encryptedJson
        val json = JSONObject(encryptedJson)
        val ivB64 = json.optStringClean("iv")
        val tagB64 = json.optStringClean("tag")
        val aadB64 = json.optStringClean("aad")
        val ctB64 = json.optStringClean("ciphertext")
        if (ivB64.isBlank() || ctB64.isBlank()) return encryptedJson

        val hMsg = "oscar-resp-v1|$keyId|$nonce|$ts"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hexToBytes(secret), "HmacSHA256"))
        val aesKey = mac.doFinal(hMsg.toByteArray(Charsets.UTF_8))

        val iv = Base64.decode(ivB64, Base64.NO_WRAP)
        val tag = Base64.decode(tagB64, Base64.NO_WRAP)
        val aad = Base64.decode(aadB64, Base64.NO_WRAP)
        val ciphertext = Base64.decode(ctB64, Base64.NO_WRAP)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        val decrypted = cipher.doFinal(ciphertext + tag)
        return String(decrypted, Charsets.UTF_8)
    }

    private suspend fun appGetV1(path: String, queryParams: Map<String, String>? = null): String =
        withContext(Dispatchers.IO) {
            val ts = (System.currentTimeMillis() / 1000).toString()
            val nonce = UUID.randomUUID().toString().replace("-", "").take(8)
            val basePath = path.substringBefore("?")
            val signPath = if (basePath.startsWith("/")) basePath else "/$basePath"
            val sig = generateSignature(signPath, ts, nonce)

            val existingQuery = path.substringAfter("?", "").takeIf { it.isNotBlank() }
            val queryParts = mutableListOf<String>()
            existingQuery?.let { queryParts.add(it) }
            queryParams?.forEach { (k, v) -> queryParts.add("${enc(k)}=${enc(v)}") }
            val queryString = if (queryParts.isEmpty()) "" else "?" + queryParts.joinToString("&")
            val url = if (path.startsWith("http")) path else "$MAIN_URL$signPath$queryString"

            val headers = mapOf(
                "authorization" to "Bearer $authToken",
                "x-device-id" to deviceId,
                "x-iron-sig" to sig,
                "x-iron-ts" to ts,
                "x-iron-nonce" to nonce,
                "user-agent" to "okhttp/4.12.0",
                "accept-encoding" to "gzip"
            )
            decodeResponseBody(httpGetBytes(url, headers))
        }

    private suspend fun appGetV3(path: String, queryParams: Map<String, String>? = null): String =
        withContext(Dispatchers.IO) {
            ensureV3Initialized()
            val pk = v3PrivateKey ?: return@withContext appGetV1(path.replace("/api/v3/", "/api/"), queryParams)
            val keyId = v3KeyId ?: return@withContext appGetV1(path.replace("/api/v3/", "/api/"), queryParams)

            val basePath = path.substringBefore("?")
            val signPath = if (basePath.startsWith("/")) basePath else "/$basePath"
            val existingQuery = path.substringAfter("?", "").takeIf { it.isNotBlank() }

            val rawParts = mutableListOf<String>()
            val encParts = mutableListOf<String>()
            existingQuery?.let {
                rawParts.add(it)
                encParts.add(it)
            }
            queryParams?.forEach { (k, v) ->
                rawParts.add("$k=$v")
                encParts.add("${enc(k)}=${enc(v)}")
            }
            val rawQuery = rawParts.joinToString("&")
            val encQuery = encParts.joinToString("&")

            val ts = (System.currentTimeMillis() / 1000).toString()
            val nonceBytes = ByteArray(32)
            SecureRandom().nextBytes(nonceBytes)
            val nonce = Base64.encodeToString(
                nonceBytes,
                Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
            )

            val queryHash = sha256Hex(rawQuery.toByteArray(Charsets.UTF_8))
            val bodyHash = sha256Hex(ByteArray(0))
            val messageToSign = "GET\n$signPath\n$queryHash\n$ts\n$nonce\n$bodyHash"

            val sigInstance = Signature.getInstance("SHA256withECDSA")
            sigInstance.initSign(pk)
            sigInstance.update(messageToSign.toByteArray(Charsets.UTF_8))
            val v3Sig = "ecdsa=" + Base64.encodeToString(sigInstance.sign(), Base64.NO_WRAP)

            val nonceIron = UUID.randomUUID().toString().replace("-", "").take(8)
            val ironSig = generateSignature(signPath, ts, nonceIron)

            val headers = mapOf(
                "authorization" to "Bearer $authToken",
                "x-device-id" to deviceId,
                "x-key-id" to keyId,
                "x-sig-v3" to v3Sig,
                "x-v3-ts" to ts,
                "x-v3-nonce" to nonce,
                "x-encrypt-response" to "1",
                "x-iron-sig" to ironSig,
                "x-iron-ts" to ts,
                "x-iron-nonce" to nonceIron,
                "user-agent" to "okhttp/4.12.0",
                "accept-encoding" to "gzip"
            )

            val url = if (path.startsWith("http")) path
            else "$MAIN_URL$signPath" + (if (encQuery.isNotBlank()) "?$encQuery" else "")

            val res = decodeResponseBody(httpGetBytes(url, headers))
            if (res.contains("\"ciphertext\"") && res.contains("\"iv\"")) {
                decryptV3Response(res, ts, nonce, keyId)
            } else {
                res
            }
        }

    private suspend fun appPostV3(path: String, rawJsonBody: String): String =
        withContext(Dispatchers.IO) {
            ensureV3Initialized()
            val pk = v3PrivateKey ?: return@withContext ""
            val keyId = v3KeyId ?: return@withContext ""

            val signPath = if (path.startsWith("/")) path else "/$path"
            val ts = (System.currentTimeMillis() / 1000).toString()
            val nonceBytes = ByteArray(32)
            SecureRandom().nextBytes(nonceBytes)
            val nonce = Base64.encodeToString(
                nonceBytes,
                Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
            )

            val bodyBytes = rawJsonBody.toByteArray(Charsets.UTF_8)
            val queryHash = sha256Hex(ByteArray(0))
            val bodyHash = sha256Hex(bodyBytes)
            val messageToSign = "POST\n$signPath\n$queryHash\n$ts\n$nonce\n$bodyHash"

            val sigInstance = Signature.getInstance("SHA256withECDSA")
            sigInstance.initSign(pk)
            sigInstance.update(messageToSign.toByteArray(Charsets.UTF_8))
            val v3Sig = "ecdsa=" + Base64.encodeToString(sigInstance.sign(), Base64.NO_WRAP)

            val nonceIron = UUID.randomUUID().toString().replace("-", "").take(8)
            val ironSig = generateSignature(signPath, ts, nonceIron)

            val headers = mapOf(
                "authorization" to "Bearer $authToken",
                "x-device-id" to deviceId,
                "x-key-id" to keyId,
                "x-sig-v3" to v3Sig,
                "x-v3-ts" to ts,
                "x-v3-nonce" to nonce,
                "x-encrypt-response" to "1",
                "x-iron-sig" to ironSig,
                "x-iron-ts" to ts,
                "x-iron-nonce" to nonceIron,
                "content-type" to "application/json; charset=UTF-8",
                "user-agent" to "okhttp/4.12.0",
                "accept-encoding" to "gzip"
            )

            val res = decodeResponseBody(httpPostBytes("$MAIN_URL$signPath", headers, rawJsonBody))
            if (res.contains("\"ciphertext\"") && res.contains("\"iv\"")) {
                decryptV3Response(res, ts, nonce, keyId)
            } else {
                res
            }
        }

    private suspend fun appGetSmart(
        path: String,
        queryParams: Map<String, String>? = null,
        allowSwitch: Boolean = true
    ): String {
        val v1Path = path.replace("/api/v3/", "/api/")
        val hasV3 = path.contains("movies/show.php") ||
                path.contains("episodes/show.php") ||
                path.contains("anime/show.php") ||
                path.contains("anime/episodes/show.php") ||
                path.contains("channels/show.php") ||
                path.contains("matches/show.php") ||
                path.contains("wrestling/show.php") ||
                path.contains("resolve.php")

        if (!hasV3) return appGetV1(v1Path, queryParams)

        val v3Path = if (path.contains("/api/v3/")) path else path.replace("/api/", "/api/v3/")
        if (useV3AsPrimary) {
            return try {
                val res = appGetV3(v3Path, queryParams)
                if ((res.contains("\"status\":\"error\"") || res.contains("\"message\":\"Forbidden\"")) && allowSwitch) {
                    appGetV1(v1Path, queryParams)
                } else res
            } catch (_: Exception) {
                if (allowSwitch) appGetV1(v1Path, queryParams) else ""
            }
        }
        return try {
            val res = appGetV1(v1Path, queryParams)
            if ((res.contains("\"status\":\"error\"") || res.contains("\"message\":\"Forbidden\"")) && allowSwitch) {
                useV3AsPrimary = true
                appGetV3(v3Path, queryParams)
            } else res
        } catch (_: Exception) {
            if (allowSwitch) {
                useV3AsPrimary = true
                appGetV3(v3Path, queryParams)
            } else ""
        }
    }

    private suspend fun appGetUrlSmart(fullUrl: String, forceV3: Boolean = false): String {
        if (!fullUrl.startsWith(MAIN_URL)) {
            return withContext(Dispatchers.IO) {
                decodeResponseBody(httpGetBytes(fullUrl, mapOf("User-Agent" to "okhttp/4.12.0")))
            }
        }
        val rel = fullUrl.removePrefix(MAIN_URL)
        val path = rel.substringBefore("?")
        val queryPart = rel.substringAfter("?", "").takeIf { it.isNotBlank() }
        val params = queryPart?.split("&")
            ?.filter { it.isNotBlank() }
            ?.associate {
                it.substringBefore("=") to URLDecoder.decode(it.substringAfter("=", ""), "UTF-8")
            }
        return if (forceV3) {
            appGetV3(if (path.contains("/api/v3/")) path else path.replace("/api/", "/api/v3/"), params)
        } else {
            appGetSmart(path, params)
        }
    }

    // ==================== Settings ====================

    fun getSettingsJson(): String {
        val obj = JSONObject()
            .put("oscar_dynamic_home", prefs.getBoolean("oscar_dynamic_home", true))
            .put("oscar_tab_matches", prefs.getBoolean("oscar_tab_matches", true))
            .put("oscar_tab_channels", prefs.getBoolean("oscar_tab_channels", true))
            .put("oscar_tab_movies", prefs.getBoolean("oscar_tab_movies", true))
            .put("oscar_tab_series", prefs.getBoolean("oscar_tab_series", true))
            .put("oscar_tab_anime", prefs.getBoolean("oscar_tab_anime", true))
            .put("oscar_tab_wrestling", prefs.getBoolean("oscar_tab_wrestling", true))
            .put("main_url", MAIN_URL)
            .put("provider_name", NAME)
        return obj.toString()
    }

    fun setSetting(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    // ==================== Mapping Helpers ====================

    private fun mapCard(
        id: String,
        title: String,
        poster: String,
        backdrop: String,
        url: String,
        type: String,
        rating: Double = 0.0,
        year: String = "",
        overview: String = "",
        isLive: Boolean = false,
        badge: String = ""
    ): JSONObject {
        return JSONObject()
            .put("id", id)
            .put("title", title)
            .put("poster", poster)
            .put("backdrop", backdrop.ifBlank { poster })
            .put("url", url)
            .put("type", type)
            .put("rating", rating)
            .put("year", year)
            .put("overview", overview)
            .put("isLive", isLive)
            .put("badge", badge)
    }

    private fun parseGenericMediaItem(item: JSONObject, forcedType: String): JSONObject? {
        if (item.optStringClean("item_type") == "content_list") return null
        val id = item.optStringClean("item_id").ifBlank { item.optStringClean("id") }
        if (id.isBlank()) return null

        val itemTypeRaw = item.optStringClean("item_type").lowercase()
        val hasEpNum = item.has("episode_number") && !item.isNull("episode_number") && item.optStringClean("episode_number").isNotBlank()
        val isEpisode = forcedType == "episode" || hasEpNum
        val isWrestling = forcedType == "wrestling" || itemTypeRaw == "wrestling"
        val isChannel = forcedType == "channel" || itemTypeRaw == "channel"

        val poster = pickPoster(
            item.optStringClean("logo"),
            item.optStringClean("poster"),
            item.optStringClean("series_poster"),
            item.optStringClean("thumbnail"),
            item.optStringClean("cover"),
            item.optStringClean("banner"),
            item.optStringClean("series_banner")
        )
        val backdrop = pickPoster(
            item.optStringClean("banner"),
            item.optStringClean("series_banner"),
            item.optStringClean("bg_image"),
            item.optStringClean("cover"),
            item.optStringClean("thumbnail"),
            item.optStringClean("poster")
        )
        val rating = item.optDoubleSafe("rating")
        val year = item.optStringClean("release_year")

        if (isChannel) {
            val chName = item.optStringClean("name")
                .ifBlank { item.optStringClean("title_ar") }
                .ifBlank { "قناة مباشرة" }
            return mapCard(
                id = id,
                title = chName,
                poster = poster,
                backdrop = backdrop,
                url = "$MAIN_URL/api/channels/show.php?id=$id",
                type = "channel",
                rating = rating,
                year = year,
                isLive = true,
                badge = "مباشر"
            )
        }

        if (isEpisode) {
            val epNum = item.optStringClean("episode_number").ifBlank { "1" }
            val sNum = item.optStringClean("season_number")
            val sTitle = item.optStringClean("series_title")
                .ifBlank { item.optStringClean("title_ar") }
                .ifBlank { "حلقة" }
            val epTitle = if (sNum.isNotBlank()) "$sTitle - م$sNum ح$epNum" else "$sTitle - ح$epNum"
            val epUrl = if (itemTypeRaw.contains("anime")) {
                "$MAIN_URL/api/v3/anime/episodes/show.php?id=$id"
            } else {
                "$MAIN_URL/api/episodes/show.php?id=$id"
            }
            return mapCard(
                id = id,
                title = epTitle,
                poster = poster,
                backdrop = backdrop,
                url = epUrl,
                type = "episode",
                rating = rating,
                year = year,
                badge = "ح$epNum"
            )
        }

        if (isWrestling) {
            val title = item.optStringClean("title_ar")
                .ifBlank { item.optStringClean("title_en") }
                .ifBlank { "عرض مصارعة" }
            return mapCard(
                id = id,
                title = title,
                poster = poster,
                backdrop = backdrop,
                url = "$MAIN_URL/api/wrestling/show.php?id=$id",
                type = "wrestling",
                rating = rating,
                year = year,
                badge = "مصارعة"
            )
        }

        val finalType = when {
            forcedType == "movie" || itemTypeRaw == "movie" -> "movie"
            forcedType == "anime" || itemTypeRaw == "anime" || itemTypeRaw == "anime_movie" -> "anime"
            else -> "series"
        }
        val title = item.optStringClean("title_ar")
            .ifBlank { item.optStringClean("title_en") }
            .ifBlank { item.optStringClean("series_title") }
            .ifBlank { item.optStringClean("name") }
            .ifBlank { "بدون عنوان" }
        val detailUrl = when (finalType) {
            "movie" -> "$MAIN_URL/api/movies/show.php?id=$id"
            "anime" -> "$MAIN_URL/api/anime/show.php?id=$id"
            else -> "$MAIN_URL/api/series/show.php?id=$id"
        }
        val badge = when (finalType) {
            "movie" -> "فيلم"
            "anime" -> "أنمي"
            else -> "مسلسل"
        }

        return mapCard(
            id = id,
            title = title,
            poster = poster,
            backdrop = backdrop,
            url = detailUrl,
            type = finalType,
            rating = rating,
            year = year,
            badge = badge
        )
    }

    // ==================== Public API Methods ====================

    suspend fun getMatchesJson(): String {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val resp = try {
            appGetSmart("/api/matches/", mapOf("date" to today))
        } catch (e: Exception) {
            return JSONObject().put("status", "error").put("message", e.message ?: "error").put("items", JSONArray()).toString()
        }
        val liveStatuses = setOf("1H", "2H", "HT", "ET", "P", "LIVE", "BT")
        val liveArr = JSONArray()
        val upcomingArr = JSONArray()

        try {
            val root = JSONObject(resp)
            val leagues = root.optJSONObject("data")?.optJSONArray("leagues") ?: JSONArray()
            for (i in 0 until leagues.length()) {
                val league = leagues.optJSONObject(i) ?: continue
                val leagueName = league.optStringClean("league_name")
                val leagueLogo = league.optStringClean("league_logo")
                val matches = league.optJSONArray("matches") ?: continue
                for (j in 0 until matches.length()) {
                    val m = matches.optJSONObject(j) ?: continue
                    val id = m.optStringClean("id")
                    if (id.isBlank()) continue
                    val status = m.optStringClean("status").uppercase()
                    val homeObj = m.optJSONObject("home_team")
                    val awayObj = m.optJSONObject("away_team")
                    val home = homeObj?.optStringClean("name").orEmpty().ifBlank { "فريق 1" }
                    val away = awayObj?.optStringClean("name").orEmpty().ifBlank { "فريق 2" }
                    val poster = pickPoster(homeObj?.optStringClean("logo"), leagueLogo)
                    val channels = m.optJSONArray("channels")

                    if (status in liveStatuses) {
                        val scoreStr = "${m.optIntSafe("home_goals")}-${m.optIntSafe("away_goals")}"
                        liveArr.put(
                            mapCard(
                                id = id,
                                title = "مباشر: $home ($scoreStr) $away",
                                poster = poster,
                                backdrop = poster,
                                url = "$MAIN_URL/api/matches/show.php?id=$id",
                                type = "match",
                                overview = leagueName,
                                isLive = true,
                                badge = "مباشر $scoreStr"
                            )
                        )
                    } else if (status == "NS" && channels != null && channels.length() > 0) {
                        val timeStr = m.optStringClean("match_time")
                        upcomingArr.put(
                            mapCard(
                                id = id,
                                title = "$home 🆚 $away",
                                poster = poster,
                                backdrop = poster,
                                url = "$MAIN_URL/api/matches/show.php?id=$id",
                                type = "match",
                                overview = "$leagueName • $timeStr",
                                isLive = false,
                                badge = timeStr.ifBlank { "اليوم" }
                            )
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing matches: ${e.message}")
        }

        val finalItems = if (liveArr.length() > 0) liveArr else upcomingArr
        val title = if (liveArr.length() > 0) "مباريات مباشرة الآن" else "مباريات اليوم القادمة"
        return JSONObject()
            .put("status", "ok")
            .put("title", title)
            .put("items", finalItems)
            .put("hasNext", false)
            .toString()
    }

    suspend fun getCategoryJson(category: String, page: Int = 1): String {
        val safePage = if (page < 1) 1 else page
        if (category == "matches") {
            return if (safePage > 1) {
                JSONObject().put("status", "ok").put("title", "المباريات").put("items", JSONArray()).put("hasNext", false).toString()
            } else getMatchesJson()
        }

        val (endpoint, limit, title, forcedType) = when (category) {
            "channels" -> Quad("/api/channels/", 30, "القنوات المباشرة", "channel")
            "movies" -> Quad("/api/movies/", 20, "الأفلام", "movie")
            "series" -> Quad("/api/series/", 20, "المسلسلات", "series")
            "anime" -> Quad("/api/anime/", 20, "الأنمي", "anime")
            "wrestling" -> Quad("/api/wrestling/", 20, "المصارعة", "wrestling")
            "episodes" -> Quad("/api/episodes/", 20, "أحدث الحلقات", "episode")
            else -> Quad("/api/movies/", 20, "الأفلام", "movie")
        }

        val resp = try {
            appGetSmart("$endpoint?page=$safePage&limit=$limit")
        } catch (e: Exception) {
            return JSONObject().put("status", "error").put("message", e.message ?: "error").put("items", JSONArray()).toString()
        }

        val items = JSONArray()
        var hasNext = false
        try {
            val root = JSONObject(resp)
            val data = root.optJSONArray("data") ?: JSONArray()
            for (i in 0 until data.length()) {
                val obj = data.optJSONObject(i) ?: continue
                parseGenericMediaItem(obj, forcedType)?.let { items.put(it) }
            }
            val totalPages = root.optJSONObject("pagination")?.optInt("total_pages", 0) ?: 0
            hasNext = if (totalPages > 0) safePage < totalPages else data.length() >= limit
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing category $category: ${e.message}")
        }

        return JSONObject()
            .put("status", "ok")
            .put("category", category)
            .put("title", title)
            .put("page", safePage)
            .put("hasNext", hasNext)
            .put("items", items)
            .toString()
    }

    suspend fun getHomeDataJson(): String = coroutineScope {
        val sectionsArr = JSONArray()
        val heroArr = JSONArray()

        val dynamicHomeDef = async {
            if (!prefs.getBoolean("oscar_dynamic_home", true)) return@async JSONArray()
            val arr = JSONArray()
            try {
                val resp = appGetSmart("/api/v2/home.php", mapOf("app_version" to "19"))
                val root = JSONObject(resp)
                val secs = root.optJSONObject("data")?.optJSONArray("sections") ?: JSONArray()
                for (i in 0 until secs.length()) {
                    val sec = secs.optJSONObject(i) ?: continue
                    val secType = sec.optStringClean("section_type")
                    if (secType == "today_matches" || secType == "promo_banner_section" || secType == "promo_cards_row") {
                        continue
                    }
                    val secTitle = sec.optStringClean("title_ar").ifBlank { sec.optStringClean("title_en") }
                    if (secTitle.isBlank()) continue
                    val secItemsRaw = sec.optJSONArray("items") ?: continue
                    val secItems = JSONArray()
                    val forcedType = when {
                        secType == "latest_episodes" -> "episode"
                        secType.contains("movies") -> "movie"
                        secType.contains("wrestling") -> "wrestling"
                        secType.contains("anime") -> "anime"
                        else -> "series"
                    }
                    for (j in 0 until secItemsRaw.length()) {
                        val itObj = secItemsRaw.optJSONObject(j) ?: continue
                        parseGenericMediaItem(itObj, forcedType)?.let { secItems.put(it) }
                    }
                    if (secItems.length() > 0) {
                        val catKey = when {
                            secType == "latest_episodes" -> "episodes"
                            secType.contains("movies") -> "movies"
                            secType.contains("wrestling") -> "wrestling"
                            secType.contains("anime") -> "anime"
                            else -> "series"
                        }
                        arr.put(
                            JSONObject()
                                .put("title", secTitle)
                                .put("type", secType)
                                .put("category", catKey)
                                .put("horizontal", secType == "latest_episodes" || secType.contains("spotlight"))
                                .put("items", secItems)
                        )
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Dynamic home failed: ${e.message}")
            }
            arr
        }

        val matchesDef = async {
            if (!prefs.getBoolean("oscar_tab_matches", true)) null
            else try { JSONObject(getMatchesJson()) } catch (_: Exception) { null }
        }
        val channelsDef = async {
            if (!prefs.getBoolean("oscar_tab_channels", true)) null
            else try { JSONObject(getCategoryJson("channels", 1)) } catch (_: Exception) { null }
        }
        val moviesDef = async {
            if (!prefs.getBoolean("oscar_tab_movies", true)) null
            else try { JSONObject(getCategoryJson("movies", 1)) } catch (_: Exception) { null }
        }
        val seriesDef = async {
            if (!prefs.getBoolean("oscar_tab_series", true)) null
            else try { JSONObject(getCategoryJson("series", 1)) } catch (_: Exception) { null }
        }
        val animeDef = async {
            if (!prefs.getBoolean("oscar_tab_anime", true)) null
            else try { JSONObject(getCategoryJson("anime", 1)) } catch (_: Exception) { null }
        }
        val wrestlingDef = async {
            if (!prefs.getBoolean("oscar_tab_wrestling", true)) null
            else try { JSONObject(getCategoryJson("wrestling", 1)) } catch (_: Exception) { null }
        }

        val dynamicSections = dynamicHomeDef.await()
        val matchesObj = matchesDef.await()
        val channelsObj = channelsDef.await()
        val moviesObj = moviesDef.await()
        val seriesObj = seriesDef.await()
        val animeObj = animeDef.await()
        val wrestlingObj = wrestlingDef.await()

        // Populate hero from dynamic sections or movies/series
        fun addHeroFrom(arr: JSONArray?, maxAdd: Int) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                if (heroArr.length() >= 8) return
                if (i >= maxAdd) break
                val item = arr.optJSONObject(i) ?: continue
                if (item.optStringClean("poster").isNotBlank() && item.optStringClean("type") != "channel") {
                    heroArr.put(item)
                }
            }
        }

        for (i in 0 until dynamicSections.length()) {
            val sec = dynamicSections.optJSONObject(i) ?: continue
            val secItems = sec.optJSONArray("items")
            if (heroArr.length() < 5 && sec.optStringClean("category") in setOf("movies", "series", "anime")) {
                addHeroFrom(secItems, 4)
            }
        }
        addHeroFrom(moviesObj?.optJSONArray("items"), 4)
        addHeroFrom(seriesObj?.optJSONArray("items"), 3)

        // Matches first if available
        matchesObj?.optJSONArray("items")?.takeIf { it.length() > 0 }?.let {
            sectionsArr.put(
                JSONObject()
                    .put("title", matchesObj.optStringClean("title").ifBlank { "مباريات اليوم" })
                    .put("category", "matches")
                    .put("horizontal", true)
                    .put("items", it)
            )
        }

        // Dynamic sections from Oscar v2 home
        for (i in 0 until dynamicSections.length()) {
            sectionsArr.put(dynamicSections.optJSONObject(i))
        }

        // Standard tabs
        fun appendCat(obj: JSONObject?, category: String, defaultTitle: String, horizontal: Boolean = false) {
            val items = obj?.optJSONArray("items") ?: return
            if (items.length() == 0) return
            sectionsArr.put(
                JSONObject()
                    .put("title", obj.optStringClean("title").ifBlank { defaultTitle })
                    .put("category", category)
                    .put("horizontal", horizontal)
                    .put("items", items)
            )
        }

        appendCat(moviesObj, "movies", "الأفلام")
        appendCat(seriesObj, "series", "المسلسلات")
        appendCat(animeObj, "anime", "الأنمي")
        appendCat(wrestlingObj, "wrestling", "المصارعة")
        appendCat(channelsObj, "channels", "القنوات المباشرة", horizontal = true)

        JSONObject()
            .put("status", "ok")
            .put("hero", heroArr)
            .put("sections", sectionsArr)
            .put("provider", NAME)
            .put("mainUrl", MAIN_URL)
            .toString()
    }

    suspend fun searchJson(query: String, page: Int = 1): String = coroutineScope {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) {
            return@coroutineScope JSONObject()
                .put("status", "ok")
                .put("items", JSONArray())
                .put("hasNext", false)
                .toString()
        }

        val sections = listOf(
            Triple("/api/movies/", "movie", "movies"),
            Triple("/api/series/", "series", "series"),
            Triple("/api/anime/", "anime", "anime"),
            Triple("/api/wrestling/", "wrestling", "wrestling"),
            Triple("/api/channels/", "channel", "channels")
        )

        val deferreds = sections.map { (path, forcedType, _) ->
            async {
                val items = mutableListOf<JSONObject>()
                var hasMore = false
                try {
                    val resp = appGetSmart(
                        path,
                        mapOf("search" to cleanQuery, "page" to page.toString(), "limit" to "20")
                    )
                    val root = JSONObject(resp)
                    val data = root.optJSONArray("data") ?: JSONArray()
                    for (i in 0 until data.length()) {
                        val obj = data.optJSONObject(i) ?: continue
                        parseGenericMediaItem(obj, forcedType)?.let { items.add(it) }
                    }
                    val totalPages = root.optJSONObject("pagination")?.optInt("total_pages", 0) ?: 0
                    hasMore = if (totalPages > 0) page < totalPages else data.length() >= 20
                } catch (e: Exception) {
                    Log.w(TAG, "Search failed for $path: ${e.message}")
                }
                Pair(items, hasMore)
            }
        }

        val allItems = JSONArray()
        var anyHasMore = false
        deferreds.awaitAll().forEach { (list, more) ->
            list.forEach { allItems.put(it) }
            if (more) anyHasMore = true
        }

        JSONObject()
            .put("status", "ok")
            .put("query", cleanQuery)
            .put("page", page)
            .put("hasNext", anyHasMore)
            .put("items", allItems)
            .toString()
    }

    suspend fun getDetailsJson(url: String): String {
        return try {
            when {
                url.contains("/channels/show.php") -> loadChannelDetails(url)
                url.contains("/matches/show.php") -> loadMatchDetails(url)
                url.contains("/wrestling/show.php") -> loadWrestlingDetails(url)
                url.contains("/episodes/show.php") -> loadEpisodeDetails(url)
                else -> loadMovieOrSeriesDetails(url)
            }
        } catch (e: Exception) {
            Log.e(TAG, "getDetailsJson failed for $url: ${e.message}")
            JSONObject()
                .put("status", "error")
                .put("message", e.message ?: "تعذر تحميل التفاصيل")
                .toString()
        }
    }

    private suspend fun loadChannelDetails(url: String): String {
        val resp = appGetUrlSmart(url)
        val ch = JSONObject(resp).optJSONObject("data")
            ?: return JSONObject().put("status", "error").put("message", "Invalid Channel Data").toString()
        val poster = pickPoster(ch.optStringClean("logo"), ch.optStringClean("cover"))
        return JSONObject()
            .put("status", "ok")
            .put("id", ch.optStringClean("id"))
            .put("url", url)
            .put("type", "channel")
            .put("isPlayable", true)
            .put("isLive", true)
            .put("title", ch.optStringClean("name").ifBlank { "قناة مباشرة" })
            .put("poster", poster)
            .put("backdrop", poster)
            .put("overview", ch.optStringClean("frequency").ifBlank { "بث تلفزيوني مباشر عبر سيرفرات أوسكار." })
            .put("rating", 0.0)
            .put("year", "مباشر")
            .put("tags", JSONArray().put("بث مباشر"))
            .put("cast", JSONArray())
            .put("seasons", JSONArray())
            .toString()
    }

    private suspend fun loadMatchDetails(url: String): String {
        val resp = appGetUrlSmart(url)
        val m = JSONObject(resp).optJSONObject("data")
            ?: return JSONObject().put("status", "error").put("message", "Invalid Match Data").toString()
        val home = m.optJSONObject("home_team")
        val away = m.optJSONObject("away_team")
        val league = m.optJSONObject("league")
        val title = "${home?.optStringClean("name").orEmpty().ifBlank { "فريق 1" }} 🆚 ${away?.optStringClean("name").orEmpty().ifBlank { "فريق 2" }}"
        val poster = pickPoster(home?.optStringClean("logo"), league?.optStringClean("logo"))
        return JSONObject()
            .put("status", "ok")
            .put("id", m.optStringClean("id"))
            .put("url", url)
            .put("type", "match")
            .put("isPlayable", true)
            .put("isLive", true)
            .put("title", title)
            .put("poster", poster)
            .put("backdrop", poster)
            .put("overview", "${league?.optStringClean("name").orEmpty()} | ${m.optStringClean("match_time")}")
            .put("rating", 0.0)
            .put("year", m.optStringClean("match_time").ifBlank { "اليوم" })
            .put("tags", JSONArray().put("مباراة").put(league?.optStringClean("name").orEmpty()).put(m.optStringClean("match_time")))
            .put("cast", JSONArray())
            .put("seasons", JSONArray())
            .toString()
    }

    private suspend fun loadWrestlingDetails(url: String): String {
        val resp = appGetUrlSmart(url)
        val data = JSONObject(resp).optJSONObject("data")
            ?: return JSONObject().put("status", "error").put("message", "Invalid Wrestling Data").toString()
        val title = data.optStringClean("title_ar")
            .ifBlank { data.optStringClean("title_en") }
            .ifBlank { "عرض مصارعة" }
        val poster = pickPoster(data.optStringClean("poster"), data.optStringClean("banner"))
        val backdrop = pickPoster(data.optStringClean("banner"), data.optStringClean("poster"))
        val tags = JSONArray()
        data.optJSONObject("category")?.optStringClean("name")?.takeIf { it.isNotBlank() }?.let { tags.put(it) }
        data.optStringClean("release_year").takeIf { it.isNotBlank() }?.let { tags.put(it) }
        data.optStringClean("content_type").takeIf { it.isNotBlank() }?.let { tags.put(it) }

        val cast = JSONArray()
        val superstars = data.optJSONArray("superstars") ?: JSONArray()
        for (i in 0 until superstars.length()) {
            val s = superstars.optJSONObject(i) ?: continue
            val name = s.optStringClean("name_ar").ifBlank { s.optStringClean("name_en") }
            if (name.isNotBlank()) {
                cast.put(
                    JSONObject()
                        .put("name", name)
                        .put("role", "مصارع")
                        .put("image", imgUrl(s.optStringClean("photo")))
                )
            }
        }

        return JSONObject()
            .put("status", "ok")
            .put("id", data.optStringClean("id"))
            .put("url", url)
            .put("type", "wrestling")
            .put("isPlayable", true)
            .put("isLive", false)
            .put("title", title)
            .put("poster", poster)
            .put("backdrop", backdrop)
            .put("overview", stripHtml(data.optStringClean("description")))
            .put("rating", data.optDoubleSafe("rating"))
            .put("year", data.optStringClean("release_year"))
            .put("tags", tags)
            .put("cast", cast)
            .put("seasons", JSONArray())
            .toString()
    }

    private suspend fun loadEpisodeDetails(url: String): String {
        val resp = appGetUrlSmart(url)
        val data = JSONObject(resp).optJSONObject("data")
        val title = data?.optStringClean("title").orEmpty().ifBlank { "الحلقة" }
        val poster = pickPoster(data?.optStringClean("thumbnail"), data?.optStringClean("series_poster"))
        return JSONObject()
            .put("status", "ok")
            .put("id", data?.optStringClean("id").orEmpty())
            .put("url", url)
            .put("type", "episode")
            .put("isPlayable", true)
            .put("isLive", false)
            .put("title", title)
            .put("poster", poster)
            .put("backdrop", poster)
            .put("overview", stripHtml(data?.optStringClean("description").orEmpty()))
            .put("rating", 0.0)
            .put("year", "")
            .put("tags", JSONArray().put("حلقة"))
            .put("cast", JSONArray())
            .put("seasons", JSONArray())
            .toString()
    }

    private suspend fun loadMovieOrSeriesDetails(url: String): String {
        val resp = appGetUrlSmart(url)
        val data = JSONObject(resp).optJSONObject("data")
            ?: return JSONObject().put("status", "error").put("message", "Invalid Media Data").toString()

        val title = data.optStringClean("title_ar")
            .ifBlank { data.optStringClean("title_en") }
            .ifBlank { "مجهول" }
        val poster = pickPoster(data.optStringClean("poster"), data.optStringClean("banner"))
        val backdrop = pickPoster(data.optStringClean("banner"), data.optStringClean("poster"))
        val overview = stripHtml(data.optStringClean("story"))
        val isAnime = url.contains("anime")
        val isMovie = url.contains("movies")
        val rating = data.optDoubleSafe("rating")
        val year = data.optStringClean("release_year")

        val tagsSet = LinkedHashSet<String>()
        fun addGenre(any: Any?) {
            when (any) {
                is String -> any.split(",").forEach { g ->
                    val c = g.trim()
                    if (c.isNotBlank() && c != "null") tagsSet.add(c)
                }
                is JSONObject -> {
                    val n = any.optStringClean("name")
                        .ifBlank { any.optStringClean("title") }
                        .ifBlank { any.optStringClean("name_ar") }
                        .ifBlank { any.optStringClean("name_en") }
                    if (n.isNotBlank()) tagsSet.add(n)
                }
                is JSONArray -> {
                    for (i in 0 until any.length()) addGenre(any.opt(i))
                }
            }
        }
        if (data.has("genres")) addGenre(data.opt("genres"))
        if (data.has("genre_list")) addGenre(data.opt("genre_list"))
        if (year.isNotBlank()) tagsSet.add(year)
        data.optStringClean("age_rating").takeIf { it.isNotBlank() }?.let { tagsSet.add(it) }
        data.optStringClean("country_name").takeIf { it.isNotBlank() }?.let { tagsSet.add(it) }

        val tagsArr = JSONArray()
        tagsSet.forEach { tagsArr.put(it) }

        val castArr = JSONArray()
        val actors = data.optJSONArray("actors") ?: JSONArray()
        for (i in 0 until actors.length()) {
            val a = actors.optJSONObject(i) ?: continue
            val name = a.optStringClean("name")
            if (name.isNotBlank()) {
                castArr.put(
                    JSONObject()
                        .put("name", name)
                        .put("role", a.optStringClean("role_name"))
                        .put("image", imgUrl(a.optStringClean("photo")))
                )
            }
        }

        val watchLinks = data.optJSONArray("watch_links")
        val hasDirectLinks = watchLinks != null && watchLinks.length() > 0
        val animeTypeLower = data.optStringClean("anime_type").lowercase()
        val embeddedSeasons = data.optJSONArray("seasons")
        val isAnimeMovie = isAnime && (
                animeTypeLower in setOf("movie", "special", "ova") ||
                        ((embeddedSeasons == null || embeddedSeasons.length() == 0) && hasDirectLinks)
                )

        if (isMovie || isAnimeMovie) {
            return JSONObject()
                .put("status", "ok")
                .put("id", data.optStringClean("id"))
                .put("url", url)
                .put("type", if (isAnime) "anime" else "movie")
                .put("isPlayable", true)
                .put("isLive", false)
                .put("title", title)
                .put("poster", poster)
                .put("backdrop", backdrop)
                .put("overview", overview)
                .put("rating", rating)
                .put("year", year)
                .put("tags", tagsArr)
                .put("cast", castArr)
                .put("seasons", JSONArray())
                .toString()
        }

        // Load seasons & episodes
        val seasonsOut = JSONArray()
        val seasonsSource = if (isAnime) {
            embeddedSeasons ?: JSONArray()
        } else {
            val seriesId = data.optStringClean("id")
            val seasonsResp = appGetSmart("/api/seasons/", mapOf("series_id" to seriesId))
            JSONObject(seasonsResp).optJSONArray("data") ?: JSONArray()
        }

        for (i in 0 until seasonsSource.length()) {
            val season = seasonsSource.optJSONObject(i) ?: continue
            val seasonId = season.optStringClean("id")
            if (seasonId.isBlank()) continue
            val seasonNum = season.optIntSafe("season_number").let { if (it > 0) it else i + 1 }
            val seasonPoster = pickPoster(season.optStringClean("poster"), poster)

            val epsResp = if (isAnime) {
                appGetSmart(
                    "/api/anime/episodes/",
                    mapOf("season_id" to seasonId, "per_page" to "1000", "sort" to "desc")
                )
            } else {
                appGetSmart(
                    "/api/episodes/",
                    mapOf("season_id" to seasonId, "per_page" to "1000")
                )
            }
            val epsRaw = try {
                JSONObject(epsResp).optJSONArray("data") ?: JSONArray()
            } catch (_: Exception) {
                JSONArray()
            }

            val epsOut = JSONArray()
            for (j in 0 until epsRaw.length()) {
                val ep = epsRaw.optJSONObject(j) ?: continue
                val epId = ep.optStringClean("id")
                if (epId.isBlank()) continue
                val epNum = ep.optIntSafe("episode_number").let { if (it > 0) it else j + 1 }
                val epUrl = if (isAnime) {
                    "$MAIN_URL/api/v3/anime/episodes/show.php?id=$epId"
                } else {
                    "$MAIN_URL/api/episodes/show.php?id=$epId"
                }
                val epPoster = pickPoster(
                    ep.optStringClean("thumbnail"),
                    ep.optStringClean("series_poster"),
                    seasonPoster
                )
                epsOut.put(
                    JSONObject()
                        .put("id", epId)
                        .put("episode", epNum)
                        .put("season", seasonNum)
                        .put("title", ep.optStringClean("title").ifBlank { "الحلقة $epNum" })
                        .put("poster", epPoster)
                        .put("overview", stripHtml(ep.optStringClean("description")))
                        .put("url", epUrl)
                )
            }

            seasonsOut.put(
                JSONObject()
                    .put("id", seasonId)
                    .put("season_number", seasonNum)
                    .put("name", "الموسم $seasonNum")
                    .put("poster", seasonPoster)
                    .put("episodes", epsOut)
            )
        }

        return JSONObject()
            .put("status", "ok")
            .put("id", data.optStringClean("id"))
            .put("url", url)
            .put("type", if (isAnime) "anime" else "series")
            .put("isPlayable", false)
            .put("isLive", false)
            .put("title", title)
            .put("poster", poster)
            .put("backdrop", backdrop)
            .put("overview", overview)
            .put("rating", rating)
            .put("year", year)
            .put("tags", tagsArr)
            .put("cast", castArr)
            .put("seasons", seasonsOut)
            .toString()
    }

    suspend fun getLinksJson(dataUrl: String): String {
        val linksArr = JSONArray()
        var hasSwitchedInCall = false

        fun buildLinkObj(
            rawUrl: String?,
            deepLink: String?,
            serverName: String,
            qualityStr: String,
            isLive: Boolean
        ): JSONObject? {
            if (rawUrl.isNullOrBlank()) return null

            val extractedCookie = deepLink?.substringAfter("cookies=", "")
                ?.takeIf { it.isNotBlank() }
                ?.substringBefore("&")
                ?.let { try { URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { null } }

            val extractedUa = deepLink?.substringAfter("ua=", "")
                ?.takeIf { it.isNotBlank() }
                ?.substringBefore("&")
                ?.let { try { URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { null } }

            val finalCookie = if (!extractedCookie.isNullOrBlank()) extractedCookie else DEFAULT_COOKIE
            val finalUa = if (!extractedUa.isNullOrBlank()) extractedUa else if (isLive) LIVE_UA else PLAY_UA

            val finalUrl = if (rawUrl.endsWith("/index.css")) {
                rawUrl.removeSuffix("/index.css") + "/index.m3u"
            } else {
                rawUrl
            }

            val lowerUrl = finalUrl.lowercase()
            val pathOnly = lowerUrl.substringBefore("?")
            val linkType = when {
                pathOnly.endsWith(".mp4") || pathOnly.endsWith(".mkv") || lowerUrl.contains(".mp4") -> "mp4"
                pathOnly.endsWith(".m3u8") || pathOnly.endsWith(".m3u") || lowerUrl.contains(".m3u8") -> "m3u8"
                lowerUrl.contains("embed") || lowerUrl.contains("/e/") -> "iframe"
                else -> "auto"
            }

            // Do NOT set Accept-Encoding: gzip manually on ExoPlayer/OkHttp streams,
            // otherwise OkHttp disables transparent decompression and ExoPlayer gets raw gzip bytes ("Source error").
            val headers = JSONObject()
                .put("User-Agent", finalUa)
                .put("Cookie", finalCookie)

            val displayLabel = listOfNotNull(
                serverName.ifBlank { "Oscar Server" },
                qualityStr.takeIf { it.isNotBlank() && it != "متعدد" }
            ).joinToString(" • ")

            return JSONObject()
                .put("name", displayLabel)
                .put("server", serverName.ifBlank { "Oscar Server" })
                .put("quality", qualityStr.ifBlank { "Auto" })
                .put("url", finalUrl)
                .put("type", linkType)
                .put("isLive", isLive)
                .put("headers", headers)
        }

        try {
            // Channels
            if (dataUrl.contains("/channels/show.php")) {
                var resp = appGetUrlSmart(dataUrl, forceV3 = useV3AsPrimary)
                var ch = try { JSONObject(resp).optJSONObject("data") } catch (_: Exception) { null }
                val streamsCheck = ch?.optJSONArray("streams")
                var hasCss = false
                if (streamsCheck != null) {
                    for (i in 0 until streamsCheck.length()) {
                        if (streamsCheck.optJSONObject(i)?.optStringClean("stream_url")?.contains(".css") == true) {
                            hasCss = true
                            break
                        }
                    }
                }
                if ((ch == null || hasCss) && !hasSwitchedInCall) {
                    hasSwitchedInCall = true
                    useV3AsPrimary = !useV3AsPrimary
                    resp = appGetUrlSmart(dataUrl, forceV3 = useV3AsPrimary)
                    ch = try { JSONObject(resp).optJSONObject("data") } catch (_: Exception) { null }
                }
                val cid = ch?.optStringClean("id")?.toIntOrNull()
                val streams = ch?.optJSONArray("streams")
                if (ch != null && cid != null && streams != null) {
                    val chName = ch.optStringClean("name").ifBlank { "Live" }
                    for (i in 0 until streams.length()) {
                        val st = streams.optJSONObject(i) ?: continue
                        val stUrl = st.optStringClean("stream_url")
                        val quality = st.optStringClean("quality")
                        val lid = st.optStringClean("id").toIntOrNull()
                        if (stUrl.isNotBlank() && !stUrl.contains(".css")) {
                            buildLinkObj(stUrl, null, chName, quality, true)?.let { linksArr.put(it) }
                        } else if (lid != null) {
                            val body = """{"cid":$cid,"k":"watch","lid":$lid,"t":"channel"}"""
                            val resText = appPostV3("/api/v3/resolve.php", body)
                            val d = try { JSONObject(resText).optJSONObject("data") } catch (_: Exception) { null }
                            if (d != null) {
                                buildLinkObj(
                                    d.optStringClean("url"),
                                    d.optStringClean("deep_link"),
                                    d.optStringClean("server").ifBlank { chName },
                                    d.optStringClean("quality").ifBlank { quality },
                                    true
                                )?.let { linksArr.put(it) }
                            }
                        }
                    }
                }
                return JSONObject().put("status", "ok").put("links", linksArr).toString()
            }

            // Matches
            if (dataUrl.contains("/matches/show.php")) {
                var resp = appGetUrlSmart(dataUrl, forceV3 = useV3AsPrimary)
                var m = try { JSONObject(resp).optJSONObject("data") } catch (_: Exception) { null }
                if (m == null && !hasSwitchedInCall) {
                    hasSwitchedInCall = true
                    useV3AsPrimary = !useV3AsPrimary
                    resp = appGetUrlSmart(dataUrl, forceV3 = useV3AsPrimary)
                    m = try { JSONObject(resp).optJSONObject("data") } catch (_: Exception) { null }
                }
                val cid = m?.optStringClean("id")?.toIntOrNull()
                val channels = m?.optJSONArray("channels")
                if (m != null && cid != null && channels != null) {
                    for (i in 0 until channels.length()) {
                        val ch = channels.optJSONObject(i) ?: continue
                        val chName = ch.optStringClean("channel_name").ifBlank { "بث مباشر" }
                        val streams = ch.optJSONArray("streams") ?: continue
                        for (j in 0 until streams.length()) {
                            val st = streams.optJSONObject(j) ?: continue
                            val lid = st.optStringClean("id").toIntOrNull() ?: continue
                            val body = """{"cid":$cid,"k":"watch","lid":$lid,"t":"match"}"""
                            val resText = appPostV3("/api/v3/resolve.php", body)
                            val d = try { JSONObject(resText).optJSONObject("data") } catch (_: Exception) { null }
                            if (d != null) {
                                buildLinkObj(
                                    d.optStringClean("url"),
                                    d.optStringClean("deep_link"),
                                    chName,
                                    d.optStringClean("quality").ifBlank { st.optStringClean("quality") },
                                    true
                                )?.let { linksArr.put(it) }
                            }
                        }
                    }
                }
                return JSONObject().put("status", "ok").put("links", linksArr).toString()
            }

            // Movies, Episodes, Anime, Wrestling
            var resp = appGetUrlSmart(dataUrl, forceV3 = useV3AsPrimary)
            var detailData = try { JSONObject(resp).optJSONObject("data") } catch (_: Exception) { null }

            fun hasCssTrap(obj: JSONObject?): Boolean {
                val arr = obj?.optJSONArray("watch_links") ?: return false
                for (i in 0 until arr.length()) {
                    if (arr.optJSONObject(i)?.optStringClean("url")?.contains(".css") == true) return true
                }
                return false
            }

            if ((detailData == null || hasCssTrap(detailData)) && !hasSwitchedInCall) {
                hasSwitchedInCall = true
                useV3AsPrimary = !useV3AsPrimary
                resp = appGetUrlSmart(dataUrl, forceV3 = useV3AsPrimary)
                detailData = try { JSONObject(resp).optJSONObject("data") } catch (_: Exception) { null }
            }

            val watchLinks = detailData?.optJSONArray("watch_links")
                ?: return JSONObject().put("status", "ok").put("links", linksArr).toString()

            val cid = detailData.optStringClean("id").toIntOrNull()
                ?: dataUrl.substringAfter("id=").substringBefore("&").toIntOrNull()
                ?: 0

            val typeKey = when {
                dataUrl.contains("movies") -> "movie"
                dataUrl.contains("anime/episodes") -> "anime"
                dataUrl.contains("anime") -> "anime_movie"
                dataUrl.contains("episodes") -> "episode"
                dataUrl.contains("wrestling") -> "wrestling"
                else -> "movie"
            }

            for (i in 0 until watchLinks.length()) {
                val link = watchLinks.optJSONObject(i) ?: continue
                val label = link.optStringClean("server_name").ifBlank { "Server ${i + 1}" }
                val quality = link.optStringClean("quality")
                val rawUrl = link.optStringClean("url")
                val deepLink = link.optStringClean("deep_link")

                if (rawUrl.isNotBlank() && !rawUrl.contains(".css")) {
                    buildLinkObj(rawUrl, deepLink, label, quality, false)?.let { linksArr.put(it) }
                } else {
                    val lid = link.optStringClean("id").toIntOrNull()
                        ?: link.optStringClean("episode_id").toIntOrNull()
                        ?: continue
                    val body = """{"cid":$cid,"k":"watch","lid":$lid,"t":"$typeKey"}"""
                    val resText = try { appPostV3("/api/v3/resolve.php", body) } catch (_: Exception) { "" }
                    val d = try { JSONObject(resText).optJSONObject("data") } catch (_: Exception) { null }
                    if (d != null) {
                        val resolvedUrl = d.optStringClean("url")
                        if (resolvedUrl.contains(".css") && !hasSwitchedInCall) {
                            useV3AsPrimary = !useV3AsPrimary
                        }
                        buildLinkObj(
                            resolvedUrl,
                            d.optStringClean("deep_link"),
                            d.optStringClean("server").ifBlank { label },
                            d.optStringClean("quality").ifBlank { quality },
                            false
                        )?.let { linksArr.put(it) }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "getLinksJson error: ${e.message}")
            return JSONObject()
                .put("status", "error")
                .put("message", e.message ?: "تعذر استخراج السيرفرات")
                .put("links", linksArr)
                .toString()
        }

        return JSONObject()
            .put("status", "ok")
            .put("links", linksArr)
            .toString()
    }


    /**
     * Fetches ALL live TV channels across pages 1..5 in parallel from the real Oscar engine
     * and categorizes them cleanly (beIN, Alkass, SSC/Sports, Countries, Movies/Drama, News, Kids).
     */
    suspend fun getAllChannelsGroupedJson(): String = coroutineScope {
        val allChannels = mutableListOf<JSONObject>()
        val seenIds = mutableSetOf<String>()

        val pages = (1..5).map { p ->
            async(Dispatchers.IO) {
                try {
                    appGetSmart("/api/channels/?page=$p&limit=50")
                } catch (_: Exception) {
                    ""
                }
            }
        }.awaitAll()

        for (resp in pages) {
            if (resp.isBlank()) continue
            try {
                val root = JSONObject(resp)
                val data = root.optJSONArray("data") ?: continue
                for (i in 0 until data.length()) {
                    val obj = data.optJSONObject(i) ?: continue
                    val id = obj.optStringClean("id")
                    if (id.isBlank() || !seenIds.add(id)) continue
                    val name = obj.optStringClean("name")
                        .ifBlank { obj.optStringClean("title") }
                        .ifBlank { "قناة $id" }
                    val rawCat = obj.optStringClean("category_name")
                        .ifBlank { obj.optStringClean("category") }
                        .ifBlank { obj.optStringClean("country") }
                    val poster = pickPoster(
                        obj.optStringClean("logo"),
                        obj.optStringClean("image"),
                        obj.optStringClean("poster")
                    )
                    val groupKey = classifyChannelGroup(name, rawCat)
                    allChannels.add(
                        JSONObject()
                            .put("id", id)
                            .put("name", name)
                            .put("logo", poster)
                            .put("url", "$MAIN_URL/api/channels/show.php?id=$id")
                            .put("rawCategory", rawCat)
                            .put("group", groupKey)
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "Channel page parse error: ${e.message}")
            }
        }

        // Build ordered category tabs with counts
        val orderedGroups = listOf(
            "bein" to "بي إن سبورت",
            "alkass" to "قنوات الكأس",
            "sports" to "رياضة و SSC",
            "algeria" to "الجزائر",
            "arabic" to "قنوات عربية",
            "movies" to "أفلام ودراما",
            "news" to "أخبار",
            "kids" to "أطفال"
        )
        val categoriesArr = JSONArray()
        val counts = mutableMapOf<String, Int>()
        allChannels.forEach { ch ->
            val g = ch.optString("group", "arabic")
            counts[g] = (counts[g] ?: 0) + 1
        }
        orderedGroups.forEach { (key, label) ->
            val c = counts[key] ?: 0
            if (c > 0) {
                categoriesArr.put(
                    JSONObject()
                        .put("id", key)
                        .put("name", label)
                        .put("count", c)
                )
            }
        }

        JSONObject()
            .put("status", if (allChannels.isNotEmpty()) "ok" else "empty")
            .put("total", allChannels.size)
            .put("categories", categoriesArr)
            .put("channels", JSONArray(allChannels))
            .toString()
    }

    private fun classifyChannelGroup(name: String, rawCat: String): String {
        val text = (name + " " + rawCat).lowercase()
        return when {
            text.contains("bein") || text.contains("بي ان") || text.contains("بي إن") || text.contains("بين ") -> "bein"
            text.contains("alkass") || text.contains("كأس") || text.contains("كاس") -> "alkass"
            text.contains("ssc") || text.contains("sport") || text.contains("رياض") ||
                    text.contains("ad sport") || text.contains("أبو ظبي") || text.contains("on time") ||
                    text.contains("أون تايم") || text.contains("دبي الرياض") -> "sports"
            text.contains("جزائر") || text.contains("alger") || text.contains("entv") ||
                    text.contains("echourouk") || text.contains("شروق") || text.contains("نهار") ||
                    text.contains("samira") || text.contains("سميرة") || text.contains("dz") -> "algeria"
            text.contains("news") || text.contains("أخبار") || text.contains("اخبار") ||
                    text.contains("جزيرة") || text.contains("عربية") || text.contains("الحدث") ||
                    text.contains("سكاي") || text.contains("trt") || text.contains("bbc") || text.contains("cnn") -> "news"
            text.contains("mbc") || text.contains("rotana") || text.contains("روتانا") ||
                    text.contains("osn") || text.contains("أفلام") || text.contains("افلام") ||
                    text.contains("سينما") || text.contains("دراما") || text.contains("مسلسل") ||
                    text.contains("movie") || text.contains("drama") -> "movies"
            text.contains("spacetoon") || text.contains("سبيستون") || text.contains("kids") ||
                    text.contains("أطفال") || text.contains("اطفال") || text.contains("cartoon") ||
                    text.contains("كرتون") || text.contains("براعم") || text.contains("طيور الجنة") -> "kids"
            else -> "arabic"
        }
    }

    /**
     * Fetches ALL matches (live, upcoming, and finished) for a date offset using the real Oscar API.
     */
    suspend fun getMatchesByOffsetJson(dateOffsetDays: Int = 0): String {
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Africa/Algiers"))
        cal.add(java.util.Calendar.DAY_OF_YEAR, dateOffsetDays)
        val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
        val resp = try {
            appGetSmart("/api/matches/", mapOf("date" to dateStr))
        } catch (e: Exception) {
            return JSONObject().put("status", "error").put("message", e.message ?: "error").put("matches", JSONArray()).toString()
        }
        val liveStatuses = setOf("1H", "2H", "HT", "ET", "P", "LIVE", "BT")
        val finStatuses = setOf("FT", "AET", "PEN", "ENDED")
        val out = mutableListOf<JSONObject>()

        try {
            val root = JSONObject(resp)
            val leagues = root.optJSONObject("data")?.optJSONArray("leagues") ?: JSONArray()
            for (i in 0 until leagues.length()) {
                val league = leagues.optJSONObject(i) ?: continue
                val leagueName = league.optStringClean("league_name").ifBlank { "بطولة" }
                val matches = league.optJSONArray("matches") ?: continue
                for (j in 0 until matches.length()) {
                    val m = matches.optJSONObject(j) ?: continue
                    val id = m.optStringClean("id")
                    if (id.isBlank()) continue
                    val statusRaw = m.optStringClean("status").uppercase()
                    val homeObj = m.optJSONObject("home_team")
                    val awayObj = m.optJSONObject("away_team")
                    val homeName = homeObj?.optStringClean("name").orEmpty().ifBlank { "فريق 1" }
                    val awayName = awayObj?.optStringClean("name").orEmpty().ifBlank { "فريق 2" }
                    val homeLogo = homeObj?.optStringClean("logo").orEmpty()
                    val awayLogo = awayObj?.optStringClean("logo").orEmpty()
                    val timeStr = m.optStringClean("match_time").ifBlank { "--:--" }
                    val channelsArr = m.optJSONArray("channels")
                    val hasStream = channelsArr != null && channelsArr.length() > 0

                    val status = when {
                        statusRaw in liveStatuses -> "live"
                        statusRaw in finStatuses -> "finished"
                        else -> "upcoming"
                    }
                    val statusLabel = when (status) {
                        "live" -> "مباشر الآن"
                        "finished" -> "انتهت"
                        else -> timeStr
                    }

                    out.add(
                        JSONObject()
                            .put("id", id)
                            .put("url", "$MAIN_URL/api/matches/show.php?id=$id")
                            .put("league", leagueName)
                            .put("date", dateStr)
                            .put("time", timeStr)
                            .put("status", status)
                            .put("statusLabel", statusLabel)
                            .put("hasStream", hasStream)
                            .put("homeName", homeName)
                            .put("homeLogo", homeLogo)
                            .put("homeScore", if (status == "upcoming") "-" else m.optIntSafe("home_goals").toString())
                            .put("awayName", awayName)
                            .put("awayLogo", awayLogo)
                            .put("awayScore", if (status == "upcoming") "-" else m.optIntSafe("away_goals").toString())
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing detailed matches: ${e.message}")
        }

        val sorted = out.sortedWith(
            compareBy<JSONObject>(
                {
                    when (it.optString("status")) {
                        "live" -> 0
                        "upcoming" -> 1
                        else -> 2
                    }
                },
                { it.optString("time", "99:99") }
            )
        )

        return JSONObject()
            .put("status", if (sorted.isNotEmpty()) "ok" else "empty")
            .put("date", dateStr)
            .put("matches", JSONArray(sorted))
            .toString()
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}

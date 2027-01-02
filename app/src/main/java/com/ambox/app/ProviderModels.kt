package com.ambox.app

import okhttp3.Call
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

enum class ProviderId(
    val id: String,
    val displayName: String,
    val shortName: String,
    val badgeColor: String,
    val isLiveOnly: Boolean = false
) {
    OSCAR("oscar", "أوسكار", "أوسكار", "#E61E2A"),
    ISK3("3isk", "قصة عشق", "قصة عشق", "#F59E0B"),
    ASIA2TV("asia2tv", "آسيا تو تي في", "آسيا 2", "#EC4899"),
    AKWAM("akwam", "أكوام", "أكوام", "#10B981"),
    ANIME4UP("anime4up", "Anime4Up", "أنمي فور أب", "#8B5CF6"),
    MYCIMA("mycima", "MyCima", "ماي سيما", "#06B6D4"),
    YACINE("yacine", "ياسين تيفي", "ياسين", "#F97316", isLiveOnly = true);

    companion object {
        val vodProviders: List<ProviderId> = listOf(OSCAR, MYCIMA, AKWAM, ISK3, ASIA2TV, ANIME4UP)
        fun fromId(raw: String?): ProviderId? = values().firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) }
    }
}

enum class ProviderStatus(val wire: String) {
    IDLE("idle"),
    LOADING("loading"),
    READY("ready"),
    EMPTY("empty"),
    ERROR("error")
}

enum class PlaybackType(val wire: String) {
    HLS("hls"),
    MP4("mp4"),
    EMBED("embed")
}

data class TitleQuery(
    val title: String,
    val origTitle: String = "",
    val isTv: Boolean = false,
    val season: Int = 1,
    val episode: Int = 1,
    val categoryHint: String = "",
    val origLang: String = "",
    val forceRefresh: Boolean = false
) {
    fun cacheKey(): String =
        "${title.trim().lowercase()}|${origTitle.trim().lowercase()}|$isTv|$season|$episode"
}

data class StreamSourceItem(
    val providerId: ProviderId,
    val serverLabel: String,
    val url: String,
    val quality: String = "متعدد",
    val playbackType: PlaybackType = PlaybackType.EMBED,
    val userAgent: String = ProviderUtils.DEFAULT_UA,
    val referer: String = "",
    val origin: String = "",
    val extraHeaders: Map<String, String> = emptyMap(),
    val isLive: Boolean = false,
    val statusHint: String = "ok"
) {
    fun toJson(index: Int): JSONObject {
        val headersObj = JSONObject()
        if (userAgent.isNotBlank()) headersObj.put("User-Agent", userAgent)
        if (referer.isNotBlank()) headersObj.put("Referer", referer)
        if (origin.isNotBlank()) headersObj.put("Origin", origin)
        extraHeaders.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) headersObj.put(k, v)
        }
        val cleanName = if (serverLabel.isNotBlank()) serverLabel else "${providerId.displayName} ${index + 1}"
        return JSONObject()
            .put("id", "${providerId.id}_$index")
            .put("engine", providerId.id)
            .put("sourceName", providerId.displayName)
            .put("sourceColor", providerId.badgeColor)
            .put("name", cleanName)
            .put("server", cleanName)
            .put("url", url)
            .put("quality", quality.ifBlank { "متعدد" })
            .put("type", playbackType.wire)
            .put("isLive", isLive)
            .put("status", statusHint)
            .put("referer", referer)
            .put("origin", origin)
            .put("userAgent", userAgent)
            .put("headers", headersObj)
    }
}

data class ProviderResult(
    val providerId: ProviderId,
    val status: ProviderStatus,
    val streams: List<StreamSourceItem> = emptyList(),
    val message: String = "",
    val elapsedMs: Long = 0L
) {
    fun statusJson(): JSONObject = JSONObject()
        .put("id", providerId.id)
        .put("name", providerId.displayName)
        .put("shortName", providerId.shortName)
        .put("color", providerId.badgeColor)
        .put("status", status.wire)
        .put("count", streams.size)
        .put("message", message)
        .put("elapsedMs", elapsedMs)
}

/**
 * Real cooperative cancellation token backed by active OkHttp Calls.
 * Canceling immediately aborts underlying network sockets rather than merely timing out a wrapper.
 */
class CancelToken {
    private val cancelled = AtomicBoolean(false)
    private val activeCalls = CopyOnWriteArrayList<Call>()

    fun isCancelled(): Boolean = cancelled.get()

    fun register(call: Call) {
        if (cancelled.get()) {
            try { call.cancel() } catch (_: Exception) {}
            return
        }
        activeCalls.add(call)
    }

    fun unregister(call: Call) {
        activeCalls.remove(call)
    }

    fun cancel() {
        cancelled.set(true)
        activeCalls.forEach {
            try { it.cancel() } catch (_: Exception) {}
        }
        activeCalls.clear()
    }
}

interface VodProviderEngine {
    val providerId: ProviderId
    val baseUrl: String
    suspend fun resolveStreams(query: TitleQuery, cancelToken: CancelToken): ProviderResult
}

fun List<ProviderResult>.toProviderStatusesJson(): JSONArray {
    val arr = JSONArray()
    forEach { arr.put(it.statusJson()) }
    return arr
}

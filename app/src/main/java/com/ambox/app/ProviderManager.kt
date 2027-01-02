package com.ambox.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Unified ProviderManager coordinating ALL 6 independent VOD engines in parallel:
 * Oscar, MyCima, Akwam, 3isk, Asia2TV, Anime4Up.
 *
 * - True OkHttp cancellation via CancelToken when closing modal or switching titles
 * - Progressive per-provider callbacks so the UI never waits for the slowest provider
 * - Always emits real status/count for every provider (ready / empty / error / loading)
 * - Independent per-provider 10-minute cache (never caches failed/empty results)
 */
class ProviderManager(private val oscarEngine: OscarEngine) {

    companion object {
        private const val CACHE_TTL_MS = 10 * 60 * 1000L
        private const val MAX_CONCURRENT_PROVIDERS = 6
    }

    private data class CacheEntry(val result: ProviderResult, val savedAt: Long)

    private val engines: List<VodProviderEngine> = listOf(
        OscarProviderAdapter(oscarEngine),
        MyCimaEngine(),
        AkwamEngine(),
        Isk3Engine(),
        Asia2TvEngine(),
        Anime4UpEngine()
    )

    private val perProviderCache = ConcurrentHashMap<String, CacheEntry>()
    private val concurrencySemaphore = Semaphore(MAX_CONCURRENT_PROVIDERS)

    @Volatile
    private var activeToken: CancelToken? = null

    fun cancelActiveSearch() {
        activeToken?.cancel()
        activeToken = null
    }

    fun getRegisteredProvidersJson(): String {
        val arr = JSONArray()
        engines.forEach { e ->
            arr.put(
                JSONObject()
                    .put("id", e.providerId.id)
                    .put("name", e.providerId.displayName)
                    .put("shortName", e.providerId.shortName)
                    .put("color", e.providerId.badgeColor)
                    .put("baseUrl", e.baseUrl)
            )
        }
        return JSONObject()
            .put("status", "ok")
            .put("providers", arr)
            .toString()
    }

    private fun getCached(providerId: ProviderId, key: String): ProviderResult? {
        val fullKey = "${providerId.id}|$key"
        val entry = perProviderCache[fullKey] ?: return null
        if (System.currentTimeMillis() - entry.savedAt > CACHE_TTL_MS) {
            perProviderCache.remove(fullKey)
            return null
        }
        return entry.result
    }

    private fun saveCache(providerId: ProviderId, key: String, result: ProviderResult) {
        if (result.status == ProviderStatus.READY && result.streams.isNotEmpty()) {
            perProviderCache["${providerId.id}|$key"] = CacheEntry(result, System.currentTimeMillis())
        }
    }

    suspend fun resolveProgressive(
        query: TitleQuery,
        onBatch: (String) -> Unit
    ) = withContext(Dispatchers.IO) {
        cancelActiveSearch()
        val token = CancelToken()
        activeToken = token

        val cacheKey = query.cacheKey()
        val stateMap = ConcurrentHashMap<ProviderId, ProviderResult>()

        // Initialize all providers in LOADING state immediately so UI renders ALL tabs upfront
        engines.forEach { engine ->
            stateMap[engine.providerId] = ProviderResult(
                providerId = engine.providerId,
                status = ProviderStatus.LOADING,
                emptyList(),
                "جارٍ البحث...",
                0L
            )
        }

        fun emitSnapshot(done: Boolean) {
            val allStreams = ArrayList<StreamSourceItem>()
            val statuses = JSONArray()
            engines.forEach { engine ->
                val res = stateMap[engine.providerId]
                    ?: ProviderResult(engine.providerId, ProviderStatus.IDLE)
                statuses.put(res.statusJson())
                if (res.status == ProviderStatus.READY) {
                    allStreams.addAll(res.streams)
                }
            }
            val linksArr = JSONArray()
            allStreams.forEachIndexed { idx, s -> linksArr.put(s.toJson(idx)) }

            val payload = JSONObject()
                .put("status", if (linksArr.length() > 0) "ok" else if (done) "empty" else "loading")
                .put("done", done)
                .put("totalCount", linksArr.length())
                .put("providers", statuses)
                .put("links", linksArr)
                .toString()

            onBatch(payload)
        }

        // First emit immediately so user sees all 6 source tabs right away
        emitSnapshot(done = false)

        coroutineScope {
            val jobs = engines.map { engine ->
                async {
                    if (token.isCancelled()) return@async
                    val cached = if (!query.forceRefresh) getCached(engine.providerId, cacheKey) else null
                    val result = if (cached != null) {
                        cached
                    } else {
                        concurrencySemaphore.withPermit {
                            if (token.isCancelled()) {
                                ProviderResult(engine.providerId, ProviderStatus.ERROR, emptyList(), "تم الإلغاء", 0L)
                            } else {
                                try {
                                    engine.resolveStreams(query, token)
                                } catch (_: Exception) {
                                    ProviderResult(
                                        engine.providerId,
                                        ProviderStatus.ERROR,
                                        emptyList(),
                                        "تعذر الاتصال بالمصدر حاليًا",
                                        0L
                                    )
                                }
                            }
                        }
                    }

                    if (token.isCancelled()) return@async
                    saveCache(engine.providerId, cacheKey, result)
                    stateMap[engine.providerId] = result
                    emitSnapshot(done = false)
                }
            }
            jobs.awaitAll()
        }

        if (!token.isCancelled()) {
            emitSnapshot(done = true)
        }
    }

    suspend fun resolveAllJson(query: TitleQuery): String {
        var lastPayload = JSONObject()
            .put("status", "empty")
            .put("done", true)
            .put("links", JSONArray())
            .put("providers", JSONArray())
            .toString()
        resolveProgressive(query) { payload ->
            lastPayload = payload
        }
        return lastPayload
    }
}

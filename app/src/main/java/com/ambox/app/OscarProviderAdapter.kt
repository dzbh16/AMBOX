package com.ambox.app

import org.json.JSONObject

/**
 * Clean adapter wrapping the untouched OscarEngine so its existing authentication,
 * signing keys, endpoints, and algorithms remain 100% preserved inside the new
 * unified ProviderManager architecture.
 */
class OscarProviderAdapter(private val oscarEngine: OscarEngine) : VodProviderEngine {
    override val providerId: ProviderId = ProviderId.OSCAR
    override val baseUrl: String get() = OscarEngine.MAIN_URL

    override suspend fun resolveStreams(query: TitleQuery, cancelToken: CancelToken): ProviderResult {
        val start = System.currentTimeMillis()
        if (cancelToken.isCancelled()) {
            return ProviderResult(providerId, ProviderStatus.ERROR, emptyList(), "تم الإلغاء", 0L)
        }
        return try {
            val candidates = listOf(query.title, query.origTitle)
                .map { it.trim() }
                .filter { it.length >= 2 }
                .distinct()

            var bestItemUrl = ""
            var bestScore = 0

            for (q in candidates) {
                if (cancelToken.isCancelled()) break
                val raw = oscarEngine.searchJson(q, 1)
                val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                val items = obj.optJSONArray("items") ?: obj.optJSONArray("results") ?: continue
                for (i in 0 until items.length()) {
                    val itObj = items.optJSONObject(i) ?: continue
                    val title = itObj.optString("title").ifBlank { itObj.optString("name") }
                    val url = itObj.optString("url").ifBlank { itObj.optString("id") }
                    if (url.isBlank()) continue
                    val score = ProviderUtils.titleMatchScore(q, title)
                    if (score > bestScore && score >= 40) {
                        bestScore = score
                        bestItemUrl = url
                    }
                }
                if (bestScore >= 80) break
            }

            if (bestItemUrl.isBlank()) {
                return ProviderResult(
                    providerId,
                    ProviderStatus.EMPTY,
                    emptyList(),
                    "غير متوفر في أوسكار",
                    System.currentTimeMillis() - start
                )
            }

            var targetLinkUrl = bestItemUrl
            if (query.isTv) {
                val detRaw = oscarEngine.getDetailsJson(bestItemUrl)
                val detObj = runCatching { JSONObject(detRaw) }.getOrNull()
                val episodes = detObj?.optJSONArray("episodes")
                if (episodes != null && episodes.length() > 0) {
                    var matchedUrl: String? = null
                    for (i in 0 until episodes.length()) {
                        val ep = episodes.optJSONObject(i) ?: continue
                        val epNum = ep.optInt("episode", -1)
                        val epName = ep.optString("name")
                        if (epNum == query.episode || Regex("""\b0*${query.episode}\b""").containsMatchIn(epName)) {
                            matchedUrl = ep.optString("url")
                            break
                        }
                    }
                    if (!matchedUrl.isNullOrBlank()) targetLinkUrl = matchedUrl
                }
            }

            val linksRaw = oscarEngine.getLinksJson(targetLinkUrl)
            val linksObj = runCatching { JSONObject(linksRaw) }.getOrNull()
            val arr = linksObj?.optJSONArray("links")
            val streams = ArrayList<StreamSourceItem>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val url = s.optString("url").trim()
                    if (url.isBlank()) continue
                    val hObj = s.optJSONObject("headers")
                    val extra = mutableMapOf<String, String>()
                    var ua = ProviderUtils.DESKTOP_UA
                    var ref = "${OscarEngine.MAIN_URL}/"
                    var origin = OscarEngine.MAIN_URL
                    hObj?.keys()?.forEach { k ->
                        val v = hObj.optString(k)
                        if (k.equals("User-Agent", true) && v.isNotBlank()) ua = v
                        else if (k.equals("Referer", true) && v.isNotBlank()) ref = v
                        else if (k.equals("Origin", true) && v.isNotBlank()) origin = v
                        else if (v.isNotBlank()) extra[k] = v
                    }
                    val label = s.optString("name").ifBlank { s.optString("server") }.ifBlank { "أوسكار ${i + 1}" }
                    val quality = s.optString("quality").ifBlank { ProviderUtils.parseQualityFromText("$label $url") }
                    val type = ProviderUtils.detectPlaybackType(url, s.optString("type"))
                    streams.add(
                        StreamSourceItem(
                            providerId = providerId,
                            serverLabel = label,
                            url = url,
                            quality = quality,
                            playbackType = type,
                            userAgent = ua,
                            referer = ref,
                            origin = origin,
                            extraHeaders = extra
                        )
                    )
                }
            }

            val status = if (streams.isNotEmpty()) ProviderStatus.READY else ProviderStatus.EMPTY
            val msg = if (streams.isNotEmpty()) "" else "لم تُستخرج روابط مشاهدة من أوسكار"
            ProviderResult(providerId, status, streams, msg, System.currentTimeMillis() - start)
        } catch (e: Exception) {
            ProviderResult(
                providerId,
                ProviderStatus.ERROR,
                emptyList(),
                "تعذر الاتصال بأوسكار حاليًا",
                System.currentTimeMillis() - start
            )
        }
    }
}

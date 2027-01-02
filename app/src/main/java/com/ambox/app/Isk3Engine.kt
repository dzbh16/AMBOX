package com.ambox.app

import org.jsoup.Jsoup

/**
 * Independent 3isk (قصة عشق) engine ported from 3isk.zip (com.eshk.eishk).
 * Handles search, Turkish series/episode matching, Base64/Packer JS unpacking,
 * iframe & multi-embed extraction with proper 3isk Referer headers.
 */
class Isk3Engine : VodProviderEngine {
    override val providerId: ProviderId = ProviderId.ISK3
    override val baseUrl: String = "https://3esk.onl"

    override suspend fun resolveStreams(query: TitleQuery, cancelToken: CancelToken): ProviderResult {
        val start = System.currentTimeMillis()
        if (cancelToken.isCancelled()) {
            return ProviderResult(providerId, ProviderStatus.ERROR, emptyList(), "تم الإلغاء", 0L)
        }

        val candidates = listOf(query.title, query.origTitle)
            .map { ProviderUtils.cleanTitleForSearch(it) }
            .filter { it.length >= 2 }
            .distinct()

        if (candidates.isEmpty()) {
            return ProviderResult(providerId, ProviderStatus.EMPTY, emptyList(), "عنوان غير صالح للبحث", 0L)
        }

        val headers = mapOf(
            "User-Agent" to ProviderUtils.DESKTOP_UA,
            "Referer" to "$baseUrl/"
        )

        var bestUrl: String? = null
        var bestScore = 0

        for (q in candidates) {
            if (cancelToken.isCancelled()) break
            val searchUrl = "$baseUrl/?s=${ProviderUtils.urlEncode(q)}"
            val res = ProviderUtils.executeGet(searchUrl, headers, cancelToken) ?: continue
            if (!res.isSuccess || res.body.isBlank()) continue

            val doc = Jsoup.parse(res.body, res.finalUrl.ifBlank { baseUrl })
            val items = doc.select("article a[href], .block-post a[href], .postItem a[href], .movie-card a[href], h3 a[href], h2 a[href]")
            for (el in items) {
                val href = ProviderUtils.normalizeUrl(el.attr("href"), baseUrl)
                val title = (el.attr("title").ifBlank { el.text() }).trim()
                if (href.isBlank() || title.length < 2) continue
                val score = ProviderUtils.titleMatchScore(q, title)
                if (score > bestScore && score >= 40) {
                    bestScore = score
                    bestUrl = href
                }
            }
            if (bestScore >= 80) break
        }

        val targetPage = bestUrl ?: return ProviderResult(
            providerId,
            ProviderStatus.EMPTY,
            emptyList(),
            "غير متوفر في قصة عشق",
            System.currentTimeMillis() - start
        )

        var watchPageUrl = targetPage
        if (query.isTv) {
            val detailRes = ProviderUtils.executeGet(targetPage, headers, cancelToken)
            if (detailRes?.isSuccess == true) {
                val dDoc = Jsoup.parse(detailRes.body, detailRes.finalUrl.ifBlank { baseUrl })
                val epLinks = dDoc.select("ul.list-ep a[href], .episodes a[href], a[href*='episode'], a[href*='الحلقة']")
                val matchedEp = epLinks.firstOrNull { a ->
                    val txt = "${a.text()} ${a.attr("title")} ${a.attr("href")}"
                    Regex("""(?:الحلقة|ep|episode)?\s*0*${query.episode}(?!\d)""", RegexOption.IGNORE_CASE).containsMatchIn(txt)
                }
                if (matchedEp != null) {
                    watchPageUrl = ProviderUtils.normalizeUrl(matchedEp.attr("href"), baseUrl)
                }
            }
        }

        val watchRes = ProviderUtils.executeGet(watchPageUrl, headers, cancelToken)
            ?: return ProviderResult(providerId, ProviderStatus.ERROR, emptyList(), "تعذر تحميل صفحة المشاهدة", System.currentTimeMillis() - start)

        if (!watchRes.isSuccess) {
            return ProviderResult(providerId, ProviderStatus.ERROR, emptyList(), "تعذر الوصول إلى المصدر (${watchRes.code})", System.currentTimeMillis() - start)
        }

        val streams = extractServers(watchRes.body, watchPageUrl, headers, cancelToken)
        val status = if (streams.isNotEmpty()) ProviderStatus.READY else ProviderStatus.EMPTY
        val msg = if (streams.isNotEmpty()) "" else "لم تُستخرج روابط مشاهدة من قصة عشق"
        return ProviderResult(providerId, status, streams, msg, System.currentTimeMillis() - start)
    }

    private fun extractServers(
        html: String,
        pageUrl: String,
        headers: Map<String, String>,
        cancelToken: CancelToken
    ): List<StreamSourceItem> {
        val doc = Jsoup.parse(html, pageUrl)
        val seenUrls = LinkedHashSet<String>()
        val results = ArrayList<StreamSourceItem>()

        fun addStream(rawUrl: String, label: String, referer: String, hint: String = "") {
            val url = ProviderUtils.normalizeUrl(rawUrl, pageUrl)
            if (url.isBlank() || ProviderUtils.isBlockedAdUrl(url) || !seenUrls.add(url)) return
            val type = ProviderUtils.detectPlaybackType(url, hint)
            val quality = ProviderUtils.parseQualityFromText("$label $url")
            results.add(
                StreamSourceItem(
                    providerId = providerId,
                    serverLabel = label.ifBlank { "قصة عشق ${results.size + 1}" },
                    url = url,
                    quality = quality,
                    playbackType = type,
                    userAgent = ProviderUtils.DESKTOP_UA,
                    referer = referer.ifBlank { "$baseUrl/" },
                    origin = ProviderUtils.originOf(referer.ifBlank { baseUrl })
                )
            )
        }

        // 1. Direct media URLs in main page or packed JS
        ProviderUtils.extractDirectMediaUrls(html, pageUrl).forEachIndexed { idx, u ->
            addStream(u, "قصة عشق مباشر ${idx + 1}", pageUrl)
        }

        // 2. Embeds & Base64 encoded watch buttons (3isk pattern)
        val serverButtons = doc.select("[data-src], [data-url], [data-embed], .serversList li, .watch-servers a, ul.servers li")
        val embedTargets = LinkedHashSet<String>()
        serverButtons.forEach { el ->
            val raw = el.attr("data-src").ifBlank { el.attr("data-url") }.ifBlank { el.attr("data-embed") }.ifBlank { el.attr("href") }
            if (raw.isBlank() || raw == "#") return@forEach
            val decoded = if (!raw.startsWith("http") && !raw.startsWith("/") && raw.length > 16) {
                ProviderUtils.decodeBase64Safe(raw).ifBlank { raw }
            } else raw
            val norm = ProviderUtils.normalizeUrl(decoded, pageUrl)
            if (norm.isNotBlank() && !ProviderUtils.isBlockedAdUrl(norm)) embedTargets.add(norm)
        }

        ProviderUtils.extractIframeUrls(html, pageUrl).forEach { embedTargets.add(it) }

        // 3. Process top embed servers (bounded to stay fast)
        embedTargets.take(6).forEachIndexed { idx, embedUrl ->
            if (cancelToken.isCancelled()) return@forEachIndexed
            val direct = ProviderUtils.detectPlaybackType(embedUrl)
            if (direct != PlaybackType.EMBED) {
                addStream(embedUrl, "قصة عشق ${idx + 1}", pageUrl)
                return@forEachIndexed
            }

            if (embedUrl.contains("3esk.onl/embed", true) || embedUrl.contains("embed", true)) {
                val embedRes = ProviderUtils.executeGet(
                    embedUrl,
                    headers + ("Referer" to pageUrl),
                    cancelToken
                )
                if (embedRes?.isSuccess == true) {
                    val media = ProviderUtils.extractDirectMediaUrls(embedRes.body, embedUrl)
                    if (media.isNotEmpty()) {
                        media.take(2).forEach { m ->
                            addStream(m, "قصة عشق سيرفر ${idx + 1}", embedUrl)
                        }
                        return@forEachIndexed
                    }
                    // Check nested iframe inside 3isk embed wrapper
                    ProviderUtils.extractIframeUrls(embedRes.body, embedUrl).take(2).forEach { inner ->
                        addStream(inner, "قصة عشق سيرفر ${idx + 1}", embedUrl)
                    }
                    return@forEachIndexed
                }
            }
            addStream(embedUrl, "قصة عشق سيرفر ${idx + 1}", pageUrl)
        }

        return results
    }
}

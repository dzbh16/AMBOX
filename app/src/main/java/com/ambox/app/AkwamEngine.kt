package com.ambox.app

import org.jsoup.Jsoup

/**
 * Independent Akwam (أكوام) engine ported from Akwam.zip (com.akwam.Akwam).
 * Supports safe domain update via redirect, movie/series/season/episode matching,
 * /watch/ & /download/ resolution, and direct MP4/HLS video source extraction.
 */
class AkwamEngine : VodProviderEngine {
    override val providerId: ProviderId = ProviderId.AKWAM

    @Volatile
    private var activeBaseUrl: String = "https://akwam.ss"

    override val baseUrl: String
        get() = activeBaseUrl

    override suspend fun resolveStreams(query: TitleQuery, cancelToken: CancelToken): ProviderResult {
        val start = System.currentTimeMillis()
        if (cancelToken.isCancelled()) {
            return ProviderResult(providerId, ProviderStatus.ERROR, emptyList(), "تم الإلغاء", 0L)
        }

        val candidates = listOf(query.origTitle, query.title)
            .map { ProviderUtils.cleanTitleForSearch(it) }
            .filter { it.length >= 2 }
            .distinct()

        if (candidates.isEmpty()) {
            return ProviderResult(providerId, ProviderStatus.EMPTY, emptyList(), "عنوان غير صالح للبحث", 0L)
        }

        val headers = mapOf(
            "User-Agent" to ProviderUtils.DESKTOP_UA,
            "Referer" to "$activeBaseUrl/"
        )

        var bestUrl: String? = null
        var bestScore = 0

        for (q in candidates) {
            if (cancelToken.isCancelled()) break
            val searchUrl = "$activeBaseUrl/search?q=${ProviderUtils.urlEncode(q)}"
            val res = ProviderUtils.executeGet(searchUrl, headers, cancelToken) ?: continue
            if (!res.isSuccess || res.body.isBlank()) continue

            // Safe domain update when Akwam redirects to a new working domain
            val resolvedOrigin = ProviderUtils.originOf(res.finalUrl)
            if (resolvedOrigin.startsWith("https://", true) && resolvedOrigin.contains("akwam", true)) {
                activeBaseUrl = resolvedOrigin
            }

            val doc = Jsoup.parse(res.body, res.finalUrl.ifBlank { activeBaseUrl })
            val items = doc.select("div.entry-box a.box[href], div.entry-box h3 a[href], .entry-title a[href]")
            for (el in items) {
                val href = ProviderUtils.normalizeUrl(el.attr("href"), activeBaseUrl)
                val title = (el.attr("title").ifBlank { el.text() }).trim()
                if (href.isBlank() || title.length < 2) continue
                if (query.isTv && href.contains("/movie/", true)) continue
                if (!query.isTv && href.contains("/series/", true)) continue
                val score = ProviderUtils.titleMatchScore(q, title)
                if (score > bestScore && score >= 40) {
                    bestScore = score
                    bestUrl = href
                }
            }
            if (bestScore >= 80) break
        }

        val detailUrl = bestUrl ?: return ProviderResult(
            providerId,
            ProviderStatus.EMPTY,
            emptyList(),
            "غير متوفر في أكوام",
            System.currentTimeMillis() - start
        )

        val detailRes = ProviderUtils.executeGet(detailUrl, headers, cancelToken)
            ?: return ProviderResult(providerId, ProviderStatus.ERROR, emptyList(), "تعذر تحميل صفحة العمل في أكوام", System.currentTimeMillis() - start)

        val dDoc = Jsoup.parse(detailRes.body, detailRes.finalUrl.ifBlank { activeBaseUrl })
        var targetPageUrl = detailRes.finalUrl.ifBlank { detailUrl }
        var targetDoc = dDoc

        if (query.isTv) {
            val epLinks = dDoc.select("div.bg-primary2 a[href*='/episode/'], a[href*='/episode/']")
            val matched = epLinks.firstOrNull { a ->
                val txt = "${a.text()} ${a.attr("title")} ${a.attr("href")}"
                Regex("""(?:الحلقة|ep|episode)?\s*0*${query.episode}(?!\d)""", RegexOption.IGNORE_CASE).containsMatchIn(txt)
            } ?: epLinks.firstOrNull()
            if (matched != null) {
                targetPageUrl = ProviderUtils.normalizeUrl(matched.attr("href"), activeBaseUrl)
                val epRes = ProviderUtils.executeGet(targetPageUrl, headers + ("Referer" to detailUrl), cancelToken)
                if (epRes?.isSuccess == true) {
                    targetDoc = Jsoup.parse(epRes.body, epRes.finalUrl.ifBlank { activeBaseUrl })
                }
            }
        }

        val streams = ArrayList<StreamSourceItem>()
        val seen = LinkedHashSet<String>()

        fun addStream(raw: String, label: String, referer: String, qualityHint: String = "") {
            val url = ProviderUtils.normalizeUrl(raw, activeBaseUrl)
            if (url.isBlank() || ProviderUtils.isBlockedAdUrl(url) || !seen.add(url)) return
            val quality = ProviderUtils.parseQualityFromText("$qualityHint $label $url")
            val type = ProviderUtils.detectPlaybackType(url)
            streams.add(
                StreamSourceItem(
                    providerId = providerId,
                    serverLabel = label.ifBlank { "أكوام ${streams.size + 1}" },
                    url = url,
                    quality = quality,
                    playbackType = type,
                    userAgent = ProviderUtils.DESKTOP_UA,
                    referer = referer.ifBlank { "$activeBaseUrl/" },
                    origin = ProviderUtils.originOf(referer.ifBlank { activeBaseUrl })
                )
            )
        }

        // Extract /watch/ links with quality tabs
        val watchLinks = targetDoc.select("a.link-show[href], a[href*='/watch/']")
            .map { a ->
                val href = ProviderUtils.normalizeUrl(a.attr("href"), activeBaseUrl)
                val qText = a.closest("div.tab-content")?.id() ?: a.text()
                href to qText
            }
            .distinctBy { it.first }
            .take(5)

        for ((watchHref, qHint) in watchLinks) {
            if (cancelToken.isCancelled()) break
            val wRes = ProviderUtils.executeGet(watchHref, headers + ("Referer" to targetPageUrl), cancelToken) ?: continue
            if (!wRes.isSuccess) continue
            val wDoc = Jsoup.parse(wRes.body, wRes.finalUrl.ifBlank { activeBaseUrl })
            val sources = wDoc.select("video source[src], video[src]")
            sources.forEach { s ->
                val src = s.attr("src")
                val size = s.attr("size").takeIf { it.isNotBlank() }?.let { "${it}p" } ?: qHint
                addStream(src, "أكوام $size", wRes.finalUrl.ifBlank { watchHref }, size)
            }
            ProviderUtils.extractDirectMediaUrls(wRes.body, wRes.finalUrl).forEach { u ->
                addStream(u, "أكوام ${ProviderUtils.parseQualityFromText(qHint)}", wRes.finalUrl.ifBlank { watchHref }, qHint)
            }
        }

        // Fallback: direct media or iframes on page
        if (streams.isEmpty()) {
            ProviderUtils.extractDirectMediaUrls(targetDoc.outerHtml(), targetPageUrl).forEachIndexed { idx, u ->
                addStream(u, "أكوام مباشر ${idx + 1}", targetPageUrl)
            }
            ProviderUtils.extractIframeUrls(targetDoc.outerHtml(), targetPageUrl).take(4).forEachIndexed { idx, u ->
                addStream(u, "أكوام سيرفر ${idx + 1}", targetPageUrl)
            }
        }

        val status = if (streams.isNotEmpty()) ProviderStatus.READY else ProviderStatus.EMPTY
        val msg = if (streams.isNotEmpty()) "" else "لم تُستخرج روابط مشاهدة من أكوام"
        return ProviderResult(providerId, status, streams, msg, System.currentTimeMillis() - start)
    }
}

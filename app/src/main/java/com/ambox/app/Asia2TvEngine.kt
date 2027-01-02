package com.ambox.app

import org.jsoup.Jsoup

/**
 * Independent Asia2TV (آسيا تو تي في) engine ported from Aia2tv 2.zip (com.asia2tv.Asia2tv).
 * Handles Asian drama search, episode matching, Packer JS deobfuscation, quality parsing,
 * and per-server Referer headers.
 */
class Asia2TvEngine : VodProviderEngine {
    override val providerId: ProviderId = ProviderId.ASIA2TV
    override val baseUrl: String = "https://ww1.asia2tv.pw"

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
            val items = doc.select("div.postmovie a[href], article a[href], .box-title a[href], h3 a[href], h2 a[href]")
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
            "غير متوفر في آسيا تو تي في",
            System.currentTimeMillis() - start
        )

        var watchUrl = targetPage
        if (query.isTv) {
            val detailRes = ProviderUtils.executeGet(targetPage, headers, cancelToken)
            if (detailRes?.isSuccess == true) {
                val dDoc = Jsoup.parse(detailRes.body, detailRes.finalUrl.ifBlank { baseUrl })
                val epLinks = dDoc.select("div.loop-episode a[href], .episodes-list a[href], a[href*='episode'], a[href*='الحلقة']")
                val matched = epLinks.firstOrNull { a ->
                    val txt = "${a.text()} ${a.attr("title")} ${a.attr("href")}"
                    Regex("""(?:الحلقة|ep|episode)?\s*0*${query.episode}(?!\d)""", RegexOption.IGNORE_CASE).containsMatchIn(txt)
                }
                if (matched != null) {
                    watchUrl = ProviderUtils.normalizeUrl(matched.attr("href"), baseUrl)
                }
            }
        }

        val watchRes = ProviderUtils.executeGet(watchUrl, headers, cancelToken)
            ?: return ProviderResult(providerId, ProviderStatus.ERROR, emptyList(), "تعذر تحميل صفحة المشاهدة", System.currentTimeMillis() - start)

        if (!watchRes.isSuccess) {
            return ProviderResult(providerId, ProviderStatus.ERROR, emptyList(), "تعذر الوصول إلى المصدر (${watchRes.code})", System.currentTimeMillis() - start)
        }

        val streams = extractServers(watchRes.body, watchUrl, headers, cancelToken)
        val status = if (streams.isNotEmpty()) ProviderStatus.READY else ProviderStatus.EMPTY
        val msg = if (streams.isNotEmpty()) "" else "لم تُستخرج روابط مشاهدة من آسيا تو تي في"
        return ProviderResult(providerId, status, streams, msg, System.currentTimeMillis() - start)
    }

    private fun extractServers(
        html: String,
        pageUrl: String,
        headers: Map<String, String>,
        cancelToken: CancelToken
    ): List<StreamSourceItem> {
        val doc = Jsoup.parse(html, pageUrl)
        val seen = LinkedHashSet<String>()
        val results = ArrayList<StreamSourceItem>()

        fun addStream(raw: String, label: String, referer: String) {
            val url = ProviderUtils.normalizeUrl(raw, pageUrl)
            if (url.isBlank() || ProviderUtils.isBlockedAdUrl(url) || !seen.add(url)) return
            val type = ProviderUtils.detectPlaybackType(url)
            val quality = ProviderUtils.parseQualityFromText("$label $url")
            results.add(
                StreamSourceItem(
                    providerId = providerId,
                    serverLabel = label.ifBlank { "آسيا تو تي في ${results.size + 1}" },
                    url = url,
                    quality = quality,
                    playbackType = type,
                    userAgent = ProviderUtils.DESKTOP_UA,
                    referer = referer.ifBlank { "$baseUrl/" },
                    origin = ProviderUtils.originOf(referer.ifBlank { baseUrl })
                )
            )
        }

        ProviderUtils.extractDirectMediaUrls(html, pageUrl).forEachIndexed { idx, u ->
            addStream(u, "آسيا تو تي في مباشر ${idx + 1}", pageUrl)
        }

        val serverBtns = doc.select("ul.server-list-menu li, li[data-server], [data-src], [data-embed]")
        val embeds = LinkedHashSet<String>()
        serverBtns.forEach { el ->
            val raw = el.attr("data-server").ifBlank { el.attr("data-src") }.ifBlank { el.attr("data-embed") }
            val norm = ProviderUtils.normalizeUrl(raw, pageUrl)
            if (norm.isNotBlank() && !ProviderUtils.isBlockedAdUrl(norm)) embeds.add(norm)
        }
        ProviderUtils.extractIframeUrls(html, pageUrl).forEach { embeds.add(it) }

        embeds.take(6).forEachIndexed { idx, embedUrl ->
            if (cancelToken.isCancelled()) return@forEachIndexed
            if (ProviderUtils.detectPlaybackType(embedUrl) != PlaybackType.EMBED) {
                addStream(embedUrl, "آسيا تو تي في ${idx + 1}", pageUrl)
                return@forEachIndexed
            }
            val embRes = ProviderUtils.executeGet(embedUrl, headers + ("Referer" to pageUrl), cancelToken)
            if (embRes?.isSuccess == true) {
                val media = ProviderUtils.extractDirectMediaUrls(embRes.body, embedUrl)
                if (media.isNotEmpty()) {
                    media.take(2).forEach { addStream(it, "آسيا تو تي في سيرفر ${idx + 1}", embedUrl) }
                    return@forEachIndexed
                }
            }
            addStream(embedUrl, "آسيا تو تي في سيرفر ${idx + 1}", pageUrl)
        }

        return results
    }
}

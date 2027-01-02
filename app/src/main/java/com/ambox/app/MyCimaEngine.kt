package com.ambox.app

import org.jsoup.Jsoup

/**
 * Independent MyCima / WeCima (ماي سيما) engine ported from MyCimaProvider.zip
 * (MyCimaProvider.kt + Extractor.kt helpers).
 * Handles search, movie/series/anime matching, season/episode parsing,
 * WeCima custom Base64/hex URL decoding, and multi-host extractor resolution.
 */
class MyCimaEngine : VodProviderEngine {
    override val providerId: ProviderId = ProviderId.MYCIMA
    override val baseUrl: String = "https://mycima.recipes"

    private val streamWishPreferredDomains = listOf("streamwish.to", "wishembed.pro", "awish.pro")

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
            "Referer" to "$baseUrl/"
        )

        var bestUrl: String? = null
        var bestScore = 0

        for (q in candidates) {
            if (cancelToken.isCancelled()) break
            val searchUrl = "$baseUrl/search/${ProviderUtils.urlEncode(q)}/"
            val res = ProviderUtils.executeGet(searchUrl, headers, cancelToken) ?: continue
            if (!res.isSuccess || res.body.isBlank()) continue

            val doc = Jsoup.parse(res.body, res.finalUrl.ifBlank { baseUrl })
            val cards = doc.select("div.GridItem a[href], div.Thumb--GridItem a[href], a[title][href]")
            for (el in cards) {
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

        val itemUrl = bestUrl ?: return ProviderResult(
            providerId,
            ProviderStatus.EMPTY,
            emptyList(),
            "غير متوفر في MyCima",
            System.currentTimeMillis() - start
        )

        val detailRes = ProviderUtils.executeGet(itemUrl, headers, cancelToken)
            ?: return ProviderResult(providerId, ProviderStatus.ERROR, emptyList(), "تعذر تحميل تفاصيل العمل", System.currentTimeMillis() - start)

        var watchUrl = detailRes.finalUrl.ifBlank { itemUrl }
        var watchHtml = detailRes.body

        if (query.isTv) {
            val dDoc = Jsoup.parse(watchHtml, watchUrl)
            // Attempt season match if multiple seasons exist
            val seasonLinks = dDoc.select("div.List--Seasons--Episodes a[href]")
            var seasonHtml = watchHtml
            var seasonBase = watchUrl
            if (seasonLinks.isNotEmpty()) {
                val sLink = seasonLinks.firstOrNull { a ->
                    Regex("""(?:موسم|season)\s*0*${query.season}(?!\d)""", RegexOption.IGNORE_CASE).containsMatchIn(a.text())
                }
                if (sLink != null) {
                    val sUrl = ProviderUtils.normalizeUrl(sLink.attr("href"), baseUrl)
                    val sRes = ProviderUtils.executeGet(sUrl, headers + ("Referer" to watchUrl), cancelToken)
                    if (sRes?.isSuccess == true) {
                        seasonHtml = sRes.body
                        seasonBase = sRes.finalUrl.ifBlank { sUrl }
                    }
                }
            }

            val sDoc = Jsoup.parse(seasonHtml, seasonBase)
            val epLinks = sDoc.select("div.Episodes--Seasons--Episodes a[href], a[href*='/watch/']")
            val matched = epLinks.firstOrNull { a ->
                val txt = "${a.text()} ${a.attr("title")} ${a.attr("href")}"
                Regex("""(?:الحلقة|ep|episode)?\s*0*${query.episode}(?!\d)""", RegexOption.IGNORE_CASE).containsMatchIn(txt)
            }
            if (matched != null) {
                val epUrl = ProviderUtils.normalizeUrl(matched.attr("href"), baseUrl)
                val epRes = ProviderUtils.executeGet(epUrl, headers + ("Referer" to seasonBase), cancelToken)
                if (epRes?.isSuccess == true) {
                    watchUrl = epRes.finalUrl.ifBlank { epUrl }
                    watchHtml = epRes.body
                }
            }
        }

        val streams = extractServers(watchHtml, watchUrl, headers, cancelToken)
        val status = if (streams.isNotEmpty()) ProviderStatus.READY else ProviderStatus.EMPTY
        val msg = if (streams.isNotEmpty()) "" else "لم تُستخرج روابط مشاهدة من MyCima"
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

        fun addStream(raw: String, label: String, referer: String, qualityHint: String = "") {
            val decoded = ProviderUtils.decodeWecimaUrl(raw)
            val url = ProviderUtils.normalizeUrl(decoded, pageUrl)
            if (url.isBlank() || ProviderUtils.isBlockedAdUrl(url) || !seen.add(url)) return
            val type = ProviderUtils.detectPlaybackType(url)
            val quality = ProviderUtils.parseQualityFromText("$qualityHint $label $url")
            results.add(
                StreamSourceItem(
                    providerId = providerId,
                    serverLabel = label.ifBlank { "MyCima ${results.size + 1}" },
                    url = url,
                    quality = quality,
                    playbackType = type,
                    userAgent = ProviderUtils.DESKTOP_UA,
                    referer = referer.ifBlank { "$baseUrl/" },
                    origin = ProviderUtils.originOf(referer.ifBlank { baseUrl })
                )
            )
        }

        // Direct / packed / hex-escaped media URLs
        ProviderUtils.extractDirectMediaUrls(html, pageUrl).forEachIndexed { idx, u ->
            addStream(u, "MyCima مباشر ${idx + 1}", pageUrl)
        }

        val serverBtns = doc.select("ul.WatchServersList li btn[data-url], ul.WatchServersList li[data-url], .WatchServersList btn[data-url], btn[data-url]")
        val targets = LinkedHashSet<Pair<String, String>>()
        serverBtns.forEach { el ->
            val raw = el.attr("data-url")
            if (raw.isBlank()) return@forEach
            val decoded = ProviderUtils.decodeWecimaUrl(raw)
            val label = el.text().trim().ifBlank { "سيرفر" }
            if (decoded.isNotBlank()) targets.add(decoded to label)
        }

        ProviderUtils.extractIframeUrls(html, pageUrl).forEachIndexed { i, u ->
            targets.add(u to "سيرفر ${i + 1}")
        }

        targets.take(7).forEach { (rawUrl, label) ->
            if (cancelToken.isCancelled()) return@forEach
            val norm = normalizeStreamWishHost(ProviderUtils.normalizeUrl(rawUrl, pageUrl))
            if (norm.isBlank()) return@forEach

            if (ProviderUtils.detectPlaybackType(norm) != PlaybackType.EMBED) {
                addStream(norm, "MyCima · $label", pageUrl, label)
                return@forEach
            }

            // Try extracting direct m3u8/mp4 from common embed pages (govid, hgcloud, streamwish, etc.)
            val embRes = ProviderUtils.executeGet(norm, headers + ("Referer" to pageUrl), cancelToken)
            if (embRes?.isSuccess == true) {
                val direct = ProviderUtils.extractDirectMediaUrls(embRes.body, norm)
                if (direct.isNotEmpty()) {
                    direct.take(2).forEach { m ->
                        addStream(m, "MyCima · $label", norm, label)
                    }
                    return@forEach
                }
            }
            addStream(norm, "MyCima · $label", pageUrl, label)
        }

        return results
    }

    private fun normalizeStreamWishHost(url: String): String {
        val low = url.lowercase()
        val isWish = listOf("streamwish", "swish", "filelions", "flaswish").any { low.contains(it) }
        if (!isWish) return url
        return try {
            val uri = java.net.URI(url)
            val path = uri.rawPath.orEmpty()
            val query = uri.rawQuery?.let { "?$it" }.orEmpty()
            "https://${streamWishPreferredDomains.first()}$path$query"
        } catch (_: Exception) {
            url
        }
    }
}

package com.ambox.app

import org.jsoup.Jsoup

/**
 * Independent Anime4Up (أنمي فور أب) engine ported from Anime4up.zip
 * (anime4up.kt + UniversalExtractor.kt + megaextractor.kt helpers).
 * Handles anime search, episode matching, Base64 server lists, Megabox/VNX hosts,
 * and proper per-server headers/referer.
 */
class Anime4UpEngine : VodProviderEngine {
    override val providerId: ProviderId = ProviderId.ANIME4UP
    override val baseUrl: String = "https://w1.anime4up.rest"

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
            val searchUrl = "$baseUrl/?search_param=animes&s=${ProviderUtils.urlEncode(q)}"
            val res = ProviderUtils.executeGet(searchUrl, headers, cancelToken) ?: continue
            if (!res.isSuccess || res.body.isBlank()) continue

            val doc = Jsoup.parse(res.body, res.finalUrl.ifBlank { baseUrl })
            val items = doc.select("div.anime-card-container a[href], div.anime-card-title h3 a[href], .anime-card-details a[href]")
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

        val animeUrl = bestUrl ?: return ProviderResult(
            providerId,
            ProviderStatus.EMPTY,
            emptyList(),
            "غير متوفر في Anime4Up",
            System.currentTimeMillis() - start
        )

        val detailRes = ProviderUtils.executeGet(animeUrl, headers, cancelToken)
            ?: return ProviderResult(providerId, ProviderStatus.ERROR, emptyList(), "تعذر تحميل صفحة الأنمي", System.currentTimeMillis() - start)

        val dDoc = Jsoup.parse(detailRes.body, detailRes.finalUrl.ifBlank { baseUrl })
        val epLinks = dDoc.select("div.episodes-list-content a[href], div.episodes-card-title h3 a[href], a[href*='/episode/']")
        var watchUrl = animeUrl
        if (epLinks.isNotEmpty()) {
            val matched = if (query.isTv) {
                epLinks.firstOrNull { a ->
                    val txt = "${a.text()} ${a.attr("title")} ${a.attr("href")}"
                    Regex("""(?:الحلقة|ep|episode|-)?\s*0*${query.episode}(?!\d)""", RegexOption.IGNORE_CASE).containsMatchIn(txt)
                }
            } else {
                epLinks.firstOrNull()
            }
            if (matched != null) {
                watchUrl = ProviderUtils.normalizeUrl(matched.attr("href"), baseUrl)
            }
        }

        val watchRes = ProviderUtils.executeGet(watchUrl, headers + ("Referer" to animeUrl), cancelToken)
            ?: return ProviderResult(providerId, ProviderStatus.ERROR, emptyList(), "تعذر تحميل حلقة الأنمي", System.currentTimeMillis() - start)

        if (watchRes.code == 403 || watchRes.body.contains("cf-browser-verification", true)) {
            return ProviderResult(
                providerId,
                ProviderStatus.ERROR,
                emptyList(),
                "المصدر يطلب تحقق Cloudflare حاليًا",
                System.currentTimeMillis() - start
            )
        }

        val streams = extractServers(watchRes.body, watchUrl, headers, cancelToken)
        val status = if (streams.isNotEmpty()) ProviderStatus.READY else ProviderStatus.EMPTY
        val msg = if (streams.isNotEmpty()) "" else "لم تُستخرج روابط مشاهدة من Anime4Up"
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
            val url = ProviderUtils.normalizeUrl(raw, pageUrl)
            if (url.isBlank() || ProviderUtils.isBlockedAdUrl(url) || !seen.add(url)) return
            val quality = ProviderUtils.parseQualityFromText("$qualityHint $label $url")
            val type = ProviderUtils.detectPlaybackType(url)
            results.add(
                StreamSourceItem(
                    providerId = providerId,
                    serverLabel = label.ifBlank { "Anime4Up ${results.size + 1}" },
                    url = url,
                    quality = quality,
                    playbackType = type,
                    userAgent = ProviderUtils.DESKTOP_UA,
                    referer = referer.ifBlank { "$baseUrl/" },
                    origin = ProviderUtils.originOf(referer.ifBlank { baseUrl })
                )
            )
        }

        val candidateEmbeds = LinkedHashSet<Pair<String, String>>()

        // Watch server list (Base64 encoded data-ep-url / data-watch)
        doc.select("ul#episode-servers li a, a[data-ep-url], [data-watch], .watch-servers li a").forEach { el ->
            val label = el.text().trim().ifBlank { "سيرفر" }
            val rawAttr = el.attr("data-ep-url").ifBlank { el.attr("data-watch") }.ifBlank { el.attr("href") }
            if (rawAttr.isBlank() || rawAttr == "#") return@forEach
            val decoded = if (!rawAttr.startsWith("http") && !rawAttr.startsWith("/")) {
                ProviderUtils.decodeBase64Safe(rawAttr).ifBlank { rawAttr }
            } else rawAttr
            val norm = ProviderUtils.normalizeUrl(decoded, pageUrl)
            if (norm.isNotBlank() && !ProviderUtils.isBlockedAdUrl(norm)) {
                candidateEmbeds.add(norm to label)
            }
        }

        ProviderUtils.extractIframeUrls(html, pageUrl).forEachIndexed { i, u ->
            candidateEmbeds.add(u to "سيرفر ${i + 1}")
        }

        candidateEmbeds.take(8).forEach { (embedUrl, label) ->
            if (cancelToken.isCancelled()) return@forEach
            val low = embedUrl.lowercase()

            // Megabox / VNX / common anime hosts extractor path
            when {
                ProviderUtils.detectPlaybackType(embedUrl) != PlaybackType.EMBED -> {
                    addStream(embedUrl, "Anime4Up · $label", pageUrl, label)
                }
                low.contains("megabox") || low.contains("vnx") || low.contains("mega") || low.contains("mp4upload") || low.contains("vidmoly") -> {
                    val embRes = ProviderUtils.executeGet(
                        embedUrl,
                        headers + ("Referer" to pageUrl),
                        cancelToken
                    )
                    if (embRes?.isSuccess == true) {
                        val media = ProviderUtils.extractDirectMediaUrls(embRes.body, embedUrl)
                        if (media.isNotEmpty()) {
                            media.take(2).forEach { m ->
                                addStream(m, "Anime4Up · $label", embedUrl, label)
                            }
                            return@forEach
                        }
                    }
                    addStream(embedUrl, "Anime4Up · $label", pageUrl, label)
                }
                else -> {
                    addStream(embedUrl, "Anime4Up · $label", pageUrl, label)
                }
            }
        }

        return results
    }
}

package com.ambox.app

import android.content.Intent
import android.net.Uri
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

class WebAppInterface(
    private val activity: MainActivity,
    private val webView: WebView,
    private val engine: OscarEngine,
    private val router: SmartServerRouter,
    private val yacineEngine: YacineEngine
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun deliverCallback(callbackName: String, jsonResult: String) {
        if (callbackName.isBlank()) return
        val escaped = JSONObject.quote(jsonResult)
        activity.runOnUiThread {
            webView.evaluateJavascript(
                "if (window['$callbackName']) { window['$callbackName']($escaped); }",
                null
            )
        }
    }

    private fun callJsFunction(fnName: String, arg: String) {
        val escaped = JSONObject.quote(arg)
        activity.runOnUiThread {
            webView.evaluateJavascript(
                "if (typeof window.$fnName === 'function') { window.$fnName($escaped); }",
                null
            )
        }
    }

    // ==================== Yacine TV & Live Matches Bridge ====================


    // ==================== Real Working Oscar Live Channels & Matches Bridge ====================

    @JavascriptInterface
    fun getLiveChannelsGroupedAsync(callbackName: String) {
        scope.launch {
            val result = try {
                engine.getAllChannelsGroupedJson()
            } catch (e: Exception) {
                JSONObject()
                    .put("status", "error")
                    .put("message", e.message ?: "error")
                    .put("categories", org.json.JSONArray())
                    .put("channels", org.json.JSONArray())
                    .toString()
            }
            deliverCallback(callbackName, result)
        }
    }

    @JavascriptInterface
    fun getLiveMatchesAsync(dateOffsetDays: Int, callbackName: String) {
        scope.launch {
            val result = try {
                engine.getMatchesByOffsetJson(dateOffsetDays)
            } catch (e: Exception) {
                JSONObject()
                    .put("status", "error")
                    .put("message", e.message ?: "error")
                    .put("matches", org.json.JSONArray())
                    .toString()
            }
            deliverCallback(callbackName, result)
        }
    }

    @JavascriptInterface
    fun getYacineHomeAsync(forceRefresh: Boolean, callbackName: String) {
        scope.launch {
            val result = try {
                yacineEngine.getHomeJson(forceRefresh)
            } catch (e: Exception) {
                JSONObject()
                    .put("status", "error")
                    .put("message", e.message ?: "error")
                    .put("categories", org.json.JSONArray())
                    .toString()
            }
            deliverCallback(callbackName, result)
        }
    }

    @JavascriptInterface
    fun getYacineChannelStreamsAsync(channelId: String, callbackName: String) {
        scope.launch {
            val result = try {
                yacineEngine.getChannelStreamsJson(channelId)
            } catch (e: Exception) {
                JSONObject()
                    .put("status", "error")
                    .put("message", e.message ?: "error")
                    .put("streams", org.json.JSONArray())
                    .toString()
            }
            deliverCallback(callbackName, result)
        }
    }

    @JavascriptInterface
    fun getMatchesScheduleAsync(dateOffsetDays: Int, callbackName: String) {
        scope.launch {
            val result = try {
                yacineEngine.getMatchesScheduleJson(dateOffsetDays)
            } catch (e: Exception) {
                JSONObject()
                    .put("status", "error")
                    .put("message", e.message ?: "error")
                    .put("matches", org.json.JSONArray())
                    .toString()
            }
            deliverCallback(callbackName, result)
        }
    }

    // ==================== Rewarded Ads Gate (Multi-Tier Waterfall) ====================

    @JavascriptInterface
    fun watchAdToUnlockMovie(movieId: String) {
        activity.showRewardedAdToUnlock(
            movieId = movieId,
            onUnlocked = {
                callJsFunction("onMovieUnlocked", movieId)
            },
            onNotCompleted = {
                Toast.makeText(
                    activity,
                    "يجب إكمال الإعلان حتى النهاية لفتح المشاهدة",
                    Toast.LENGTH_LONG
                ).show()
                callJsFunction("onAdNotCompleted", movieId)
            },
            onAdBlocked = {
                callJsFunction("onAdBlockerDetected", movieId)
            }
        )
    }

    @JavascriptInterface
    fun checkAdBlockerAsync(callbackName: String) {
        scope.launch {
            val blocked = activity.isAdBlockerActive()
            deliverCallback(callbackName, JSONObject().put("blocked", blocked).toString())
        }
    }

    // ==================== Smart Multi-Provider Router ====================


    /**
     * Progressive streaming resolver: pushes each provider's servers to JS
     * immediately as it finishes instead of waiting for the slowest site.
     */
    @JavascriptInterface
    fun cancelSmartServers() {
        router.cancelActiveSearch()
    }

    @JavascriptInterface
    fun getRegisteredProviders(): String {
        return router.getRegisteredProvidersJson()
    }

    @JavascriptInterface
    fun resolveSmartServersStreamAsync(
        title: String,
        origTitle: String,
        isTv: Boolean,
        season: Int,
        episode: Int,
        categoryHint: String,
        origLang: String,
        callbackName: String
    ) {
        scope.launch {
            try {
                router.resolveSmartServersProgressive(
                    title = title,
                    origTitle = origTitle,
                    isTv = isTv,
                    season = season,
                    episode = episode,
                    categoryHint = categoryHint,
                    origLang = origLang,
                    onBatch = { jsonBatch ->
                        deliverCallback(callbackName, jsonBatch)
                    }
                )
            } catch (_: Exception) {
                deliverCallback(
                    callbackName,
                    JSONObject()
                        .put("status", "error")
                        .put("done", true)
                        .put("links", org.json.JSONArray())
                        .toString()
                )
            }
        }
    }

    @JavascriptInterface
    fun resolveSmartServersAsync(
        title: String,
        origTitle: String,
        isTv: Boolean,
        season: Int,
        episode: Int,
        categoryHint: String,
        origLang: String,
        callbackName: String
    ) {
        scope.launch {
            val result = try {
                router.resolveSmartServersJson(
                    title = title,
                    origTitle = origTitle,
                    isTv = isTv,
                    season = season,
                    episode = episode,
                    categoryHint = categoryHint,
                    origLang = origLang
                )
            } catch (e: Exception) {
                JSONObject()
                    .put("status", "error")
                    .put("links", org.json.JSONArray())
                    .toString()
            }
            deliverCallback(callbackName, result)
        }
    }

    @JavascriptInterface
    fun resolveBackupServersAsync(
        title: String,
        origTitle: String,
        isTv: Boolean,
        season: Int,
        episode: Int,
        categoryHint: String,
        origLang: String,
        callbackName: String
    ) {
        scope.launch {
            val result = try {
                router.resolveSmartServersJson(
                    title = title,
                    origTitle = origTitle,
                    isTv = isTv,
                    season = season,
                    episode = episode,
                    categoryHint = categoryHint,
                    origLang = origLang,
                    forceBackupOnly = true
                )
            } catch (_: Exception) {
                JSONObject()
                    .put("status", "error")
                    .put("links", org.json.JSONArray())
                    .toString()
            }
            deliverCallback(callbackName, result)
        }
    }

    // ==================== Oscar Engine Legacy Bridge ====================

    @JavascriptInterface
    fun getHomeAsync(callbackName: String) {
        scope.launch {
            val result = try {
                engine.getHomeDataJson()
            } catch (e: Exception) {
                JSONObject().put("status", "error").put("message", e.message ?: "error").toString()
            }
            deliverCallback(callbackName, result)
        }
    }

    @JavascriptInterface
    fun getCategoryAsync(category: String, page: Int, callbackName: String) {
        scope.launch {
            val result = try {
                engine.getCategoryJson(category, page)
            } catch (e: Exception) {
                JSONObject().put("status", "error").put("message", e.message ?: "error").toString()
            }
            deliverCallback(callbackName, result)
        }
    }

    @JavascriptInterface
    fun searchAsync(query: String, page: Int, callbackName: String) {
        scope.launch {
            val result = try {
                engine.searchJson(query, page)
            } catch (e: Exception) {
                JSONObject().put("status", "error").put("message", e.message ?: "error").toString()
            }
            deliverCallback(callbackName, result)
        }
    }

    @JavascriptInterface
    fun getDetailsAsync(url: String, callbackName: String) {
        scope.launch {
            val result = try {
                engine.getDetailsJson(url)
            } catch (e: Exception) {
                JSONObject().put("status", "error").put("message", e.message ?: "error").toString()
            }
            deliverCallback(callbackName, result)
        }
    }

    @JavascriptInterface
    fun getLinksAsync(url: String, callbackName: String) {
        scope.launch {
            val result = try {
                engine.getLinksJson(url)
            } catch (e: Exception) {
                JSONObject().put("status", "error").put("message", e.message ?: "error").toString()
            }
            deliverCallback(callbackName, result)
        }
    }

    // ==================== Native Player Controls ====================


    /**
     * Plays a real live Start.io Test Ad (setTestAdsEnabled = true) so the user can verify
     * whether ad display/unlock works end-to-end vs. live regional fill rate.
     */
    @JavascriptInterface
    fun watchTestAd() {
        activity.showRealTestAd(
            onUnlocked = {
                callJsFunction("onMovieUnlocked", "test_ad_unlock")
            },
            onError = { err ->
                Toast.makeText(activity, "نتيجة فحص الإعلان: $err", Toast.LENGTH_LONG).show()
            }
        )
    }

    /**
     * Plays a stream while keeping ALL servers available inside the player as 1/2/3/... buttons.
     */
    @JavascriptInterface
    fun playStreamWithServers(serversJson: String, startIndex: Int, title: String) {
        activity.runOnUiThread {
            activity.playStreamWithServers(serversJson, startIndex, title)
        }
    }

    @JavascriptInterface
    fun playStream(url: String, title: String, headersJson: String, type: String) {
        activity.runOnUiThread {
            activity.playStream(url, title, headersJson, type)
        }
    }

    @JavascriptInterface
    fun closePlayer() {
        activity.runOnUiThread {
            activity.closeVideoOverlay()
        }
    }

    @JavascriptInterface
    fun getSettings(): String {
        return engine.getSettingsJson()
    }

    @JavascriptInterface
    fun saveSetting(key: String, value: Boolean) {
        engine.setSetting(key, value)
    }

    @JavascriptInterface
    fun openExternalUrl(url: String) {
        activity.runOnUiThread {
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                activity.startActivity(intent)
            } catch (_: Exception) {
                Toast.makeText(activity, "تعذر فتح الرابط", Toast.LENGTH_SHORT).show()
            }
        }
    }

    @JavascriptInterface
    fun showToast(message: String) {
        activity.runOnUiThread {
            Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
        }
    }
}

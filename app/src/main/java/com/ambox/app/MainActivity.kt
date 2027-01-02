package com.ambox.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import org.json.JSONArray
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.LayerDrawable
import android.view.animation.DecelerateInterpolator
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.startapp.sdk.adsbase.Ad
import com.startapp.sdk.adsbase.StartAppAd
import com.startapp.sdk.adsbase.StartAppSDK
import com.startapp.sdk.adsbase.adlisteners.AdDisplayListener
import com.startapp.sdk.adsbase.adlisteners.AdEventListener
import com.startapp.sdk.adsbase.adlisteners.VideoListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "AMBOX"
        private const val STARTAPP_APP_ID = "211274517"
        private const val CONTROLS_AUTO_HIDE_MS = 6000L
    }

    private lateinit var rootLayout: FrameLayout
    private lateinit var mainWebView: WebView
    private lateinit var oscarEngine: OscarEngine
    private lateinit var smartRouter: SmartServerRouter
    private lateinit var yacineEngine: YacineEngine

    // Multi-tier Start.io Ad Waterfall state
    private val adHandler = Handler(Looper.getMainLooper())
    private val adModesWaterfall = listOf(
        StartAppAd.AdMode.REWARDED_VIDEO,
        StartAppAd.AdMode.VIDEO,
        StartAppAd.AdMode.FULLPAGE,
        StartAppAd.AdMode.AUTOMATIC
    )
    private var currentAd: StartAppAd? = null
    private var currentAdMode: StartAppAd.AdMode? = null
    @Volatile private var isAdReady = false
    @Volatile private var isAdLoading = false
    private var adRetryCount = 0

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Intro splash video overlay
    private var splashOverlay: FrameLayout? = null
    private var splashVideoView: VideoView? = null
    private val splashHandler = Handler(Looper.getMainLooper())
    private var splashDismissed = false

    // Fullscreen native video player overlay
    private var videoOverlay: FrameLayout? = null
    private var playerView: PlayerView? = null
    private var exoPlayer: ExoPlayer? = null
    private var iframeWebView: WebView? = null
    private var playerProgress: ProgressBar? = null
    private var playerTopBar: LinearLayout? = null
    private var playerBottomDock: LinearLayout? = null
    private var playerCenterControls: LinearLayout? = null
    private var playerSeekBar: SeekBar? = null
    private var playerPlayPauseBtn: TextView? = null
    private var playerTimeCur: TextView? = null
    private var playerTimeRem: TextView? = null
    private var isUserScrubbing = false
    private var isPlayerMuted = false
    private val progressUpdateRunnable = object : Runnable {
        override fun run() {
            val p = exoPlayer
            if (p != null && videoOverlay != null) {
                if (!isUserScrubbing) {
                    val dur = p.duration.coerceAtLeast(0L)
                    val pos = p.currentPosition.coerceAtLeast(0L)
                    val buf = p.bufferedPosition.coerceAtLeast(0L)
                    if (dur > 0L) {
                        playerSeekBar?.max = 1000
                        playerSeekBar?.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
                        playerSeekBar?.secondaryProgress = ((buf * 1000L) / dur).toInt().coerceIn(0, 1000)
                        playerTimeCur?.text = formatDurationMs(pos)
                        playerTimeRem?.text = "-${formatDurationMs((dur - pos).coerceAtLeast(0L))}"
                    }
                }
                playerPlayPauseBtn?.text = if (p.isPlaying) "❚❚" else "▶"
                playerHandler.postDelayed(this, 350L)
            }
        }
    }
    private var playerHudPill: TextView? = null
    private var playerLockPill: TextView? = null
    private var playerTitleView: TextView? = null
    private var activeServersList: List<JSONObject> = emptyList()
    private var activeServerIdx: Int = 0
    private var activeStreamTitle: String = ""
    private var playerServerBar: HorizontalScrollView? = null
    private var isPlayerLocked = false
    private var isControlsVisible = true
    private var currentResizeIdx = 0
    private var currentSpeedIdx = 1 // 1.0x default
    private val playerHandler = Handler(Looper.getMainLooper())
    private val autoHideRunnable = Runnable { hidePlayerChrome() }
    private val hideHudRunnable = Runnable {
        playerHudPill?.animate()?.alpha(0f)?.setDuration(220)?.withEndAction {
            playerHudPill?.visibility = View.GONE
        }?.start()
    }

    // HTML5 WebView custom fullscreen view
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var customViewContainer: FrameLayout? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Initialize Start.io SDK properly (no surprise auto-splash interrupting startup)
        try {
            StartAppSDK.init(applicationContext, STARTAPP_APP_ID, false)
            StartAppSDK.setUserConsent(applicationContext, "pas", System.currentTimeMillis(), true)
            StartAppAd.disableSplash()
        } catch (e: Exception) {
            Log.e(TAG, "Start.io init error: ${e.message}")
        }

        // Warm up ad cache shortly after SDK init so it has high fill rate
        adHandler.postDelayed({ preloadAdWaterfall(0) }, 1200)

        window.decorView.setBackgroundColor(Color.BLACK)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        oscarEngine = OscarEngine(this)
        smartRouter = SmartServerRouter(oscarEngine)
        yacineEngine = YacineEngine(this)

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        mainWebView = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            configureWebSettings(this)
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val url = request?.url?.toString() ?: return false
                    return !(url.startsWith("file://") || url.startsWith("http://") || url.startsWith("https://"))
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (customView != null) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    customView = view
                    customViewCallback = callback
                    val container = FrameLayout(this@MainActivity).apply {
                        setBackgroundColor(Color.BLACK)
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                    }
                    container.addView(view)
                    customViewContainer = container
                    rootLayout.addView(container)
                    enterImmersiveFullscreen()
                }

                override fun onHideCustomView() {
                    exitCustomWebViewFullscreen()
                }
            }
        }

        mainWebView.addJavascriptInterface(
            WebAppInterface(this, mainWebView, oscarEngine, smartRouter, yacineEngine),
            "AndroidOscar"
        )

        rootLayout.addView(mainWebView)
        setContentView(rootLayout)

        setupBackNavigation()

        // Show instant cinematic poster + intro video while preloading home UI in parallel
        mainWebView.alpha = 0f
        showSplashVideoOverlay()
        mainWebView.loadUrl("file:///android_asset/index.html")
    }

    // ==================== Fullscreen Intro Splash Video (Direct Entry Like Before) ====================

    private fun showSplashVideoOverlay() {
        if (splashOverlay != null) return
        splashDismissed = false

        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())

        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            isClickable = true
            isFocusable = true
        }

        val posterView = ImageView(this).apply {
            setImageResource(R.drawable.splash_poster)
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        val videoView = VideoView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        }
        // Video sits underneath poster so SurfaceView never flashes black before frame 1 renders
        overlay.addView(videoView)
        overlay.addView(posterView)
        splashVideoView = videoView

        val skipBtn = TextView(this).apply {
            text = "تخطي ✕"
            setTextColor(Color.WHITE)
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(Color.parseColor("#880A0A0E"))
                setStroke(dp(1), Color.parseColor("#44FFFFFF"))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(42)
                marginEnd = dp(18)
            }
            setOnClickListener { dismissSplashVideo() }
        }
        overlay.addView(skipBtn)

        rootLayout.addView(overlay)
        splashOverlay = overlay

        val videoUri = Uri.parse("android.resource://$packageName/${R.raw.splash_video}")
        videoView.setVideoURI(videoUri)
        videoView.setOnPreparedListener { mp ->
            mp.isLooping = false
            mp.setVolume(1f, 1f)
            mp.setOnInfoListener { _, what, _ ->
                if (what == android.media.MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    posterView.animate().alpha(0f).setDuration(180).start()
                    true
                } else false
            }
            val vW = mp.videoWidth.toFloat().coerceAtLeast(1f)
            val vH = mp.videoHeight.toFloat().coerceAtLeast(1f)
            val sW = resources.displayMetrics.widthPixels.toFloat()
            val sH = resources.displayMetrics.heightPixels.toFloat()
            val scale = maxOf(sW / vW, sH / vH)
            videoView.layoutParams = FrameLayout.LayoutParams(
                (vW * scale).toInt(),
                (vH * scale).toInt(),
                Gravity.CENTER
            )
            videoView.start()
        }
        videoView.setOnCompletionListener { dismissSplashVideo() }
        videoView.setOnErrorListener { _, _, _ ->
            dismissSplashVideo()
            true
        }

        // Failsafe auto-dismiss after 7.5s
        splashHandler.postDelayed({ dismissSplashVideo() }, 5800)
    }

    private fun dismissSplashVideo() {
        if (splashDismissed) return
        splashDismissed = true
        splashHandler.removeCallbacksAndMessages(null)
        val overlay = splashOverlay
        splashVideoView?.stopPlayback()
        splashVideoView = null
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.show(WindowInsetsCompat.Type.systemBars())

        mainWebView.animate().alpha(1f).setDuration(380).start()
        if (overlay != null) {
            overlay.animate()
                .alpha(0f)
                .setDuration(380)
                .withEndAction {
                    rootLayout.removeView(overlay)
                    splashOverlay = null
                }
                .start()
        }
    }

    // ==================== Multi-Tier Start.io Ad Waterfall (Reliable Fill!) ====================

    private fun preloadAdWaterfall(modeIndex: Int) {
        if (isAdLoading && modeIndex == 0) return
        if (modeIndex >= adModesWaterfall.size) {
            isAdLoading = false
            isAdReady = false
            // Schedule gentle background retry with backoff
            if (adRetryCount < 4) {
                val delayMs = when (adRetryCount) {
                    0 -> 3500L
                    1 -> 8000L
                    2 -> 15000L
                    else -> 28000L
                }
                adRetryCount++
                adHandler.postDelayed({
                    if (!isAdReady && !isAdLoading && isNetworkOnline()) {
                        preloadAdWaterfall(0)
                    }
                }, delayMs)
            }
            return
        }

        val mode = adModesWaterfall[modeIndex]
        isAdLoading = true
        isAdReady = false

        try {
            val adObj = StartAppAd(this)
            adObj.loadAd(mode, object : AdEventListener {
                override fun onReceiveAd(ad: Ad) {
                    Log.d(TAG, "Start.io ad loaded via mode=$mode")
                    currentAd = adObj
                    currentAdMode = mode
                    isAdReady = true
                    isAdLoading = false
                    adRetryCount = 0
                }

                override fun onFailedToReceiveAd(ad: Ad?) {
                    Log.w(TAG, "Start.io mode=$mode failed: ${ad?.errorMessage}")
                    preloadAdWaterfall(modeIndex + 1)
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "Start.io exception mode=$mode: ${e.message}")
            preloadAdWaterfall(modeIndex + 1)
        }
    }

    private fun isNetworkOnline(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    fun isAdBlockerActive(): Boolean {
        try {
            val mode = Settings.Global.getString(contentResolver, "private_dns_mode") ?: ""
            val specifier = (Settings.Global.getString(contentResolver, "private_dns_specifier") ?: "").lowercase()
            if (mode.equals("hostname", ignoreCase = true) && specifier.isNotBlank()) {
                val blockedKeywords = listOf(
                    "adguard", "nextdns", "controld", "rethinkdns", "adblock", "blokada", "pihole", "dnsforge", "mullvad"
                )
                if (blockedKeywords.any { specifier.contains(it) }) return true
            }
        } catch (_: Exception) {}

        try {
            val hostsFile = File("/etc/hosts")
            if (hostsFile.exists() && hostsFile.canRead()) {
                val content = hostsFile.readText().lowercase()
                if (content.contains("startappservice.com") || content.contains("doubleclick.net")) {
                    return true
                }
            }
        } catch (_: Exception) {}

        if (isNetworkOnline()) {
            val adHosts = listOf(
                "startappservice.com",
                "infoevent.startappservice.com",
                "req.startappservice.com",
                "pagead2.googlesyndication.com",
                "googleads.g.doubleclick.net"
            )
            for (h in adHosts) {
                try {
                    val addr = InetAddress.getByName(h).hostAddress ?: ""
                    if (addr == "0.0.0.0" || addr == "127.0.0.1" || addr == "::1") {
                        Log.w(TAG, "AdBlock DNS sinkhole detected on $h -> $addr")
                        return true
                    }
                } catch (_: Exception) {}
            }
        }
        return false
    }

    private fun displayLoadedAd(
        adObj: StartAppAd,
        mode: StartAppAd.AdMode,
        onUnlocked: () -> Unit,
        onNotCompleted: () -> Unit
    ) {
        var videoCompleted = false
        val isVideoMode = (mode == StartAppAd.AdMode.REWARDED_VIDEO || mode == StartAppAd.AdMode.VIDEO)
        if (isVideoMode) {
            adObj.setVideoListener(object : VideoListener {
                override fun onVideoCompleted() {
                    videoCompleted = true
                }
            })
        }

        val shown = adObj.showAd(object : AdDisplayListener {
            override fun adHidden(ad: Ad) {
                isAdReady = false
                currentAd = null
                currentAdMode = null
                adHandler.postDelayed({ preloadAdWaterfall(0) }, 1000)
                if (!isVideoMode || videoCompleted) {
                    onUnlocked()
                } else {
                    onNotCompleted()
                }
            }

            override fun adDisplayed(ad: Ad) {}
            override fun adClicked(ad: Ad) {}

            override fun adNotDisplayed(ad: Ad) {
                Log.w(TAG, "Start.io adNotDisplayed: ${ad.errorMessage}")
                isAdReady = false
                currentAd = null
                currentAdMode = null
                adHandler.postDelayed({ preloadAdWaterfall(0) }, 1000)
                onUnlocked()
            }
        })

        if (!shown) {
            isAdReady = false
            currentAd = null
            currentAdMode = null
            adHandler.postDelayed({ preloadAdWaterfall(0) }, 1000)
            onUnlocked()
        }
    }

    private fun loadAndShowLiveWaterfall(
        modeIndex: Int,
        onUnlocked: () -> Unit,
        onNotCompleted: () -> Unit
    ) {
        if (modeIndex >= adModesWaterfall.size) {
            isAdLoading = false
            adRetryCount = 0
            Toast.makeText(
                this,
                "تم تفعيل المشاهدة المجانية مباشرة",
                Toast.LENGTH_SHORT
            ).show()
            onUnlocked()
            adHandler.postDelayed({ preloadAdWaterfall(0) }, 5000)
            return
        }

        val mode = adModesWaterfall[modeIndex]
        try {
            val freshAd = StartAppAd(this)
            freshAd.loadAd(mode, object : AdEventListener {
                override fun onReceiveAd(ad: Ad) {
                    isAdLoading = false
                    displayLoadedAd(freshAd, mode, onUnlocked, onNotCompleted)
                }

                override fun onFailedToReceiveAd(ad: Ad?) {
                    Log.w(TAG, "Live waterfall mode=$mode failed: ${ad?.errorMessage}")
                    loadAndShowLiveWaterfall(modeIndex + 1, onUnlocked, onNotCompleted)
                }
            })
        } catch (e: Exception) {
            loadAndShowLiveWaterfall(modeIndex + 1, onUnlocked, onNotCompleted)
        }
    }

    fun showRewardedAdToUnlock(
        movieId: String,
        onUnlocked: () -> Unit,
        onNotCompleted: () -> Unit,
        onAdBlocked: () -> Unit
    ) {
        ioScope.launch {
            val blocked = isAdBlockerActive()
            runOnUiThread {
                if (blocked) {
                    Toast.makeText(
                        this@MainActivity,
                        "يرجى إيقاف مانع الإعلانات أو DNS الخاص لدعم التطبيق",
                        Toast.LENGTH_LONG
                    ).show()
                    onAdBlocked()
                    return@runOnUiThread
                }

                if (!isNetworkOnline()) {
                    onUnlocked()
                    return@runOnUiThread
                }

                val cached = currentAd
                val cachedMode = currentAdMode
                if (isAdReady && cached != null && cachedMode != null) {
                    displayLoadedAd(cached, cachedMode, onUnlocked, onNotCompleted)
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "جاري تجهيز الإعلان لتفعيل VIP...",
                        Toast.LENGTH_SHORT
                    ).show()
                    isAdLoading = true
                    loadAndShowLiveWaterfall(0, onUnlocked, onNotCompleted)
                }
            }
        }
    }


    fun showRealTestAd(
        onUnlocked: () -> Unit,
        onError: (String) -> Unit
    ) {
        runOnUiThread {
            if (!isNetworkOnline()) {
                onError("لا يوجد اتصال بالإنترنت")
                return@runOnUiThread
            }
            Toast.makeText(this, "جاري تحميل إعلان تجريبي حقيقي من Start.io...", Toast.LENGTH_SHORT).show()
            try {
                StartAppSDK.setTestAdsEnabled(true)
                val testAd = StartAppAd(this)
                testAd.loadAd(StartAppAd.AdMode.REWARDED_VIDEO, object : AdEventListener {
                    override fun onReceiveAd(ad: Ad) {
                        var completed = false
                        testAd.setVideoListener(object : VideoListener {
                            override fun onVideoCompleted() { completed = true }
                        })
                        testAd.showAd(object : AdDisplayListener {
                            override fun adHidden(ad: Ad) {
                                try { StartAppSDK.setTestAdsEnabled(false) } catch (_: Exception) {}
                                if (completed) {
                                    Toast.makeText(this@MainActivity, "✅ الإعلان التجريبي عمل بنجاح!", Toast.LENGTH_LONG).show()
                                    onUnlocked()
                                } else {
                                    Toast.makeText(this@MainActivity, "تم إغلاق الإعلان التجريبي قبل نهايته", Toast.LENGTH_SHORT).show()
                                }
                            }
                            override fun adDisplayed(ad: Ad) {}
                            override fun adClicked(ad: Ad) {}
                            override fun adNotDisplayed(ad: Ad) {
                                try { StartAppSDK.setTestAdsEnabled(false) } catch (_: Exception) {}
                                onError("adNotDisplayed: ${ad.errorMessage ?: "unknown"}")
                            }
                        })
                    }
                    override fun onFailedToReceiveAd(ad: Ad?) {
                        // Try FULLPAGE test ad fallback
                        val fallbackAd = StartAppAd(this@MainActivity)
                        fallbackAd.loadAd(StartAppAd.AdMode.FULLPAGE, object : AdEventListener {
                            override fun onReceiveAd(ad2: Ad) {
                                fallbackAd.showAd(object : AdDisplayListener {
                                    override fun adHidden(ad2: Ad) {
                                        try { StartAppSDK.setTestAdsEnabled(false) } catch (_: Exception) {}
                                        Toast.makeText(this@MainActivity, "✅ إعلان Fullpage التجريبي عمل بنجاح!", Toast.LENGTH_LONG).show()
                                        onUnlocked()
                                    }
                                    override fun adDisplayed(ad2: Ad) {}
                                    override fun adClicked(ad2: Ad) {}
                                    override fun adNotDisplayed(ad2: Ad) {
                                        try { StartAppSDK.setTestAdsEnabled(false) } catch (_: Exception) {}
                                        onError("fullpage adNotDisplayed: ${ad2.errorMessage ?: "unknown"}")
                                    }
                                })
                            }
                            override fun onFailedToReceiveAd(ad2: Ad?) {
                                try { StartAppSDK.setTestAdsEnabled(false) } catch (_: Exception) {}
                                onError("فشل تحميل الإعلان التجريبي: ${ad2?.errorMessage ?: ad?.errorMessage ?: "No fill"}")
                            }
                        })
                    }
                })
            } catch (e: Exception) {
                try { StartAppSDK.setTestAdsEnabled(false) } catch (_: Exception) {}
                onError("Exception: ${e.message ?: "unknown"}")
            }
        }
    }

    // ==================== WebView Config ====================

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebSettings(webView: WebView) {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_DEFAULT
            javaScriptCanOpenWindowsAutomatically = false
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    videoOverlay != null -> {
                        if (isPlayerLocked) {
                            showPlayerHud("الشاشة مقفلة • اضغط أيقونة القفل لفتحها")
                        } else {
                            closeVideoOverlay()
                        }
                    }
                    customView != null -> exitCustomWebViewFullscreen()
                    else -> {
                        mainWebView.evaluateJavascript(
                            "(function(){ if (window.__amboxHandleBack) { return window.__amboxHandleBack(); } return false; })();"
                        ) { handled ->
                            if (handled != "true") {
                                if (mainWebView.canGoBack()) {
                                    mainWebView.goBack()
                                } else {
                                    isEnabled = false
                                    onBackPressedDispatcher.onBackPressed()
                                }
                            }
                        }
                    }
                }
            }
        })
    }

    private fun enterImmersiveFullscreen() {
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun exitImmersiveFullscreen() {
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.show(WindowInsetsCompat.Type.systemBars())
    }

    private fun exitCustomWebViewFullscreen() {
        customViewContainer?.let { rootLayout.removeView(it) }
        customViewContainer = null
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        if (videoOverlay == null) exitImmersiveFullscreen()
    }

    // ==================== Upgraded Cinema Media3 ExoPlayer ====================

    private fun showPlayerChrome() {
        playerHandler.removeCallbacks(autoHideRunnable)
        isControlsVisible = true
        val interp = DecelerateInterpolator()
        playerTopBar?.let { bar ->
            bar.visibility = View.VISIBLE
            bar.animate().alpha(1f).translationY(0f).setDuration(260).setInterpolator(interp).start()
        }
        playerServerBar?.let { sb ->
            sb.visibility = View.VISIBLE
            sb.animate().alpha(1f).translationY(0f).setDuration(260).setInterpolator(interp).start()
        }
        playerCenterControls?.let { cc ->
            cc.visibility = View.VISIBLE
            cc.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(240).setInterpolator(interp).start()
        }
        playerBottomDock?.let { dock ->
            dock.visibility = View.VISIBLE
            dock.animate().alpha(1f).translationY(0f).setDuration(280).setInterpolator(interp).start()
        }
        scheduleAutoHide()
    }

    private fun hidePlayerChrome(force: Boolean = false) {
        // Never auto-hide while the user is scrubbing or paused unless they explicitly tap to hide!
        if (!force && (isUserScrubbing || (exoPlayer != null && exoPlayer?.isPlaying == false))) {
            return
        }
        playerHandler.removeCallbacks(autoHideRunnable)
        isControlsVisible = false
        playerTopBar?.let { bar ->
            bar.animate().alpha(0f).translationY(-dp(28).toFloat()).setDuration(300).withEndAction {
                if (!isControlsVisible) bar.visibility = View.GONE
            }.start()
        }
        playerServerBar?.let { sb ->
            sb.animate().alpha(0f).translationY(-dp(24).toFloat()).setDuration(280).withEndAction {
                if (!isControlsVisible) sb.visibility = View.GONE
            }.start()
        }
        playerCenterControls?.let { cc ->
            cc.animate().alpha(0f).scaleX(0.92f).scaleY(0.92f).setDuration(260).withEndAction {
                if (!isControlsVisible) cc.visibility = View.GONE
            }.start()
        }
        playerBottomDock?.let { dock ->
            dock.animate().alpha(0f).translationY(dp(36).toFloat()).setDuration(300).withEndAction {
                if (!isControlsVisible) dock.visibility = View.GONE
            }.start()
        }
        playerLockPill?.let { pill ->
            pill.animate().alpha(0f).setDuration(220).withEndAction {
                pill.visibility = View.GONE
            }.start()
        }
    }

    private fun togglePlayerChrome() {
        if (isPlayerLocked) {
            playerLockPill?.let { pill ->
                pill.visibility = View.VISIBLE
                pill.animate().alpha(1f).setDuration(180).start()
                playerHandler.removeCallbacks(autoHideRunnable)
                playerHandler.postDelayed(autoHideRunnable, 2400L)
            }
            return
        }
        if (isControlsVisible) hidePlayerChrome(force = true) else showPlayerChrome()
    }

    private fun scheduleAutoHide() {
        playerHandler.removeCallbacks(autoHideRunnable)
        playerHandler.postDelayed(autoHideRunnable, CONTROLS_AUTO_HIDE_MS)
    }

    private fun showPlayerHud(text: String) {
        val hud = playerHudPill ?: return
        playerHandler.removeCallbacks(hideHudRunnable)
        hud.text = text
        hud.visibility = View.VISIBLE
        hud.alpha = 1f
        playerHandler.postDelayed(hideHudRunnable, 1100L)
    }

    private fun buildCleanStreamHeaders(rawHeadersJson: String): MutableMap<String, String> {
        val headersMap = mutableMapOf<String, String>()
        try {
            if (rawHeadersJson.isNotBlank()) {
                val obj = JSONObject(rawHeadersJson)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val kl = k.lowercase()
                    if (kl == "accept-encoding" || kl == "connection") continue
                    val v = obj.optString(k, "")
                    if (v.isNotBlank()) headersMap[k] = v
                }
            }
        } catch (_: Exception) {}
        if (!headersMap.containsKey("User-Agent")) {
            headersMap["User-Agent"] = OscarEngine.PLAY_UA
        }
        return headersMap
    }

    @OptIn(UnstableApi::class)
    private fun startExoPlayback(
        url: String,
        baseHeaders: Map<String, String>,
        type: String,
        attempt: Int,
        overlay: FrameLayout,
        playerV: PlayerView
    ) {
        exoPlayer?.let {
            it.stop()
            it.release()
        }
        exoPlayer = null

        val reqHeaders = baseHeaders.toMutableMap()
        val userAgent = reqHeaders["User-Agent"]?.takeIf { it.isNotBlank() } ?: ProviderUtils.DEFAULT_UA
        val streamOrigin = ProviderUtils.originOf(url)

        when (attempt) {
            1 -> {
                // NEVER substitute OscarEngine.MAIN_URL for other providers!
                val currentRef = reqHeaders["Referer"]?.takeIf { it.isNotBlank() }
                    ?: if (streamOrigin.isNotBlank()) "$streamOrigin/" else ""
                if (currentRef.isNotBlank()) {
                    reqHeaders["Referer"] = currentRef
                    if (!reqHeaders.containsKey("Origin")) {
                        val refOrigin = ProviderUtils.originOf(currentRef)
                        if (refOrigin.isNotBlank()) reqHeaders["Origin"] = refOrigin
                    }
                }
            }
            2 -> {
                reqHeaders.remove("Referer")
                reqHeaders.remove("Origin")
            }
        }

        val okClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        val dataSourceFactory = OkHttpDataSource.Factory(okClient)
            .setUserAgent(userAgent)
            .setDefaultRequestProperties(reqHeaders)

        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()

        val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse(url))
        val lower = url.lowercase()
        val pathOnly = lower.substringBefore("?")

        if (attempt < 2) {
            when {
                type.equals("hls", true) || type.equals("m3u8", true) || pathOnly.endsWith(".m3u8") || pathOnly.endsWith(".m3u") || lower.contains(".m3u8") ->
                    mediaItemBuilder.setMimeType(MimeTypes.APPLICATION_M3U8)
                type.equals("mp4", true) || pathOnly.endsWith(".mp4") || lower.contains(".mp4") ->
                    mediaItemBuilder.setMimeType(MimeTypes.VIDEO_MP4)
            }
        }

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                playerProgress?.visibility = when (state) {
                    Player.STATE_BUFFERING -> View.VISIBLE
                    else -> View.GONE
                }
                if (state == Player.STATE_READY) {
                    // Auto-hide everything smoothly after playback starts
                    scheduleAutoHide()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (videoOverlay !== overlay) return
                if (attempt < 2) {
                    playerProgress?.visibility = View.VISIBLE
                    startExoPlayback(url, baseHeaders, type, attempt + 1, overlay, playerV)
                    return
                }
                playerProgress?.visibility = View.GONE
                val detail = formatPlaybackError(error)
                Toast.makeText(
                    this@MainActivity,
                    "تعذر تشغيل هذا السيرفر، جرّب سيرفراً آخر ($detail)",
                    Toast.LENGTH_LONG
                ).show()
            }
        })

        playerV.player = player
        player.setMediaItem(mediaItemBuilder.build())
        player.prepare()
        player.playWhenReady = true
        exoPlayer = player
    }

    @OptIn(UnstableApi::class)
    private fun formatPlaybackError(error: PlaybackException): String {
        val cause = error.cause
        return when {
            cause is HttpDataSource.InvalidResponseCodeException -> "HTTP ${cause.responseCode}"
            cause?.message?.isNotBlank() == true -> cause.message!!.take(60)
            else -> error.localizedMessage ?: "خطأ في البث"
        }
    }

    private fun formatDurationMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%02d:%02d", m, s)
    }

    private fun makeGlassCardDrawable(radiusDp: Int = 24, topHex: String = "#CC181822", botHex: String = "#B30D0D14", strokeHex: String = "#3DFFFFFF"): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.parseColor(topHex), Color.parseColor(botHex))
        ).apply {
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun makeGlassSeekDrawable(): LayerDrawable {
        val bg = GradientDrawable().apply {
            cornerRadius = dp(999).toFloat()
            setColor(Color.parseColor("#3DFFFFFF"))
        }
        val sec = ClipDrawable(
            GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(Color.parseColor("#66FFFFFF"))
            },
            Gravity.START,
            ClipDrawable.HORIZONTAL
        )
        val prog = ClipDrawable(
            GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#E61E2A"), Color.parseColor("#FF4B55"))
            ).apply {
                cornerRadius = dp(999).toFloat()
            },
            Gravity.START,
            ClipDrawable.HORIZONTAL
        )
        return LayerDrawable(arrayOf(bg, sec, prog)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.secondaryProgress)
            setId(2, android.R.id.progress)
        }
    }

    private fun makePillButton(label: String, bgHex: String = "#99121218", strokeHex: String = "#33FFFFFF"): TextView {
        return TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(Color.parseColor(bgHex))
                setStroke(dp(1), Color.parseColor(strokeHex))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(6)
            }
        }
    }


    fun playStreamWithServers(serversJson: String, startIndex: Int, title: String) {
        val list = mutableListOf<JSONObject>()
        try {
            val arr = JSONArray(serversJson)
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { list.add(it) }
            }
        } catch (_: Exception) {}
        if (list.isEmpty()) {
            Toast.makeText(this, "لا توجد سيرفرات متاحة للتشغيل", Toast.LENGTH_SHORT).show()
            return
        }
        val safeIdx = startIndex.coerceIn(0, list.size - 1)
        activeServersList = list
        activeServerIdx = safeIdx
        activeStreamTitle = title
        val chosen = list[safeIdx]
        val headersJson = chosen.optJSONObject("headers")?.toString() ?: "{}"
        val rawType = chosen.optString("type", "auto")
        playStream(
            url = chosen.optString("url", ""),
            title = title,
            headersJson = headersJson,
            type = rawType
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    @OptIn(UnstableApi::class)
    fun playStream(url: String, title: String, headersJson: String, type: String) {
        if (url.isBlank()) {
            Toast.makeText(this, "رابط التشغيل غير صالح", Toast.LENGTH_SHORT).show()
            return
        }

        closeVideoOverlay()
        isPlayerLocked = false
        isControlsVisible = true
        currentResizeIdx = 0
        currentSpeedIdx = 1

        val baseHeaders = buildCleanStreamHeaders(headersJson)
        val isLive = type.equals("live", true) ||
                title.contains("مباشر") ||
                title.contains("beIN", true) ||
                title.contains("SSC", true)

        enterImmersiveFullscreen()

        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            isClickable = true
            isFocusable = true
        }

        val isIframe = type.equals("iframe", ignoreCase = true)

        val resizeModes = listOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT to "ملائمة الشاشة",
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM to "تكبير (Zoom)",
            AspectRatioFrameLayout.RESIZE_MODE_FILL to "ملء الشاشة",
            AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH to "عرض كامل (16:9)",
            AspectRatioFrameLayout.RESIZE_MODE_FIXED_HEIGHT to "ارتفاع كامل (4:3)"
        )
        val speedModes = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

        if (isIframe) {
            val iframeHeaders = baseHeaders.toMutableMap()
            val web = createIframeWebView(url, iframeHeaders)
            overlay.addView(web)
            iframeWebView = web
        } else {
            val playerV = PlayerView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                useController = false
                controllerShowTimeoutMs = CONTROLS_AUTO_HIDE_MS.toInt()
                controllerHideOnTouch = true
                resizeMode = resizeModes[0].first
                setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                setKeepContentOnPlayerReset(true)
                setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
                    if (isPlayerLocked) {
                        hideController()
                        return@ControllerVisibilityListener
                    }
                    if (visibility == View.VISIBLE) {
                        isControlsVisible = true
                        playerTopBar?.visibility = View.VISIBLE
                        playerTopBar?.animate()?.alpha(1f)?.translationY(0f)?.setDuration(190)?.start()
                        playerBottomDock?.visibility = View.VISIBLE
                        playerBottomDock?.animate()?.alpha(1f)?.translationY(0f)?.setDuration(190)?.start()
                        playerServerBar?.visibility = View.VISIBLE
                        playerServerBar?.animate()?.alpha(1f)?.translationY(0f)?.setDuration(190)?.start()
                    } else {
                        isControlsVisible = false
                        playerTopBar?.animate()?.alpha(0f)?.translationY(-dp(28).toFloat())?.setDuration(220)
                            ?.withEndAction { if (!isControlsVisible) playerTopBar?.visibility = View.GONE }?.start()
                        playerBottomDock?.animate()?.alpha(0f)?.translationY(dp(24).toFloat())?.setDuration(220)
                            ?.withEndAction { if (!isControlsVisible) playerBottomDock?.visibility = View.GONE }?.start()
                        playerServerBar?.animate()?.alpha(0f)?.translationY(-dp(24).toFloat())?.setDuration(220)
                            ?.withEndAction { if (!isControlsVisible) playerServerBar?.visibility = View.GONE }?.start()
                    }
                })
            }

            // Gesture detector: Double-tap seek ±10s, single-tap toggle chrome, vertical drag brightness/volume
            val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    togglePlayerChrome()
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (isPlayerLocked || isLive) return true
                    val p = exoPlayer ?: return false
                    val width = playerV.width.coerceAtLeast(1)
                    if (e.x < width * 0.45f) {
                        p.seekTo((p.currentPosition - 10_000L).coerceAtLeast(0L))
                        showPlayerHud("↺ 10 ثوانٍ")
                    } else if (e.x > width * 0.55f) {
                        p.seekTo((p.currentPosition + 10_000L).coerceAtMost(p.duration.coerceAtLeast(0L)))
                        showPlayerHud("↻ 10 ثوانٍ")
                    } else {
                        if (p.isPlaying) { p.pause(); showPlayerHud("⏸ إيقاف مؤقت") }
                        else { p.play(); showPlayerHud("▶ تشغيل") }
                    }
                    return true
                }

                override fun onScroll(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    distanceX: Float,
                    distanceY: Float
                ): Boolean {
                    if (isPlayerLocked || e1 == null) return false
                    if (abs(distanceY) < abs(distanceX) * 1.4f) return false
                    val h = playerV.height.coerceAtLeast(1).toFloat()
                    val w = playerV.width.coerceAtLeast(1).toFloat()
                    val delta = distanceY / h

                    if (e1.x < w * 0.4f) {
                        // Left edge: Brightness
                        val lp = window.attributes
                        val cur = if (lp.screenBrightness < 0f) 0.5f else lp.screenBrightness
                        val next = (cur + delta * 1.1f).coerceIn(0.05f, 1.0f)
                        lp.screenBrightness = next
                        window.attributes = lp
                        showPlayerHud("☀ السطوع ${(next * 100).toInt()}%")
                        return true
                    } else if (e1.x > w * 0.6f) {
                        // Right edge: Volume
                        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                        val deltaVol = (delta * maxVol * 1.2f).toInt()
                        if (deltaVol != 0) {
                            val next = (cur + deltaVol).coerceIn(0, maxVol)
                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                            showPlayerHud("🔊 الصوت ${(next * 100 / maxVol)}%")
                        }
                        return true
                    }
                    return false
                }
            })

            playerV.setOnTouchListener { _, event ->
                gestureDetector.onTouchEvent(event)
                true
            }

            overlay.addView(playerV)
            playerView = playerV

            val spinner = ProgressBar(this).apply {
                layoutParams = FrameLayout.LayoutParams(dp(50), dp(50), Gravity.CENTER)
                indeterminateDrawable?.setTint(Color.parseColor("#E8222C"))
            }
            overlay.addView(spinner)
            playerProgress = spinner

            videoOverlay = overlay
            startExoPlayback(url, baseHeaders, if (isLive) "m3u8" else type, 0, overlay, playerV)
        }

        // Sleek auto-hiding top bar (close button X + title + live badge + aspect ratio + lock)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(22))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#D9050508"), Color.parseColor("#55050508"), Color.TRANSPARENT)
            )
        }

        val closeBtn = TextView(this).apply {
            text = "✕"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#B3181820"))
                setStroke(dp(1), Color.parseColor("#44FFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            setOnClickListener { activeServersList = emptyList(); closeVideoOverlay() }
        }

        val titleView = TextView(this).apply {
            text = title.ifBlank { "AM BOX" }
            textSize = 14.5f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            setPadding(dp(14), 0, dp(10), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        playerTitleView = titleView

        topBar.addView(closeBtn)
        topBar.addView(titleView)

        if (isLive) {
            val liveBadge = TextView(this).apply {
                text = "● مباشر"
                textSize = 11f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = GradientDrawable().apply {
                    cornerRadius = dp(999).toFloat()
                    setColor(Color.parseColor("#E61E2A"))
                }
            }
            topBar.addView(liveBadge)
        }

        if (!isIframe) {
            // Screen Size / Aspect Ratio switcher
            val sizeBtn = makePillButton("⤢ ملائمة").apply {
                setOnClickListener {
                    currentResizeIdx = (currentResizeIdx + 1) % resizeModes.size
                    val (mode, label) = resizeModes[currentResizeIdx]
                    playerView?.resizeMode = mode
                    text = "⤢ ${label.substringBefore(" ")}"
                    showPlayerHud("حجم الشاشة: $label")
                    scheduleAutoHide()
                }
            }
            topBar.addView(sizeBtn)

            // Playback Speed switcher (VOD only)
            if (!isLive) {
                val speedBtn = makePillButton("1x").apply {
                    setOnClickListener {
                        currentSpeedIdx = (currentSpeedIdx + 1) % speedModes.size
                        val spd = speedModes[currentSpeedIdx]
                        exoPlayer?.playbackParameters = PlaybackParameters(spd)
                        val lbl = if (spd % 1f == 0f) "${spd.toInt()}x" else "${spd}x"
                        text = lbl
                        showPlayerHud("السرعة: $lbl")
                        scheduleAutoHide()
                    }
                }
                topBar.addView(speedBtn)
            }

            // Screen Lock button
            val lockBtn = makePillButton("🔒").apply {
                setOnClickListener {
                    isPlayerLocked = true
                    hidePlayerChrome()
                    playerLockPill?.visibility = View.VISIBLE
                    playerLockPill?.alpha = 1f
                    playerHandler.removeCallbacks(autoHideRunnable)
                    playerHandler.postDelayed(autoHideRunnable, 2000L)
                    showPlayerHud("تم قفل الشاشة")
                }
            }
            topBar.addView(lockBtn)
        }

        playerTopBar = topBar
        overlay.addView(topBar)

        // Numbered Server Switcher Bar (1 | 2 | 3 | 4 ...) — auto-hides with topBar
        if (activeServersList.size > 1) {
            val hScroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(dp(18), dp(2), dp(18), dp(6))
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START
                ).apply {
                    topMargin = dp(58)
                }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            activeServersList.forEachIndexed { idx, srvObj ->
                val isCurrent = idx == activeServerIdx
                val provShort = srvObj.optString("provider", "").take(12)
                val btnLabel = if (provShort.isNotBlank()) "${idx + 1} • $provShort" else "${idx + 1}"
                val chip = makePillButton(
                    btnLabel,
                    bgHex = if (isCurrent) "#E61E2A" else "#B314141C",
                    strokeHex = if (isCurrent) "#88F7C948" else "#33FFFFFF"
                ).apply {
                    textSize = 11f
                    setOnClickListener {
                        if (idx != activeServerIdx) {
                            showPlayerHud("جاري التبديل إلى سيرفر ${idx + 1}...")
                            activeServerIdx = idx
                            val hJson = srvObj.optJSONObject("headers")?.toString() ?: "{}"
                            val sType = srvObj.optString("type", "auto")
                            playStream(srvObj.optString("url", ""), title, hJson, sType)
                        }
                    }
                }
                row.addView(chip)
            }
            hScroll.addView(row)
            playerServerBar = hScroll
            overlay.addView(hScroll)
        } else {
            playerServerBar = null
        }

        // Floating HUD pill in center for zoom/speed/volume/brightness feedback
        val hudPill = TextView(this).apply {
            text = ""
            textSize = 14f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(Color.parseColor("#CC101016"))
                setStroke(dp(1), Color.parseColor("#44FFFFFF"))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        playerHudPill = hudPill
        overlay.addView(hudPill)

        // Floating unlock pill when screen is locked
        val unlockPill = TextView(this).apply {
            text = "🔓 فك القفل"
            textSize = 13f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(16), dp(9), dp(16), dp(9))
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(Color.parseColor("#CC181822"))
                setStroke(dp(1), Color.parseColor("#66E8222C"))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = dp(20)
            }
            setOnClickListener {
                isPlayerLocked = false
                visibility = View.GONE
                showPlayerChrome()
                showPlayerHud("تم فتح الشاشة")
            }
        }
        playerLockPill = unlockPill
        overlay.addView(unlockPill)

        if (isIframe) {
            overlay.setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_UP) {
                    togglePlayerChrome()
                }
                false
            }
        }


        // === iPhone / Apple TV+ Liquid Glass Center Controls & Floating Bottom Dock ===
        if (!isIframe) {
            // Center floating transport controls: ↺10 | ▶/❚❚ | 10↻
            val centerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            }

            fun makeGlassCircle(symbol: String, sizeDp: Int, textSp: Float, bgHex: String = "#A614141D"): TextView {
                return TextView(this).apply {
                    text = symbol
                    textSize = textSp
                    setTextColor(Color.WHITE)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.parseColor(bgHex))
                        setStroke(dp(1), Color.parseColor("#4DFFFFFF"))
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply {
                        setMargins(dp(14), 0, dp(14), 0)
                    }
                }
            }

            if (!isLive) {
                val rwBtn = makeGlassCircle("↺10", 54, 13f).apply {
                    setOnClickListener {
                        exoPlayer?.let { p ->
                            p.seekTo((p.currentPosition - 10_000L).coerceAtLeast(0L))
                            showPlayerHud("↺ -10 ثوانٍ")
                        }
                        scheduleAutoHide()
                    }
                }
                centerRow.addView(rwBtn)
            }

            val playPauseBtn = makeGlassCircle("❚❚", 72, 22f, "#CC1C1C28").apply {
                elevation = dp(8).toFloat()
                setOnClickListener {
                    exoPlayer?.let { p ->
                        if (p.isPlaying) {
                            p.pause()
                            text = "▶"
                            playerHandler.removeCallbacks(autoHideRunnable)
                        } else {
                            p.play()
                            text = "❚❚"
                            scheduleAutoHide()
                        }
                    }
                }
            }
            playerPlayPauseBtn = playPauseBtn
            centerRow.addView(playPauseBtn)

            if (!isLive) {
                val fwBtn = makeGlassCircle("10↻", 54, 13f).apply {
                    setOnClickListener {
                        exoPlayer?.let { p ->
                            val dur = p.duration.coerceAtLeast(0L)
                            p.seekTo((p.currentPosition + 10_000L).coerceAtMost(if (dur > 0) dur else p.currentPosition + 10_000L))
                            showPlayerHud("↻ +10 ثوانٍ")
                        }
                        scheduleAutoHide()
                    }
                }
                centerRow.addView(fwBtn)
            }

            centerRow.setOnClickListener { togglePlayerChrome() }
            playerCenterControls = centerRow
            overlay.addView(centerRow)

            // Floating Liquid Glass Bottom Dock
            val dock = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(14), dp(18), dp(14))
                background = makeGlassCardDrawable(radiusDp = 26)
                elevation = dp(10).toFloat()
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM
                ).apply {
                    setMargins(dp(20), 0, dp(20), dp(14))
                }
                isClickable = true
            }

            if (!isLive) {
                val timeRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(4), 0, dp(4), dp(6))
                }
                val tCur = TextView(this).apply {
                    text = "00:00"
                    textSize = 11.5f
                    setTextColor(Color.WHITE)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val tRem = TextView(this).apply {
                    text = "-00:00"
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#B3FFFFFF"))
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                }
                playerTimeCur = tCur
                playerTimeRem = tRem
                timeRow.addView(tCur)
                timeRow.addView(tRem)
                dock.addView(timeRow)

                val seekBar = SeekBar(this).apply {
                    max = 1000
                    progress = 0
                    progressDrawable = makeGlassSeekDrawable()
                    thumb = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setSize(dp(16), dp(16))
                        setColor(Color.WHITE)
                        setStroke(dp(2), Color.parseColor("#E61E2A"))
                    }
                    splitTrack = false
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onStartTrackingTouch(sb: SeekBar?) {
                            isUserScrubbing = true
                            playerHandler.removeCallbacks(autoHideRunnable)
                        }
                        override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                            if (fromUser) {
                                val dur = exoPlayer?.duration?.coerceAtLeast(0L) ?: 0L
                                if (dur > 0L) {
                                    val target = (dur * progress) / 1000L
                                    playerTimeCur?.text = formatDurationMs(target)
                                    playerTimeRem?.text = "-${formatDurationMs((dur - target).coerceAtLeast(0L))}"
                                    showPlayerHud("${formatDurationMs(target)} / ${formatDurationMs(dur)}")
                                }
                            }
                        }
                        override fun onStopTrackingTouch(sb: SeekBar?) {
                            isUserScrubbing = false
                            val p = exoPlayer
                            val dur = p?.duration?.coerceAtLeast(0L) ?: 0L
                            if (p != null && dur > 0L && sb != null) {
                                p.seekTo((dur * sb.progress) / 1000L)
                            }
                            scheduleAutoHide()
                        }
                    })
                }
                playerSeekBar = seekBar
                dock.addView(seekBar)
            } else {
                val liveRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(4), 0, dp(4), dp(8))
                }
                val liveTxt = TextView(this).apply {
                    text = "● بث مباشر بجودة عالية • اضغط الأرقام بالأعلى للتبديل"
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#E6FFFFFF"))
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                }
                liveRow.addView(liveTxt)
                dock.addView(liveRow)
            }

            // Bottom utility pills row: Mute | Aspect | Reload
            val utilRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, 0)
            }
            val muteBtn = makePillButton("🔊 الصوت", "#55FFFFFF", "#22FFFFFF").apply {
                textSize = 11f
                setOnClickListener {
                    isPlayerMuted = !isPlayerMuted
                    exoPlayer?.volume = if (isPlayerMuted) 0f else 1f
                    text = if (isPlayerMuted) "🔇 صامت" else "🔊 الصوت"
                    showPlayerHud(if (isPlayerMuted) "تم كتم الصوت" else "تم تشغيل الصوت")
                    scheduleAutoHide()
                }
            }
            val reloadBtn = makePillButton("↻ تحديث البث", "#33FFFFFF", "#22FFFFFF").apply {
                textSize = 11f
                setOnClickListener {
                    playerView?.let { pv ->
                        showPlayerHud("جاري تحديث البث...")
                        startExoPlayback(url, baseHeaders, if (isLive) "m3u8" else type, 0, overlay, pv)
                    }
                    scheduleAutoHide()
                }
            }
            utilRow.addView(muteBtn)
            utilRow.addView(reloadBtn)
            dock.addView(utilRow)

            playerBottomDock = dock
            overlay.addView(dock)

            // Start smooth progress bar updater
            playerHandler.removeCallbacks(progressUpdateRunnable)
            playerHandler.postDelayed(progressUpdateRunnable, 300L)
        }

        rootLayout.addView(overlay)
        videoOverlay = overlay

        // Auto-hide top bar smoothly after 3.2s when video starts!
        scheduleAutoHide()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createIframeWebView(url: String, headers: Map<String, String>): WebView {
        return WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            configureWebSettings(this)
            headers["User-Agent"]?.let { settings.userAgentString = it }
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            loadUrl(url, headers)
        }
    }

    fun closeVideoOverlay() {
        playerHandler.removeCallbacksAndMessages(null)
        isPlayerLocked = false
        exoPlayer?.let {
            it.stop()
            it.release()
        }
        exoPlayer = null
        playerView?.player = null
        playerView = null

        iframeWebView?.let {
            it.loadUrl("about:blank")
            it.destroy()
        }
        iframeWebView = null

        videoOverlay?.let { rootLayout.removeView(it) }
        videoOverlay = null
        playerProgress = null
        playerTopBar = null
        playerBottomDock = null
        playerCenterControls = null
        playerSeekBar = null
        playerPlayPauseBtn = null
        playerTimeCur = null
        playerTimeRem = null
        isUserScrubbing = false
        isPlayerMuted = false
        playerHudPill = null
        playerLockPill = null
        playerTitleView = null
        playerServerBar = null

        // Restore brightness to system default
        val lp = window.attributes
        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp

        exitImmersiveFullscreen()
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    override fun onResume() {
        super.onResume()
        ioScope.launch {
            val blocked = isAdBlockerActive()
            if (blocked) {
                runOnUiThread {
                    mainWebView.evaluateJavascript(
                        "if (typeof window.onAdBlockerDetected === 'function') { window.onAdBlockerDetected('resume'); }",
                        null
                    )
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        exoPlayer?.pause()
    }

    override fun onDestroy() {
        splashHandler.removeCallbacksAndMessages(null)
        adHandler.removeCallbacksAndMessages(null)
        playerHandler.removeCallbacksAndMessages(null)
        splashVideoView?.stopPlayback()
        closeVideoOverlay()
        mainWebView.destroy()
        super.onDestroy()
    }
}

package com.alphanix.tube

import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.Rational
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var swipeRefreshLayout: SwipeRefreshLayout
    private var miniPlayerContainer: FrameLayout? = null
    private var miniPlayerWebView: WebView? = null
    private var miniPlayerTitleView: TextView? = null
    private var isMiniPlayerActive = false
    private var currentMiniUrl: String? = null
    private var miniParamsBeforePip: FrameLayout.LayoutParams? = null

    // شمارش تعداد مراحل تاریخچه که روی صفحات ویدیو (/watch یا /shorts) هستیم
    private var videoHistoryDepth = 0
    private var lastTrackedUrl: String? = null

    private val TAG = "YOUTUBE_DEBUG"

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var fullscreenContainer: FrameLayout? = null

    private val baseCss = """
        .ytThumbnailViewModelImage, ytm-thumbnail-cover img, .video-thumbnail-img {
            filter: blur(2px) !important;
        }
        .html5-video-player.ad-showing .video-stream,
        .ad-created.ad-showing video,
        ytm-reel-player-overlay-renderer .ad-showing video {
            filter: brightness(0) !important;
            background: black !important;
        }
        ad-slot-renderer,
        ytm-promoted-sparkles-web-renderer,
        ytm-ad-slot-renderer {
            filter: brightness(0) !important;
            background: black !important;
        }
        .ytmPostMultiImageRendererHostImageContainer {
            filter: brightness(0) !important;
            background: black !important;
        }
    """.trimIndent()

    private val pipCss = """
        body.alphanix-pip ytm-pivot-bar-renderer,
        body.alphanix-pip ytm-mobile-topbar-renderer,
        body.alphanix-pip ytm-engagement-panel,
        body.alphanix-pip ytm-item-section-renderer {
            display: none !important;
        }
        body.alphanix-pip ytm-watch,
        body.alphanix-pip #player-container-id,
        body.alphanix-pip .html5-video-player,
        body.alphanix-pip video {
            position: fixed !important;
            top: 0 !important;
            left: 0 !important;
            width: 100vw !important;
            height: 100vh !important;
            max-width: 100vw !important;
            max-height: 100vh !important;
            z-index: 999999 !important;
            background: black !important;
        }
    """.trimIndent()

    private val miniPlayerInnerCss = """
        * {
            box-sizing: border-box !important;
        }
        html, body, ytm-app {
            direction: ltr !important;
            margin: 0 !important;
            padding: 0 !important;
            width: 100% !important;
            height: 100% !important;
            overflow: hidden !important;
            background: #000 !important;
        }
        ytm-pivot-bar-renderer,
        ytm-mobile-topbar-renderer,
        ytm-engagement-panel,
        ytm-item-section-renderer,
        .related-items-container,
        ytm-watch-next-secondary-results-renderer,
        .watch-below-the-player,
        .ytp-gradient-top,
        .ytp-gradient-bottom,
        .ytp-chrome-top,
        .ytp-chrome-bottom,
        .ytp-scrim,
        .player-controls-background {
            display: none !important;
        }
        #movie_player,
        .html5-video-player {
            position: fixed !important;
            inset: 0 !important;
            width: 100% !important;
            height: 100% !important;
            transform: none !important;
            background: #000 !important;
        }
        .html5-video-container,
        video,
        video.video-stream {
            position: relative !important;
            inset: 0 !important;
            width: 100% !important;
            height: 100% !important;
            max-width: 100% !important;
            max-height: 100% !important;
            transform: none !important;
            object-fit: contain !important;
            background: #000 !important;
        }
        .ytmDrawerLayoutContainerDrawerLayout,
        [class*="DrawerLayout"] {
            display: none !important;
            pointer-events: none !important;
        }
    """.trimIndent()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        swipeRefreshLayout = findViewById(R.id.swipeRefreshLayout)

        swipeRefreshLayout.setColorSchemeResources(android.R.color.holo_red_dark)
        swipeRefreshLayout.setOnRefreshListener {
            if (isShortsUrl(webView.url)) {
                swipeRefreshLayout.isRefreshing = false
            } else {
                webView.reload()
            }
        }

        updateSwipeRefreshEnabled(0)
        webView.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            updateSwipeRefreshEnabled(scrollY)
        }

        setupWebViewSettings(webView, isMini = false)
        setupMiniPlayerOverlay()
        setupOnBackPressed()
        updatePipParams()

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState)
        } else {
            webView.loadUrl("https://m.youtube.com")
        }
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        if (isMiniPlayerActive) {
            miniPlayerWebView?.onResume()
        }
        updateKeepScreenOn()
    }

    override fun onPause() {
        super.onPause()
        if (!isInPictureInPictureMode) {
            miniPlayerWebView?.onPause()
        }
    }

    private fun isVideoUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return url.contains("/watch") || url.contains("/shorts")
    }

    private fun isShortsUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return url.contains("/shorts")
    }

    private fun buildUrlWithTimestamp(rawUrl: String, seconds: Double): String {
        if (seconds <= 1.0 || !rawUrl.contains("/watch")) return rawUrl
        return try {
            val uri = Uri.parse(rawUrl)
            val builder = uri.buildUpon().clearQuery()
            for (param in uri.queryParameterNames) {
                if (param != "t") {
                    uri.getQueryParameter(param)?.let { builder.appendQueryParameter(param, it) }
                }
            }
            builder.appendQueryParameter("t", "${seconds.toInt()}s")
            builder.build().toString()
        } catch (_: Exception) {
            rawUrl
        }
    }

    private fun updateSwipeRefreshEnabled(scrollY: Int) {
        swipeRefreshLayout.isEnabled = (scrollY == 0) &&
                !isInPictureInPictureMode &&
                !isShortsUrl(webView.url)
    }

    private fun trackUrlNavigation(url: String?) {
        if (url.isNullOrBlank()) return
        if (url == lastTrackedUrl) return
        lastTrackedUrl = url
        if (isVideoUrl(url)) {
            videoHistoryDepth++
        } else {
            videoHistoryDepth = 0
        }
        updateSwipeRefreshEnabled(webView.scrollY)
    }

    private fun dismissMiniPlayerOnNewVideo(newUrl: String?) {
        if (!isMiniPlayerActive) return
        if (isVideoUrl(newUrl)) {
            hideMiniPlayer()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    private fun setupMiniPlayerOverlay() {
        val rootLayout = findViewById<ViewGroup>(android.R.id.content)
        val density = resources.displayMetrics.density
        val widthPx = (230 * density).toInt()
        val heightPx = (145 * density).toInt()
        val marginPx = (12 * density).toInt()

        val container = FrameLayout(this).apply {
            visibility = View.GONE
            elevation = 16f
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            setPadding(0, 0, 0, 0)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#141414"))
                cornerRadius = 12f * density
            }
            clipToOutline = true
            layoutParams = FrameLayout.LayoutParams(widthPx, heightPx).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                setMargins(marginPx, marginPx, marginPx, (68 * density).toInt())
            }
        }

        val innerWeb = WebView(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            setPadding(0, 0, 0, 0)
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        setupWebViewSettings(innerWeb, isMini = true)
        innerWeb.onPause()

        val topBar = FrameLayout(this).apply {
            elevation = 24f
            translationZ = 24f
            setBackgroundColor(Color.parseColor("#CC000000"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (28 * density).toInt(),
                Gravity.TOP
            )
        }

        val titleView = TextView(this).apply {
            text = "در حال پخش"
            setTextColor(Color.WHITE)
            textSize = 11f
            maxLines = 1
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ).apply {
                marginStart = (8 * density).toInt()
                marginEnd = (56 * density).toInt()
                gravity = Gravity.CENTER_VERTICAL
            }
        }

        val expandBtn = ImageButton(this).apply {
            setImageResource(android.R.drawable.arrow_up_float)
            setColorFilter(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = "بزرگ کردن ویدیو"
            layoutParams = FrameLayout.LayoutParams(
                (28 * density).toInt(),
                (28 * density).toInt(),
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply {
                marginEnd = (28 * density).toInt()
            }
            setOnClickListener { expandMiniPlayerToMain() }
        }

        val closeBtn = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = "بستن ویدیو"
            layoutParams = FrameLayout.LayoutParams(
                (28 * density).toInt(),
                (28 * density).toInt(),
                Gravity.END or Gravity.CENTER_VERTICAL
            )
            setOnClickListener { hideMiniPlayer() }
        }

        topBar.addView(titleView)
        topBar.addView(expandBtn)
        topBar.addView(closeBtn)

        container.addView(innerWeb)
        container.addView(topBar)
        rootLayout.addView(container)

        miniPlayerContainer = container
        miniPlayerWebView = innerWeb
        miniPlayerTitleView = titleView
    }

    private fun pauseMainWebViewPlayback() {
        webView.evaluateJavascript(
            """
            document.querySelectorAll('video').forEach(v => {
                v.muted = true;
                v.pause();
            });
            """.trimIndent(),
            null
        )
    }

    private fun moveCurrentVideoToMiniPlayer() {
        val videoUrl = webView.url ?: return
        if (!isVideoUrl(videoUrl)) return

        val currentTitle = webView.title?.takeIf { it.isNotBlank() } ?: "در حال پخش"

        webView.evaluateJavascript(
            """
            (function() {
                const v = document.querySelector('video');
                const t = (v && !isNaN(v.currentTime) && v.currentTime > 1) ? v.currentTime : 0;
                document.querySelectorAll('video').forEach(vid => {
                    vid.muted = true;
                    vid.pause();
                });
                return t;
            })();
            """.trimIndent(),
            { result ->
                val savedTime = result?.trim()?.removeSurrounding("\"")?.toDoubleOrNull() ?: 0.0
                val timedUrl = buildUrlWithTimestamp(videoUrl, savedTime)

                val stepsToExitVideos = videoHistoryDepth.coerceAtLeast(1)
                videoHistoryDepth = 0

                if (webView.canGoBackOrForward(-stepsToExitVideos)) {
                    webView.goBackOrForward(-stepsToExitVideos)
                } else if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    webView.loadUrl("https://m.youtube.com")
                }

                currentMiniUrl = videoUrl
                isMiniPlayerActive = true
                miniPlayerTitleView?.text = currentTitle
                miniPlayerContainer?.visibility = View.VISIBLE
                miniPlayerWebView?.apply {
                    onResume()
                    loadUrl(timedUrl)
                    postDelayed({ invalidate() }, 400)
                }

                if (savedTime > 0.0) {
                    seekAndPlayOnWebView(miniPlayerWebView, savedTime, checkMiniActive = true)
                }
                updateKeepScreenOn()
            }
        )
    }

    private fun seekAndPlayOnWebView(
        targetWebView: WebView?,
        targetTime: Double,
        checkMiniActive: Boolean = false
    ) {
        if (targetWebView == null || targetTime <= 0.0) return

        val script = """
            (function() {
                const v = document.querySelector('video');
                if (!v) return false;
                if (v.readyState >= 1) {
                    if (Math.abs(v.currentTime - $targetTime) > 1.5) {
                        v.currentTime = $targetTime;
                    }
                    v.muted = false;
                    if (v.paused) v.play().catch(() => {});
                    return true;
                }
                v.addEventListener('loadedmetadata', function onMeta() {
                    v.removeEventListener('loadedmetadata', onMeta);
                    v.currentTime = $targetTime;
                    v.muted = false;
                    v.play().catch(() => {});
                }, { once: true });
                return false;
            })();
        """.trimIndent()

        val delays = listOf(300L, 900L, 1800L)
        delays.forEach { delay ->
            targetWebView.postDelayed({
                if (!checkMiniActive || isMiniPlayerActive) {
                    targetWebView.evaluateJavascript(script, null)
                }
            }, delay)
        }
    }

    private fun expandMiniPlayerToMain() {
        val targetUrl = miniPlayerWebView?.url?.takeIf { isVideoUrl(it) } ?: currentMiniUrl ?: return
        val miniView = miniPlayerWebView

        miniView?.evaluateJavascript(
            """
            (function() {
                const v = document.querySelector('video');
                const t = (v && !isNaN(v.currentTime) && v.currentTime > 0) ? v.currentTime : 0;
                document.querySelectorAll('video').forEach(vid => {
                    vid.muted = true;
                    vid.pause();
                });
                return t;
            })();
            """.trimIndent(),
            { result ->
                val savedTimeStr = result?.trim()?.removeSurrounding("\"")
                val savedTime = savedTimeStr?.toDoubleOrNull() ?: 0.0
                val timedUrl = buildUrlWithTimestamp(targetUrl, savedTime)

                isMiniPlayerActive = false
                currentMiniUrl = null
                miniPlayerContainer?.visibility = View.GONE
                miniView?.onPause()

                val mainUrl = webView.url ?: ""
                if (mainUrl == targetUrl && isVideoUrl(mainUrl)) {
                    seekAndPlayOnWebView(webView, savedTime)
                } else {
                    webView.loadUrl(timedUrl)
                    seekAndPlayOnWebView(webView, savedTime)
                }
                updateKeepScreenOn(timedUrl)
            }
        )
    }

    private fun hideMiniPlayer() {
        val miniView = miniPlayerWebView
        isMiniPlayerActive = false
        currentMiniUrl = null
        miniPlayerContainer?.visibility = View.GONE
        miniView?.evaluateJavascript(
            "document.querySelectorAll('video').forEach(v => { v.muted = true; v.pause(); });",
            null
        )
        miniView?.onPause()
        updateKeepScreenOn()
    }

    inner class BridgeInterface {
        @JavascriptInterface
        fun onTitleUpdated(title: String) {
            if (isMiniPlayerActive && title.isNotBlank()) {
                runOnUiThread {
                    miniPlayerTitleView?.text = title
                }
            }
        }

        @JavascriptInterface
        fun onMainVideoOpened() {
            runOnUiThread {
                if (isMiniPlayerActive) {
                    hideMiniPlayer()
                }
            }
        }
    }

    private fun buildSpaScript(isMini: Boolean): String {
        val escapedBaseCss = baseCss.replace("\\", "\\\\").replace("`", "\\`").replace("$", "\\$")
        val escapedPipCss = pipCss.replace("\\", "\\\\").replace("`", "\\`").replace("$", "\\$")
        val escapedMiniCss = miniPlayerInnerCss.replace("\\", "\\\\").replace("`", "\\`").replace("$", "\\$")
        val miniFlag = if (isMini) "true" else "false"

        return """
            (function() {
                if (window.__alphanixObserverInstalled) {
                    if (window.__alphanixApplyAll) window.__alphanixApplyAll();
                    return;
                }
                window.__alphanixObserverInstalled = true;

                const IS_MINI = $miniFlag;
                const BASE_CSS = `$escapedBaseCss`;
                const PIP_CSS = `$escapedPipCss`;
                const MINI_CSS = `$escapedMiniCss`;

                function ensureStyleElement(id, css) {
                    let el = document.getElementById(id);
                    if (!el) {
                        el = document.createElement('style');
                        el.id = id;
                        el.type = 'text/css';
                        (document.head || document.documentElement).appendChild(el);
                    }
                    if (el.textContent !== css) {
                        el.textContent = css;
                    }
                }

                function removeStyleElement(id) {
                    const el = document.getElementById(id);
                    if (el) el.remove();
                }

                function applyStylesByRoute() {
                    const isSubscriptions = window.location.pathname.indexOf('/feed/subscriptions') !== -1;
                    if (isSubscriptions && !IS_MINI) {
                        removeStyleElement('stylus-fast');
                    } else {
                        ensureStyleElement('stylus-fast', BASE_CSS);
                    }
                    ensureStyleElement('alphanix-pip-style', PIP_CSS);
                    if (IS_MINI) {
                        ensureStyleElement('alphanix-mini-style', MINI_CSS);
                        if (window.AlphanixBridge && document.title) {
                            window.AlphanixBridge.onTitleUpdated(document.title);
                        }
                    }
                }

                function handleAdAudio() {
                    const players = document.querySelectorAll('.html5-video-player');
                    const videos = document.querySelectorAll('video');

                    let anyAdShowing = false;
                    players.forEach(p => {
                        if (p.classList.contains('ad-showing')) {
                            anyAdShowing = true;
                        }
                    });

                    videos.forEach(v => {
                        const inAd = anyAdShowing || Boolean(v.closest('.ad-showing'));
                        if (inAd) {
                            if (!v.muted) v.muted = true;
                        } else {
                            if (v.muted && !v.dataset.userMuted) {
                                v.muted = false;
                            }
                        }
                    });
                }

                function keepMiniPlaying() {
                    if (!IS_MINI) return;
                    if (document.documentElement) {
                        document.documentElement.setAttribute('dir', 'ltr');
                    }
                    const videos = document.querySelectorAll('video');
                    videos.forEach(v => {
                        v.style.setProperty('left', '0px', 'important');
                        v.style.setProperty('top', '0px', 'important');
                        v.style.setProperty('width', '100%', 'important');
                        v.style.setProperty('height', '100%', 'important');
                        v.style.setProperty('transform', 'none', 'important');
                        if (v.paused && v.readyState >= 2) {
                            v.play().catch(() => {});
                        }
                    });
                }

                function notifyIfMainVideoOpened() {
                    if (IS_MINI) return;
                    const p = window.location.pathname;
                    if (p.indexOf('/watch') !== -1 || p.indexOf('/shorts') !== -1) {
                        if (window.AlphanixBridge && window.AlphanixBridge.onMainVideoOpened) {
                            window.AlphanixBridge.onMainVideoOpened();
                        }
                    }
                }

                function applyAll() {
                    try {
                        applyStylesByRoute();
                        handleAdAudio();
                        keepMiniPlaying();
                    } catch (err) {
                        console.error('ALPHANIX_APPLY_ERROR: ' + err.message);
                    }
                }

                let applyTimer = null;
                function scheduleApplyAll() {
                    if (applyTimer) clearTimeout(applyTimer);
                    applyTimer = setTimeout(applyAll, 120);
                }

                window.__alphanixApplyAll = applyAll;
                window.__alphanixSetPipMode = function(enabled) {
                    if (!document.body) return;
                    if (enabled) {
                        document.body.classList.add('alphanix-pip');
                    } else {
                        document.body.classList.remove('alphanix-pip');
                    }
                };
                window.__alphanixForcePlay = function() {
                    const videos = document.querySelectorAll('video');
                    videos.forEach(v => {
                        if (v.paused && v.readyState >= 2) {
                            v.play().catch(() => {});
                        }
                    });
                };

                if (IS_MINI && !window.__alphanixMiniWatchdog) {
                    window.__alphanixMiniWatchdog = setInterval(keepMiniPlaying, 1500);
                }

                let lastHref = window.location.href;
                const observer = new MutationObserver(() => {
                    if (window.location.href !== lastHref) {
                        lastHref = window.location.href;
                        notifyIfMainVideoOpened();
                    }
                    scheduleApplyAll();
                });

                observer.observe(document.documentElement, {
                    childList: true,
                    subtree: true,
                    attributes: true,
                    attributeFilter: ['class', 'href']
                });

                window.addEventListener('popstate', () => {
                    notifyIfMainVideoOpened();
                    scheduleApplyAll();
                });
                window.addEventListener('hashchange', () => {
                    notifyIfMainVideoOpened();
                    scheduleApplyAll();
                });
                document.addEventListener('visibilitychange', scheduleApplyAll);

                notifyIfMainVideoOpened();
                applyAll();
            })();
        """.trimIndent()
    }

    private fun setupWebViewSettings(targetWebView: WebView, isMini: Boolean) {
        targetWebView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
//        WebView.setWebContentsDebuggingEnabled(true)
        WebView.setWebContentsDebuggingEnabled(applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)

        val settings = targetWebView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.allowFileAccess = true
        settings.allowContentAccess = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            settings.safeBrowsingEnabled = false
        }

        // LOAD_DEFAULT باعث می‌شود اسکریپت‌های استاتیک دارای هدر کش از کش محلی خوانده شوند
        // ولی فید و لیست ویدیوها هنگام اسکرول یا رفرش همیشه تازه از سرور گرفته شوند
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.userAgentString = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        if (isMini) {
            settings.useWideViewPort = false
            settings.loadWithOverviewMode = true
            targetWebView.setInitialScale(0)
        } else {
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
        }

        settings.setSupportZoom(false)
        settings.loadsImagesAutomatically = true

        targetWebView.addJavascriptInterface(BridgeInterface(), "AlphanixBridge")

        if (!isMini) {
            targetWebView.webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (customView != null) {
                        onHideCustomView()
                        return
                    }
                    customView = view
                    customViewCallback = callback
                    webView.visibility = View.GONE

                    val decorView = window.decorView as FrameLayout
                    fullscreenContainer = FrameLayout(this@MainActivity).apply {
                        setBackgroundColor(Color.BLACK)
                        addView(
                            customView,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        )
                    }
                    decorView.addView(
                        fullscreenContainer,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )

                    @Suppress("DEPRECATION")
                    window.decorView.systemUiVisibility = (
                            View.SYSTEM_UI_FLAG_FULLSCREEN
                                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            )
                    requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    webView.keepScreenOn = true
                }

                override fun onHideCustomView() {
                    if (customView == null) return
                    val decorView = window.decorView as FrameLayout
                    decorView.removeView(fullscreenContainer)
                    fullscreenContainer = null
                    customView = null
                    customViewCallback = null
                    webView.visibility = View.VISIBLE

                    @Suppress("DEPRECATION")
                    window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
                    requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    customViewCallback?.onCustomViewHidden()
                    updateKeepScreenOn()
                }

                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    consoleMessage?.let { Log.d(TAG, "JS_LOG: ${it.message()}") }
                    return true
                }
            }
        }

        targetWebView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val targetUrl = request?.url?.toString()
                if (!isMini && isVideoUrl(targetUrl)) {
                    dismissMiniPlayerOnNewVideo(targetUrl)
                }
                return false
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                view?.evaluateJavascript("if(window.__alphanixApplyAll) window.__alphanixApplyAll();", null)
                if (!isMini) {
                    dismissMiniPlayerOnNewVideo(url)
                    trackUrlNavigation(url)
                    updateKeepScreenOn(url)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url?.contains("youtube.com") == true) {
                    view?.evaluateJavascript(buildSpaScript(isMini), null)
                    if (!isMini) {
                        dismissMiniPlayerOnNewVideo(url)
                        trackUrlNavigation(url)
                        updateKeepScreenOn(url)
                    }
                }
                if (!isMini) {
                    swipeRefreshLayout.isRefreshing = false
                }
            }
        }
    }

    private fun updateKeepScreenOn(url: String? = webView.url) {
        val watchingMain = isMiniPlayerActive || isVideoUrl(url) || isInPictureInPictureMode
        webView.keepScreenOn = watchingMain
        window?.decorView?.keepScreenOn = watchingMain
    }

    private fun isCurrentlyWatchingVideo(): Boolean {
        return isMiniPlayerActive || isVideoUrl(webView.url)
    }

    private fun setupOnBackPressed() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    customView != null -> webView.webChromeClient?.onHideCustomView()
                    isVideoUrl(webView.url) -> moveCurrentVideoToMiniPlayer()
                    isMiniPlayerActive -> hideMiniPlayer()
                    webView.canGoBack() -> webView.goBack()
                    else -> moveTaskToBack(true)
                }
            }
        })
    }

    private fun updatePipParams() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val builder = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.setAutoEnterEnabled(true)
            }

            try {
                setPictureInPictureParams(builder.build())
            } catch (e: Exception) {
                Log.e(TAG, "Failed to update PiP params: ${e.message}")
            }
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT in Build.VERSION_CODES.O until Build.VERSION_CODES.S) {
            if (!isInPictureInPictureMode && isCurrentlyWatchingVideo()) {
                try {
                    enterPictureInPictureMode(
                        PictureInPictureParams.Builder()
                            .setAspectRatio(Rational(16, 9))
                            .build()
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "enterPictureInPictureMode error: ${e.message}")
                }
            }
        }
    }

    private fun activePlayerWebView(): WebView {
        return if (isMiniPlayerActive && miniPlayerWebView != null) miniPlayerWebView!! else webView
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        updateSwipeRefreshEnabled(webView.scrollY)

        if (isInPictureInPictureMode) {
            if (!isMiniPlayerActive && isVideoUrl(webView.url)) {
                moveCurrentVideoToMiniPlayer()
            }

            miniPlayerContainer?.let { container ->
                if (miniParamsBeforePip == null) {
                    miniParamsBeforePip = container.layoutParams as? FrameLayout.LayoutParams
                }
                container.visibility = View.VISIBLE
                container.elevation = 0f
                if (container.background is GradientDrawable) {
                    (container.background as GradientDrawable).cornerRadius = 0f
                }
                container.layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            (miniPlayerContainer?.getChildAt(1) as? View)?.visibility = View.GONE
        } else {
            miniPlayerContainer?.let { container ->
                val density = resources.displayMetrics.density
                container.elevation = 16f
                if (container.background is GradientDrawable) {
                    (container.background as GradientDrawable).cornerRadius = 12f * density
                }
                miniParamsBeforePip?.let { savedParams ->
                    container.layoutParams = FrameLayout.LayoutParams(savedParams)
                }
                container.visibility = if (isMiniPlayerActive) View.VISIBLE else View.GONE
            }
            (miniPlayerContainer?.getChildAt(1) as? View)?.visibility = View.VISIBLE
        }

        updateKeepScreenOn()

        val jsFlag = if (isInPictureInPictureMode) "true" else "false"
        webView.evaluateJavascript(
            "if(window.__alphanixSetPipMode) window.__alphanixSetPipMode($jsFlag);",
            null
        )
        miniPlayerWebView?.evaluateJavascript(
            "if(window.__alphanixSetPipMode) window.__alphanixSetPipMode($jsFlag);",
            null
        )

        if (isInPictureInPictureMode) {
            activePlayerWebView().postDelayed({
                activePlayerWebView().evaluateJavascript(
                    "if(window.__alphanixForcePlay) window.__alphanixForcePlay();",
                    null
                )
            }, 350)
        } else {
            webView.evaluateJavascript(
                "if(window.__alphanixApplyAll) window.__alphanixApplyAll();",
                null
            )
            miniPlayerWebView?.evaluateJavascript(
                "if(window.__alphanixApplyAll) window.__alphanixApplyAll();",
                null
            )
        }
    }
}

package com.yoruc.multilive

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray

/**
 * The site itself, for logging in and picking a stream. While a page plays, the address of the
 * video stream is noticed here and handed to the clean player.
 */
class BrowserActivity : Activity() {

    companion object {
        fun open(context: Context, url: String) =
            context.startActivity(Intent(context, BrowserActivity::class.java).putExtra("url", url))

        private val crashes = ArrayList<Long>()

        private const val SCAN = """(function(){var o=[];try{document.querySelectorAll('video,video source').forEach(function(v){
            [v.currentSrc,v.src,v.getAttribute&&v.getAttribute('src')].forEach(function(u){if(u&&/^https?:/.test(u))o.push(u)})})}catch(e){}
            return JSON.stringify(o)})()"""
        private const val SILENCE = """(function(){try{document.querySelectorAll('video,audio').forEach(function(v){
            try{v.muted=true;v.pause()}catch(e){}})}catch(e){}})()"""
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var web: WebView
    private lateinit var titleView: TextView
    private lateinit var star: ImageView
    private lateinit var progress: ProgressBar
    private lateinit var playButton: TextView

    /** Stream addresses seen on the current page, first seen first; the key drops the query. */
    private val streams = LinkedHashMap<String, String>()
    private var pageUrl = ""
    private var autoOpenedFor: String? = null
    private var inPlayer = false
    private var popup: WebView? = null
    private lateinit var popupHolder: FrameLayout

    private val scan = object : Runnable {
        override fun run() {
            if (!inPlayer && !isDestroyed) {
                web.evaluateJavascript(SCAN) { res ->
                    try {
                        val arr = JSONArray(JSONArray("[$res]").getString(0))
                        for (i in 0 until arr.length()) arr.getString(i).let { if (Platforms.isDirectStream(it)) addStream(it) }
                    } catch (_: Throwable) {}
                }
            }
            ui.postDelayed(this, 2000)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
        }
        fun icon(res: Int, desc: String, click: () -> Unit) = ImageView(this).apply {
            setImageResource(res)
            contentDescription = desc
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundResource(android.R.drawable.list_selector_background)
            setOnClickListener { click() }
            bar.addView(this, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        icon(R.drawable.ic_close, "Close") { finish() }
        titleView = TextView(this).apply {
            textSize = 14f
            maxLines = 1
            setTextColor(getColor(R.color.text))
            setPadding(dp(6), 0, dp(6), 0)
        }
        bar.addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        star = icon(R.drawable.ic_star, "Favorite") {
            val on = prefs.toggleFavorite(web.title ?: "", pageUrl)
            star.setImageResource(if (on) R.drawable.ic_star_on else R.drawable.ic_star)
        }
        icon(R.drawable.ic_refresh, "Reload") { web.reload() }
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        root.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)))

        val frame = FrameLayout(this)
        web = WebView(this)
        frame.addView(web, FrameLayout.LayoutParams(-1, -1))
        playButton = TextView(this).apply {
            text = "▶  Open clean player"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(22), 0, dp(22), 0)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(26).toFloat()
                setColor(getColor(R.color.accent))
            }
            elevation = dp(6).toFloat()
            visibility = View.GONE
            setOnClickListener { openPlayer() }
            setOnLongClickListener { chooseStream(); true }
        }
        frame.addView(playButton, FrameLayout.LayoutParams(-2, dp(52), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(22) })
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        popupHolder = frame
        configure(web)

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                sniff(request)
                return null
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = isAppLink(request)
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                // The page's process died (out of memory or a crash): start the page again, keep the app.
                val url = pageUrl.ifEmpty { intent.getStringExtra("url") ?: "" }
                intent.putExtra("url", url)
                ui.post { if (!isDestroyed) restartAfterCrash() }
                return true
            }
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) = pageChanged(url)
            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) = pageChanged(url)
        }
        try {
            ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                    sniff(request)
                    return null
                }
            })
        } catch (_: Throwable) {}
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                progress.progress = p
                progress.visibility = if (p >= 100) View.INVISIBLE else View.VISIBLE
            }
            override fun onReceivedTitle(view: WebView, title: String?) { titleView.text = title ?: "" }
            override fun onPermissionRequest(request: PermissionRequest) = request.deny()
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                // Only windows the viewer asked for by tapping (sign-in), not ones a page opens by itself.
                if (!isUserGesture) return false
                return openPopup(resultMsg)
            }
        }

        web.loadUrl(intent.getStringExtra("url") ?: "about:blank")
        ui.postDelayed(scan, 2000)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configure(w: WebView) {
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            useWideViewPort = true
            loadWithOverviewMode = true
            // "Sign in with Google / Facebook / Apple" opens a small window that reports back to the page.
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            // Sites (and Google sign-in) refuse "in-app browsers"; this is the normal Chrome signature.
            userAgentString = userAgentString.replace("; wv", "").replace(Regex("""Version/\d+\.\d+\s"""), "")
            // Do not announce the app's name with every request, as an in-app browser would.
            try {
                if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                    WebSettingsCompat.setRequestedWithHeaderOriginAllowList(this, emptySet())
                }
            } catch (_: Throwable) {}
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
    }

    /** "Open in the app" links (intent:, market:, bigolive:, ...) go nowhere. */
    private fun isAppLink(request: WebResourceRequest): Boolean {
        val scheme = request.url.scheme ?: ""
        return scheme != "http" && scheme != "https" && scheme != "about" && scheme != "blob" && scheme != "data"
    }

    private fun openPopup(resultMsg: Message): Boolean {
        val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
        closePopup()
        val p = WebView(this)
        configure(p)
        p.setBackgroundColor(0xFFFFFFFF.toInt())
        p.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = isAppLink(request)
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                ui.post { if (!isDestroyed) restartAfterCrash() }
                return true
            }
        }
        p.webChromeClient = object : WebChromeClient() {
            override fun onCloseWindow(window: WebView) = closePopup()
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                // A sign-in window that wants another window: reuse this one.
                val t = resultMsg.obj as? WebView.WebViewTransport ?: return false
                t.webView = view
                resultMsg.sendToTarget()
                return true
            }
        }
        popup = p
        popupHolder.addView(p, FrameLayout.LayoutParams(-1, -1))
        playButton.visibility = View.GONE
        titleView.text = "Sign in  (Back closes this window)"
        transport.webView = p
        resultMsg.sendToTarget()
        return true
    }

    private fun restartAfterCrash() {
        val now = System.currentTimeMillis()
        crashes.removeAll { now - it > 60_000 }
        crashes.add(now)
        if (crashes.size > 2) {
            Toast.makeText(this, "This page keeps crashing. Try again in a moment.", Toast.LENGTH_LONG).show()
            finish()
        } else recreate()
    }

    private fun closePopup() {
        val p = popup ?: return
        popup = null
        popupHolder.removeView(p)
        p.destroy()
        titleView.text = web.title ?: ""
        if (streams.isNotEmpty()) playButton.visibility = View.VISIBLE
    }

    private fun sniff(request: WebResourceRequest) {
        val url = request.url.toString()
        if (Platforms.isDirectStream(url)) ui.post { addStream(url) }
    }

    private fun pageChanged(url: String) {
        val clean = url.substringBefore('#')
        if (clean == pageUrl) return
        pageUrl = clean
        streams.clear()
        playButton.visibility = View.GONE
        if (autoOpenedFor != clean) autoOpenedFor = null
        star.setImageResource(if (prefs.isFavorite(clean)) R.drawable.ic_star_on else R.drawable.ic_star)
    }

    private fun addStream(url: String) {
        if (isDestroyed) return
        val key = url.substringBefore('?')
        val isNew = key !in streams
        streams[key] = url // keep the newest address: its access token is the freshest
        if (!isNew) return
        if (popup == null) playButton.visibility = View.VISIBLE
        val platform = Platforms.forUrl(pageUrl)
        if (prefs.autoOpen && !inPlayer && autoOpenedFor == null && platform != null && platform.streamPage.containsMatchIn(pageUrl)) {
            autoOpenedFor = pageUrl
            ui.postDelayed({ if (!inPlayer && !isDestroyed && pageUrl == autoOpenedFor) openPlayer() }, 700)
        }
    }

    private fun openPlayer(first: String? = null) {
        if (streams.isEmpty() || inPlayer) return
        val list = streams.values.toMutableList()
        if (first != null) { list.remove(first); list.add(0, first) }
        inPlayer = true
        autoOpenedFor = pageUrl
        web.evaluateJavascript(SILENCE, null)
        web.onPause()
        val platform = Platforms.forUrl(pageUrl)
        PlayerActivity.open(
            this, list, web.title ?: pageUrl, pageUrl, web.settings.userAgentString,
            platform?.id ?: (try { java.net.URI(pageUrl).host } catch (_: Throwable) { null } ?: "live")
        )
    }

    private fun chooseStream() {
        val list = streams.values.toList()
        if (list.isEmpty()) return
        val names = list.map { it.substringBefore('?').substringAfterLast('/').ifEmpty { it } + "\n" + (try { java.net.URI(it).host } catch (_: Throwable) { "" }) }
        AlertDialog.Builder(this).setTitle("Streams found on this page")
            .setItems(names.toTypedArray()) { _, i -> openPlayer(list[i]) }
            .show()
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
        if (inPlayer) {
            // Back from the player: return to the list of streams instead of the stream's page.
            inPlayer = false
            if (web.canGoBack()) web.goBack()
        }
    }

    override fun onPause() {
        super.onPause()
        if (!inPlayer) web.onPause()
        CookieManager.getInstance().flush()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val p = popup
        when {
            p != null -> if (p.canGoBack()) p.goBack() else closePopup()
            web.canGoBack() -> web.goBack()
            else -> super.onBackPressed()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        ui.removeCallbacksAndMessages(null)
        if (::web.isInitialized) {
            popup?.destroy()
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        }
    }
}

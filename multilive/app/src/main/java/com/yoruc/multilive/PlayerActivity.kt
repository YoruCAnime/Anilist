package com.yoruc.multilive

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The clean player: only the stream's picture and sound, no chat, gifts or pop-ups, because
 * those belong to the web page and the page is not shown here at all.
 */
class PlayerActivity : Activity(), Player.Listener {

    companion object {
        fun open(context: Context, urls: List<String>, title: String, referer: String?, ua: String?, label: String) {
            context.startActivity(
                Intent(context, PlayerActivity::class.java)
                    .putStringArrayListExtra("urls", ArrayList(urls))
                    .putExtra("title", title).putExtra("referer", referer).putExtra("ua", ua).putExtra("label", label)
            )
        }

        fun openFile(context: Context, file: File) =
            open(context, listOf(Uri.fromFile(file).toString()), file.name, null, null, "clip")

        private val SPEEDS = floatArrayOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 3f)
    }

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var player: ExoPlayer
    private lateinit var pipeline: VideoPipeline
    private val tap = AudioTap()

    private var urls: List<String> = emptyList()
    private var urlIndex = 0
    private var label = ""
    private var everPlayed = false
    private var retries = 0
    private var resumeOnStart = true

    private var videoW = 0
    private var videoH = 0
    private var viewW = 1
    private var viewH = 1
    private var scale = VideoPipeline.Scale.FIT
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f

    private var recorder: Recorder? = null
    private var recFile: File? = null
    private var recStartMs = 0L

    private var locked = false
    private var seeking = false
    private var speed = 1f
    private var liveBase = Long.MIN_VALUE

    private lateinit var controls: View
    private lateinit var spinner: View
    private lateinit var messageBox: View
    private lateinit var message: TextView
    private lateinit var hint: TextView
    private lateinit var recBadge: TextView
    private lateinit var unlock: View
    private lateinit var flash: View
    private lateinit var playBtn: ImageView
    private lateinit var recordBtn: ImageView
    private lateinit var muteBtn: ImageView
    private lateinit var speedBtn: TextView
    private lateinit var slowBtn: TextView
    private lateinit var liveBtn: TextView
    private lateinit var position: TextView
    private lateinit var seek: SeekBar

    private val hideControls = Runnable { if (!locked) controls.visibility = View.GONE }
    private val hideHint = Runnable { hint.visibility = View.GONE }
    private val hideUnlock = Runnable { unlock.visibility = View.GONE }
    private val tick = object : Runnable {
        override fun run() {
            updateProgress()
            ui.postDelayed(this, 500)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        prefs = Prefs(this)
        urls = intent.getStringArrayListExtra("urls") ?: intent.getStringArrayExtra("urls")?.toList() ?: emptyList()
        label = intent.getStringExtra("label") ?: ""
        if (urls.isEmpty()) { finish(); return }

        controls = findViewById(R.id.controls)
        spinner = findViewById(R.id.spinner)
        messageBox = findViewById(R.id.messageBox)
        message = findViewById(R.id.message)
        hint = findViewById(R.id.hint)
        recBadge = findViewById(R.id.recBadge)
        unlock = findViewById(R.id.unlock)
        flash = findViewById(R.id.flash)
        playBtn = findViewById(R.id.play)
        recordBtn = findViewById(R.id.record)
        muteBtn = findViewById(R.id.mute)
        speedBtn = findViewById(R.id.speed)
        slowBtn = findViewById(R.id.slow)
        liveBtn = findViewById(R.id.live)
        position = findViewById(R.id.position)
        seek = findViewById(R.id.seek)
        findViewById<TextView>(R.id.title).text = intent.getStringExtra("title") ?: ""

        // ---- player ----
        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(15_000)
        intent.getStringExtra("ua")?.let { http.setUserAgent(it) }
        intent.getStringExtra("referer")?.let { ref ->
            val headers = HashMap<String, String>()
            headers["Referer"] = ref
            try {
                val u = Uri.parse(ref)
                headers["Origin"] = u.scheme + "://" + u.authority
            } catch (_: Throwable) {}
            http.setDefaultRequestProperties(headers)
        }
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(8_000, 40_000, 1_000, 2_000)
            .setBackBuffer(30_000, true) // makes "back 10 seconds" instant
            .build()
        player = ExoPlayer.Builder(this, TapRenderersFactory(this, tap))
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http)))
            .setLoadControl(load)
            .build()
        player.addListener(this)

        pipeline = VideoPipeline { surface -> if (!isDestroyed) player.setVideoSurface(surface) }
        val surfaceView = findViewById<SurfaceView>(R.id.surface)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {}
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                viewW = max(1, width); viewH = max(1, height)
                pipeline.setDisplaySurface(holder.surface, width, height)
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) = pipeline.setDisplaySurface(null, 0, 0)
        })

        // ---- touch: tap = controls, double tap = fit / fill, pinch = zoom, drag = move ----
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                zoom = (zoom * d.scaleFactor).coerceIn(1f, 6f)
                if (zoom == 1f && scale == VideoPipeline.Scale.FIT) { panX = 0f; panY = 0f }
                applyView()
                return true
            }
        })
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (locked) {
                    unlock.visibility = View.VISIBLE
                    ui.removeCallbacks(hideUnlock)
                    ui.postDelayed(hideUnlock, 2500)
                } else if (controls.visibility == View.VISIBLE) controls.visibility = View.GONE else showControls()
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (zoom > 1f) { zoom = 1f; panX = 0f; panY = 0f; applyView() } else toggleScale()
                return true
            }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (zoom == 1f && scale == VideoPipeline.Scale.FIT) return false
                panX = (panX - dx * 2f / viewW).coerceIn(-zoom * 2f, zoom * 2f)
                panY = (panY + dy * 2f / viewH).coerceIn(-zoom * 2f, zoom * 2f)
                applyView()
                return true
            }
        })
        surfaceView.setOnTouchListener { _, ev ->
            if (!locked) pinch.onTouchEvent(ev)
            if (!locked || ev.pointerCount == 1) gestures.onTouchEvent(ev)
            true
        }

        // ---- buttons ----
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.retry).setOnClickListener { retries = 0; reload() }
        findViewById<View>(R.id.replay).setOnClickListener { touch(); player.seekTo(max(0L, player.currentPosition - 10_000)) }
        playBtn.setOnClickListener { touch(); if (player.playWhenReady) player.pause() else player.play() }
        slowBtn.setOnClickListener { touch(); setSpeed(if (speed == 0.5f) 1f else 0.5f) }
        slowBtn.setOnLongClickListener { touch(); setSpeed(0.25f); true }
        speedBtn.setOnClickListener { v ->
            touch()
            PopupMenu(this, v).apply {
                SPEEDS.forEachIndexed { i, s -> menu.add(0, i, i, speedLabel(s) + if (s == speed) "  ✓" else "") }
                setOnMenuItemClickListener { setSpeed(SPEEDS[it.itemId]); true }
                show()
            }
        }
        liveBtn.setOnClickListener { touch(); goLive() }
        findViewById<View>(R.id.snap).setOnClickListener { touch(); snapshot() }
        recordBtn.setOnClickListener { touch(); if (recorder == null) startRecording() else stopRecording() }
        muteBtn.setOnClickListener {
            touch()
            val muted = player.volume > 0f
            player.volume = if (muted) 0f else 1f
            muteBtn.setImageResource(if (muted) R.drawable.ic_mute else R.drawable.ic_volume)
        }
        findViewById<View>(R.id.fit).setOnClickListener { touch(); toggleScale() }
        findViewById<View>(R.id.gallery).setOnClickListener { startActivity(Intent(this, GalleryActivity::class.java)) }
        findViewById<View>(R.id.rotate).setOnClickListener {
            touch()
            val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        findViewById<View>(R.id.pip).setOnClickListener { enterPip() }
        findViewById<View>(R.id.lock).setOnClickListener {
            locked = true
            controls.visibility = View.GONE
            showHint("Screen locked. Tap, then the lock, to unlock.")
        }
        unlock.setOnClickListener { locked = false; unlock.visibility = View.GONE; showControls() }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, progress: Int, fromUser: Boolean) {}
            override fun onStartTrackingTouch(s: SeekBar) { seeking = true; ui.removeCallbacks(hideControls) }
            override fun onStopTrackingTouch(s: SeekBar) {
                seeking = false
                val d = player.duration
                if (d != C.TIME_UNSET && d > 0) player.seekTo(d * s.progress / s.max)
                touch()
            }
        })

        reload()
        showControls()
        ui.post(tick)

        // Development check (this screen cannot be started by other apps): snapshot, record, slow-mo.
        val t = intent.getIntExtra("selftest", 0) * 1000L
        if (t > 0) {
            ui.postDelayed({ showControls(); snapshot() }, t)
            ui.postDelayed({ startRecording() }, t + 3000)
            ui.postDelayed({ setSpeed(0.5f) }, t + 11000)
            ui.postDelayed({ stopRecording() }, t + 19000)
        }
    }

    // ---- playback ---------------------------------------------------------------------------

    private fun reload() {
        val url = urls[urlIndex.coerceIn(0, urls.size - 1)]
        val item = MediaItem.Builder().setUri(url)
            // Speed is the viewer's choice here; the player must not nudge it to chase "live".
            .setLiveConfiguration(MediaItem.LiveConfiguration.Builder().setMinPlaybackSpeed(1f).setMaxPlaybackSpeed(1f).build())
        when (Platforms.STREAM.find(url)?.groupValues?.get(1)?.lowercase()) {
            "m3u8" -> item.setMimeType(MimeTypes.APPLICATION_M3U8)
            "mpd" -> item.setMimeType(MimeTypes.APPLICATION_MPD)
        }
        messageBox.visibility = View.GONE
        spinner.visibility = View.VISIBLE
        liveBase = Long.MIN_VALUE
        player.setMediaItem(item.build())
        player.prepare()
        player.playWhenReady = true
    }

    private fun goLive() {
        setSpeed(1f)
        liveBase = Long.MIN_VALUE
        if (player.isCurrentMediaItemLive) player.seekToDefaultPosition()
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
    }

    private fun setSpeed(s: Float) {
        speed = s
        player.playbackParameters = PlaybackParameters(s)
        speedBtn.text = speedLabel(s)
        slowBtn.alpha = if (s < 1f) 1f else 0.75f
        slowBtn.text = if (s < 1f) "Slow-mo ${speedLabel(s)}" else "Slow-mo"
        if (s > 1f && player.isCurrentMediaItemLive && behindLiveMs() < 4_000) {
            showHint("Faster than 1x works once you are behind live (after slow-mo or going back).")
        }
    }

    private fun speedLabel(s: Float) = (if (s == s.toInt().toFloat()) s.toInt().toString() else s.toString()) + "x"

    /** Distance from live as the player reports it; only differences of it mean something. */
    private fun rawBehindMs(): Long {
        val off = player.currentLiveOffset
        if (off != C.TIME_UNSET) return off
        val d = player.duration
        return if (d == C.TIME_UNSET) 0 else d - player.currentPosition
    }

    /** How far behind the normal live position we are (slow-mo and going back add to it). */
    private fun behindLiveMs(): Long = if (liveBase == Long.MIN_VALUE) 0 else max(0L, rawBehindMs() - liveBase)

    override fun onVideoSizeChanged(size: VideoSize) {
        if (size.width <= 0 || size.height <= 0) return
        videoW = (size.width * size.pixelWidthHeightRatio).roundToInt()
        videoH = size.height
        pipeline.setVideoSize(videoW, videoH)
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        tap.playing = isPlaying
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        playBtn.setImageResource(if (playWhenReady) R.drawable.ic_pause else R.drawable.ic_play)
    }

    override fun onPlaybackStateChanged(state: Int) {
        spinner.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
        when (state) {
            Player.STATE_READY -> {
                everPlayed = true; retries = 0; messageBox.visibility = View.GONE
                if (liveBase == Long.MIN_VALUE && player.isCurrentMediaItemLive) liveBase = rawBehindMs()
            }
            Player.STATE_BUFFERING ->
                // Caught up with live while fast-forwarding: nothing left to speed through.
                if (speed > 1f && player.isCurrentMediaItemLive && everPlayed && player.totalBufferedDuration < 500) {
                    setSpeed(1f)
                    showHint("Caught up with live, back to 1x")
                }
            Player.STATE_ENDED -> showMessage(if (label == "clip") "End of the clip." else "The stream ended.")
            else -> {}
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            // Slow motion fell out of what the server still keeps: continue from live.
            liveBase = Long.MIN_VALUE
            player.seekToDefaultPosition()
            player.prepare()
            showHint("Too far behind, continuing from live")
            return
        }
        if (!everPlayed && urlIndex + 1 < urls.size) {
            urlIndex++
            reload()
            return
        }
        if (retries < 4) {
            retries++
            spinner.visibility = View.VISIBLE
            ui.postDelayed({
                if (!isDestroyed) {
                    if (player.isCurrentMediaItemLive) player.seekToDefaultPosition()
                    player.prepare()
                }
            }, 1500L * retries)
        } else {
            showMessage("This stream stopped or can't be played here.\n(${error.errorCodeName})")
        }
    }

    private fun updateProgress() {
        val rec = recorder
        if (rec != null) recBadge.text = clock(System.currentTimeMillis() - recStartMs)
        if (controls.visibility != View.VISIBLE) return
        val d = player.duration
        val p = player.currentPosition
        val live = player.isCurrentMediaItemLive
        val known = d != C.TIME_UNSET && d > 0
        seek.isEnabled = known && player.isCurrentMediaItemSeekable
        if (known && !seeking) seek.progress = (p * seek.max / d).toInt().coerceIn(0, seek.max)
        if (live) {
            val behind = behindLiveMs()
            val atLive = behind < 3_000 && speed >= 1f
            position.text = if (!known || atLive) "" else "-" + clock(behind)
            liveBtn.visibility = View.VISIBLE
            liveBtn.text = if (atLive) "● LIVE" else "GO LIVE"
            liveBtn.setTextColor(getColor(if (atLive) R.color.rec else R.color.text))
        } else {
            position.text = if (known) clock(p) + " / " + clock(d) else clock(p)
            liveBtn.visibility = View.GONE
        }
    }

    // ---- snapshot and recording -------------------------------------------------------------

    private fun snapshot() {
        flash.animate().cancel()
        flash.alpha = 0.6f
        flash.animate().alpha(0f).setDuration(220).start()
        val app = applicationContext
        val png = prefs.png
        val autoSave = prefs.autoSave
        pipeline.snapshot { bmp ->
            if (bmp == null) {
                ui.post { showHint("No picture yet") }
                return@snapshot
            }
            App.io.execute {
                val f = Gallery.newFile(app, "SNAP", label, if (png) "png" else "jpg")
                val ok = try {
                    FileOutputStream(f).use {
                        bmp.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 95, it)
                    }
                } catch (e: Throwable) { e.printStackTrace(); false }
                bmp.recycle()
                val phone = ok && autoSave && Gallery.saveToPhone(app, f)
                ui.post {
                    showHint(if (!ok) "Snapshot failed" else if (phone) "Snapshot saved (also in the phone gallery)" else "Snapshot saved")
                }
            }
        }
    }

    private fun startRecording() {
        if (videoW <= 0 || videoH <= 0) { showHint("Wait for the picture first"); return }
        val cap = if (prefs.record720) 1280 else 1920
        var w = videoW
        var h = videoH
        val longSide = max(w, h)
        if (longSide > cap) {
            val k = cap.toFloat() / longSide
            w = (w * k).roundToInt(); h = (h * k).roundToInt()
        }
        w = max(16, w / 2 * 2); h = max(16, h / 2 * 2)
        val bitrate = (w.toLong() * h * 30 * 14 / 100).toInt().coerceIn(2_500_000, 16_000_000)
        val f = Gallery.newFile(this, "REC", label, "mp4")
        try {
            val r = Recorder(f, w, h, bitrate, tap)
            pipeline.startEncoder(r.inputSurface, w, h, r.startNs)
            recorder = r
            recFile = f
            recStartMs = System.currentTimeMillis()
            recordBtn.setImageResource(R.drawable.ic_stop)
            recBadge.text = "0:00"
            recBadge.visibility = View.VISIBLE
        } catch (e: Throwable) {
            e.printStackTrace()
            f.delete()
            showHint("Recording could not start")
        }
    }

    private fun stopRecording() {
        val r = recorder ?: return
        val f = recFile
        recorder = null
        recFile = null
        recordBtn.setImageResource(R.drawable.ic_rec)
        recBadge.visibility = View.GONE
        pipeline.stopEncoder()
        val app = applicationContext
        val autoSave = prefs.autoSave
        App.io.execute {
            val ok = r.stop()
            val phone = ok && autoSave && f != null && Gallery.saveToPhone(app, f)
            ui.post {
                if (!isDestroyed) {
                    showHint(if (!ok) "Recording was empty, nothing saved" else if (phone) "Recording saved (also in the phone gallery)" else "Recording saved to the gallery")
                }
            }
        }
    }

    // ---- screen -----------------------------------------------------------------------------

    private fun toggleScale() {
        scale = if (scale == VideoPipeline.Scale.FIT) VideoPipeline.Scale.FILL else VideoPipeline.Scale.FIT
        zoom = 1f; panX = 0f; panY = 0f
        applyView()
        showHint(if (scale == VideoPipeline.Scale.FIT) "Fit" else "Fill the screen")
    }

    private fun applyView() = pipeline.setView(scale, zoom, panX, panY)

    private fun showControls() {
        if (isInPictureInPictureMode) return
        controls.visibility = View.VISIBLE
        updateProgress()
        touch()
    }

    private fun touch() {
        ui.removeCallbacks(hideControls)
        ui.postDelayed(hideControls, 4500)
    }

    private fun showHint(text: String) {
        hint.text = text
        hint.visibility = View.VISIBLE
        ui.removeCallbacks(hideHint)
        ui.postDelayed(hideHint, 2600)
    }

    private fun showMessage(text: String) {
        spinner.visibility = View.GONE
        message.text = text
        messageBox.visibility = View.VISIBLE
    }

    private fun enterPip() {
        val w = if (videoW > 0) videoW else 16
        val h = if (videoH > 0) videoH else 9
        val ratio = (w.toFloat() / h).coerceIn(0.42f, 2.38f)
        try {
            enterPictureInPictureMode(
                PictureInPictureParams.Builder().setAspectRatio(Rational((ratio * 1000).toInt(), 1000)).build()
            )
        } catch (e: Throwable) {
            showHint("Small window is not available")
        }
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(inPip, newConfig)
        if (inPip) {
            controls.visibility = View.GONE
            hint.visibility = View.GONE
            unlock.visibility = View.GONE
        } else if (!locked) showControls()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.insetsController?.let {
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            it.hide(WindowInsets.Type.systemBars())
        }
    }

    override fun onStart() {
        super.onStart()
        if (::player.isInitialized && resumeOnStart) player.play()
    }

    override fun onStop() {
        super.onStop()
        if (!::player.isInitialized) return
        stopRecording()
        resumeOnStart = player.playWhenReady
        player.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        ui.removeCallbacksAndMessages(null)
        if (::player.isInitialized) {
            player.removeListener(this)
            player.release()
            pipeline.release()
        }
    }
}

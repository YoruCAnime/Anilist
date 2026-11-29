package com.yoruc.multilive

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max

/**
 * The decoder draws into [inputSurface]. Every frame is then drawn by us to the screen, and,
 * while recording, to the encoder. Snapshots are read from the same frame. Because recordings
 * and snapshots are taken from the video frames themselves and never from the screen, they
 * cannot contain buttons, bars or anything else, and they cannot come out black.
 */
class VideoPipeline(private val onReady: (Surface) -> Unit) {

    enum class Scale { FIT, FILL }

    private val thread = HandlerThread("ml-gl").apply { start() }
    private val gl = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE

    private var displaySurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var viewW = 0
    private var viewH = 0

    private var encSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encW = 0
    private var encH = 0
    private var encStartNs = 0L
    private var encLastPtsNs = -1L

    private var program = 0
    private var aPos = 0
    private var aTex = 0
    private var uMvp = 0
    private var uTex = 0
    private var texId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private val stMatrix = FloatArray(16)
    private val mvp = FloatArray(16)
    private var hasFrame = false
    private var released = false

    private var videoW = 0
    private var videoH = 0
    private var scale = Scale.FIT
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f

    private val quad: FloatBuffer = floatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val uv: FloatBuffer = floatBuffer(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))

    init {
        gl.post {
            try {
                initGl()
                val s = inputSurface!!
                main.post { if (!released) onReady(s) }
            } catch (e: Throwable) {
                e.printStackTrace()
            }
        }
    }

    // ---- public, callable from any thread ---------------------------------------------------

    fun setDisplaySurface(surface: Surface?, w: Int, h: Int) = runBlocking {
        if (displaySurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
            EGL14.eglDestroySurface(eglDisplay, displaySurface)
            displaySurface = EGL14.EGL_NO_SURFACE
        }
        if (surface != null && surface.isValid && eglConfig != null) {
            displaySurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
            viewW = w
            viewH = h
            drawDisplay()
        }
    }

    fun setDisplaySize(w: Int, h: Int) = gl.post { viewW = w; viewH = h; drawDisplay() }

    fun setVideoSize(w: Int, h: Int) = gl.post { videoW = w; videoH = h; drawDisplay() }

    fun setView(scale: Scale, zoom: Float, panX: Float, panY: Float) = gl.post {
        this.scale = scale; this.zoom = zoom; this.panX = panX; this.panY = panY
        drawDisplay()
    }

    /** Starts copying every video frame to the encoder's surface. */
    fun startEncoder(surface: Surface, w: Int, h: Int, startNs: Long) = runBlocking {
        encSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
        encW = w; encH = h; encStartNs = startNs; encLastPtsNs = -1L
        // First frame right away, so a recording started on a paused picture is not empty.
        if (hasFrame) drawEncoder(System.nanoTime())
    }

    fun stopEncoder() = runBlocking {
        if (encSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
            EGL14.eglDestroySurface(eglDisplay, encSurface)
            encSurface = EGL14.EGL_NO_SURFACE
        }
    }

    /** Full-resolution picture of the current video frame, or null if no frame arrived yet. */
    fun snapshot(callback: (Bitmap?) -> Unit) = gl.post {
        val bmp = try { readFrame() } catch (e: Throwable) { e.printStackTrace(); null }
        callback(bmp)
    }

    fun release() {
        released = true
        gl.post {
            try {
                surfaceTexture?.setOnFrameAvailableListener(null)
                inputSurface?.release()
                surfaceTexture?.release()
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (displaySurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, displaySurface)
                    if (encSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, encSurface)
                    if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, pbuffer)
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    EGL14.eglTerminate(eglDisplay)
                }
            } catch (e: Throwable) {
                e.printStackTrace()
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            thread.quitSafely()
        }
    }

    // ---- GL thread --------------------------------------------------------------------------

    private fun runBlocking(block: () -> Unit) {
        if (released || !thread.isAlive) return
        if (Looper.myLooper() == thread.looper) { block(); return }
        val latch = CountDownLatch(1)
        gl.post {
            try { if (eglDisplay != EGL14.EGL_NO_DISPLAY) block() } catch (e: Throwable) { e.printStackTrace() }
            latch.countDown()
        }
        latch.await(3, TimeUnit.SECONDS)
    }

    private fun initGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, num, 0) && num[0] > 0) { "eglChooseConfig" }
        eglConfig = configs[0]
        eglContext = EGL14.eglCreateContext(
            eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        pbuffer = EGL14.eglCreatePbufferSurface(
            eglDisplay, eglConfig, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)

        program = buildProgram(VERTEX, FRAGMENT)
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        uMvp = GLES20.glGetUniformLocation(program, "uMvp")
        uTex = GLES20.glGetUniformLocation(program, "uTex")

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        texId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        Matrix.setIdentityM(stMatrix, 0)
        val st = SurfaceTexture(texId)
        st.setOnFrameAvailableListener({ onFrame() }, gl)
        surfaceTexture = st
        inputSurface = Surface(st)
    }

    private fun onFrame() {
        val st = surfaceTexture ?: return
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) return
        val target = if (displaySurface != EGL14.EGL_NO_SURFACE) displaySurface else pbuffer
        EGL14.eglMakeCurrent(eglDisplay, target, target, eglContext)
        st.updateTexImage()
        st.getTransformMatrix(stMatrix)
        hasFrame = true
        drawDisplay()
        if (encSurface != EGL14.EGL_NO_SURFACE) {
            val now = System.nanoTime()
            val ts = st.timestamp
            drawEncoder(if (abs(ts - now) < 1_000_000_000L) ts else now)
        }
    }

    private fun drawDisplay() {
        if (displaySurface == EGL14.EGL_NO_SURFACE || viewW <= 0 || viewH <= 0) return
        EGL14.eglMakeCurrent(eglDisplay, displaySurface, displaySurface, eglContext)
        GLES20.glViewport(0, 0, viewW, viewH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (hasFrame) {
            val va = if (videoW > 0 && videoH > 0) videoW.toFloat() / videoH else viewW.toFloat() / viewH
            val ra = viewW.toFloat() / viewH
            var sx = 1f
            var sy = 1f
            val wider = va > ra
            if (scale == Scale.FIT) { if (wider) sy = ra / va else sx = va / ra }
            else { if (wider) sx = va / ra else sy = ra / va }
            sx *= zoom; sy *= zoom
            val maxX = max(0f, sx - 1f)
            val maxY = max(0f, sy - 1f)
            Matrix.setIdentityM(mvp, 0)
            Matrix.translateM(mvp, 0, panX.coerceIn(-maxX, maxX), panY.coerceIn(-maxY, maxY), 0f)
            Matrix.scaleM(mvp, 0, sx, sy, 1f)
            drawQuad()
        }
        EGL14.eglSwapBuffers(eglDisplay, displaySurface)
    }

    private fun drawEncoder(timeNs: Long) {
        var pts = timeNs - encStartNs
        if (pts < 0) pts = 0
        if (pts <= encLastPtsNs) pts = encLastPtsNs + 1_000_000L
        encLastPtsNs = pts
        EGL14.eglMakeCurrent(eglDisplay, encSurface, encSurface, eglContext)
        GLES20.glViewport(0, 0, encW, encH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        Matrix.setIdentityM(mvp, 0)
        if (videoW > 0 && videoH > 0) {
            val va = videoW.toFloat() / videoH
            val ea = encW.toFloat() / encH
            // Only letterbox when the stream changed shape during the recording.
            if (abs(va / ea - 1f) > 0.03f) {
                if (va > ea) Matrix.scaleM(mvp, 0, 1f, ea / va, 1f) else Matrix.scaleM(mvp, 0, va / ea, 1f, 1f)
            }
        }
        drawQuad()
        EGLExt.eglPresentationTimeANDROID(eglDisplay, encSurface, pts)
        EGL14.eglSwapBuffers(eglDisplay, encSurface)
    }

    private fun readFrame(): Bitmap? {
        if (!hasFrame || videoW <= 0 || videoH <= 0) return null
        val w = videoW
        val h = videoH
        EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
        val ids = IntArray(2)
        GLES20.glGenFramebuffers(1, ids, 0)
        GLES20.glGenTextures(1, ids, 1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[1])
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ids[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, ids[1], 0)
        var bmp: Bitmap? = null
        if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) {
            GLES20.glViewport(0, 0, w, h)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            Matrix.setIdentityM(mvp, 0)
            Matrix.scaleM(mvp, 0, 1f, -1f, 1f) // GL rows are bottom-up, bitmaps top-down
            drawQuad()
            val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
            buf.rewind()
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { it.copyPixelsFromBuffer(buf) }
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glDeleteFramebuffers(1, ids, 0)
        GLES20.glDeleteTextures(1, ids, 1)
        return bmp
    }

    private fun drawQuad() {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(uTex, 1, false, stMatrix, 0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, uv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun buildProgram(vs: String, fs: String): Int {
        fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: " + GLES20.glGetShaderInfoLog(s) }
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "program: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    private fun floatBuffer(a: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }

    private companion object {
        const val EGL_RECORDABLE_ANDROID = 0x3142
        const val VERTEX = """
            attribute vec4 aPos;
            attribute vec4 aTex;
            uniform mat4 uMvp;
            uniform mat4 uTex;
            varying vec2 vTex;
            void main() {
                gl_Position = uMvp * aPos;
                vTex = (uTex * aTex).xy;
            }"""
        const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTex;
            varying vec2 vTex;
            void main() { gl_FragColor = texture2D(sTex, vTex); }"""
    }
}

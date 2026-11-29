package app.morelife.video

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 单路解码输入 + 多个 GL 输出目标：
 *
 *   SurfaceTexture(解码目标)  ──►  GL  ──┬─►  编码器输入 Surface（转码模式）
 *                                        ├─►  手机预览 Surface（临时，可随时销毁）
 *                                        └─►  离屏快照（回前台瞬间就能出画）
 *
 * 关键点：预览 Surface 的销毁/重建完全不影响解码与投送——这正是上一代实现
 * “仪表正常但手机黑屏”的根因所在。
 */
class GlCompositor(private val log: (String) -> Unit) {

    private companion object {
        const val EGL_RECORDABLE_ANDROID = 0x3142
        const val SNAPSHOT_WIDTH = 480
        const val SNAPSHOT_INTERVAL_MS = 220L

        const val VERTEX_SHADER = """
            uniform mat4 uTexMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """
    }

    private val thread = HandlerThread("morelife-gl").apply { start() }
    private var handler: Handler = Handler(thread.looper)
    private var glThreadId = thread.id

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE

    private var program = 0
    private var aPosition = 0
    private var aTexCoord = 0
    private var uTexMatrix = 0
    private var uTexture = 0

    private val texMatrix = FloatArray(16)
    private var textureId = 0

    private var surfaceTexture: android.graphics.SurfaceTexture? = null

    /** 解码器的输出目标，进程内常驻，不随界面销毁。 */
    var inputSurface: Surface? = null
        private set

    private var encoderSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderWidth = 0
    private var encoderHeight = 0

    private var previewSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    /** 当前绑定的预览 Surface 本体，用来区分“同一个 Surface 尺寸变了”和“换了 Surface”。 */
    @Volatile
    private var previewTarget: Surface? = null
    private var previewWidth = 0
    private var previewHeight = 0

    private var snapTexture = 0
    private var snapFbo = 0
    private var snapW = 0
    private var snapH = 0
    private var snapBuffer: ByteBuffer? = null
    private var snapPixels: IntArray? = null
    private var snapBitmap: Bitmap? = null
    private var lastSnapshotAt = 0L

    private var frameIndex = 0L
    private var released = false

    @Volatile private var srcWidth = 0
    @Volatile private var srcHeight = 0

    @Volatile var drawnFrames = 0L
        private set

    @Volatile var hasContent = false
        private set

    @Volatile var previewAttached = false
        private set

    /** 底部安全区留黑（像素）。0 = 不留黑，交给仪表自适应。 */
    @Volatile var bottomInsetPx = 0

    var onSnapshot: ((Bitmap) -> Unit)? = null

    /**
     * 用户主动截图：等下一次绘制完成后，按**源尺寸**渲染一张原图（不是 480 宽的缩略图）。
     * 一次一用，回调后自动清空。
     */
    @Volatile
    private var captureSink: ((Bitmap?) -> Unit)? = null

    var onPreviewFrame: (() -> Unit)? = null

    fun start(hintWidth: Int, hintHeight: Int) {
        sync {
            initEgl()
            textureId = createExternalTexture()
            val st = android.graphics.SurfaceTexture(textureId)
            st.setDefaultBufferSize(hintWidth.coerceAtLeast(16), hintHeight.coerceAtLeast(16))
            st.setOnFrameAvailableListener({ onFrameAvailable() }, handler)
            surfaceTexture = st
            inputSurface = Surface(st)
            srcWidth = hintWidth
            srcHeight = hintHeight
            buildProgram()
            log("[GL] ready, hint ${hintWidth}x$hintHeight")
        }
    }

    fun updateSourceSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (width == srcWidth && height == srcHeight) return
        srcWidth = width
        srcHeight = height
        sync {
            runCatching { surfaceTexture?.setDefaultBufferSize(width, height) }
            if (hasContent) redraw()
        }
        log("[GL] source ${width}x$height")
    }

    /**
     * 绑定手机预览 Surface。同步执行并回传真实结果——上一代实现把异步结果当成功，
     * 一旦失败就再也不会重试，于是永久黑屏。
     */
    fun setPreview(surface: Surface, width: Int, height: Int): Boolean {
        if (!surface.isValid || width <= 0 || height <= 0) return false
        // TextureView 每次布局微调都会调到这里（真机日志里出现过 992x1335/1341/1344 连着三次）。
        // 同一个 Surface 只是尺寸抖动时不该重建 EGL 表面——重建会让预览白闪一下，
        // 而且每次 onLayout 都重建纯属浪费。只刷新 viewport 尺寸即可。
        if (previewAttached && previewTarget === surface && previewSurface != EGL14.EGL_NO_SURFACE) {
            if (previewWidth != width || previewHeight != height) {
                sync {
                    previewWidth = width
                    previewHeight = height
                    if (hasContent) redraw()
                }
            }
            return true
        }
        return sync {
            destroyPreviewSurface()
            val created = runCatching {
                EGL14.eglCreateWindowSurface(
                    display, config, surface,
                    intArrayOf(EGL14.EGL_NONE), 0,
                )
            }.getOrNull()
            if (created == null || created == EGL14.EGL_NO_SURFACE) {
                log("[GL] preview surface creation failed")
                false
            } else {
                previewSurface = created
                previewTarget = surface
                previewWidth = width
                previewHeight = height
                previewAttached = true
                if (hasContent) redraw()
                log("[GL] preview attached ${width}x$height")
                true
            }
        } ?: false
    }

    /**
     * 请求一张原尺寸截图。画面还没出来时回调 null。
     * 放在 GL 线程重绘一次，保证拿到的是最新帧。
     */
    fun requestCapture(sink: (Bitmap?) -> Unit) {
        captureSink = sink
        handler.post {
            // 没出过画就别让回调悬着：以前这里什么都不做，用户点截图既不出图也没有提示，
            // 看上去就是“按钮坏了”。
            if (!hasContent) {
                captureSink = null
                sink(null)
                return@post
            }
            redraw()
        }
    }

    fun clearPreview() {
        sync {
            previewAttached = false
            destroyPreviewSurface()
            runCatching { EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context) }
        }
    }

    fun setEncoder(surface: Surface?, width: Int, height: Int) {
        sync {
            destroyEncoderSurface()
            if (surface == null) return@sync
            val created = runCatching {
                EGL14.eglCreateWindowSurface(
                    display, config, surface,
                    intArrayOf(EGL14.EGL_NONE), 0,
                )
            }.getOrNull()
            if (created == null || created == EGL14.EGL_NO_SURFACE) {
                log("[GL] encoder surface creation failed")
                return@sync
            }
            encoderSurface = created
            encoderWidth = width
            encoderHeight = height
            log("[GL] encoder target ${width}x$height")
        }
    }

    private fun onFrameAvailable() {
        if (released) return
        val st = surfaceTexture ?: return
        try {
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
        } catch (error: Exception) {
            return
        }
        hasContent = true
        frameIndex++
        drawnFrames = frameIndex
        redraw()
    }

    private fun redraw() {
        if (display == EGL14.EGL_NO_DISPLAY || context == EGL14.EGL_NO_CONTEXT) return
        val sw = srcWidth
        val sh = srcHeight
        if (sw <= 0 || sh <= 0) return
        runCatching { EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context) }

        if (encoderSurface != EGL14.EGL_NO_SURFACE) {
            renderTo(encoderSurface, encoderWidth, encoderHeight, sw, sh, bottomInsetPx, encoder = true)
            runCatching { EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context) }
        }
        if (previewSurface != EGL14.EGL_NO_SURFACE) {
            renderTo(previewSurface, previewWidth, previewHeight, sw, sh, 0, encoder = false)
            runCatching { EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context) }
            onPreviewFrame?.invoke()
        }
        maybeSnapshot(sw, sh)
        maybeCapture(sw, sh)
    }

    private fun renderTo(
        surface: EGLSurface,
        dstW: Int,
        dstH: Int,
        srcW: Int,
        srcH: Int,
        inset: Int,
        encoder: Boolean,
    ) {
        if (dstW <= 0 || dstH <= 0) return
        if (EGL14.eglMakeCurrent(display, surface, surface, context) == false) return

        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glViewport(0, 0, dstW, dstH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val usable = (dstH - inset).coerceAtLeast(1)
        val scale = minOf(dstW.toFloat() / srcW, usable.toFloat() / srcH)
        val drawW = (srcW * scale).toInt().coerceAtLeast(1)
        val drawH = (srcH * scale).toInt().coerceAtLeast(1)
        val offsetX = ((dstW - drawW) / 2).coerceAtLeast(0)
        val offsetY = (inset + (usable - drawH) / 2).coerceAtLeast(0)

        GLES20.glViewport(offsetX, offsetY, drawW, drawH)
        drawQuad()

        if (encoder) {
            // 单调递增的呈现时间，避免编码器把内容相同的帧当成重复帧丢掉
            val pts = frameIndex * 1_000_000_000L / 30L
            runCatching { EGLExt.eglPresentationTimeANDROID(display, surface, pts) }
        }
        runCatching { EGL14.eglSwapBuffers(display, surface) }
    }

    private fun drawQuad() {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(uTexture, 0)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)

        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 0, QUAD_POS)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 0, QUAD_TEX)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosition)
        GLES20.glDisableVertexAttribArray(aTexCoord)
    }

    private fun maybeSnapshot(srcW: Int, srcH: Int) {
        val sink = onSnapshot ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - lastSnapshotAt < SNAPSHOT_INTERVAL_MS) return
        lastSnapshotAt = now

        val w = SNAPSHOT_WIDTH
        val h = (SNAPSHOT_WIDTH.toLong() * srcH / srcW).toInt().coerceIn(2, 1080)
        val bitmap = grab(w, h, srcW, srcH, reuse = true) ?: return
        sink(bitmap)
    }

    private fun maybeCapture(srcW: Int, srcH: Int) {
        val sink = captureSink ?: return
        captureSink = null
        if (srcW <= 0 || srcH <= 0) {
            sink(null)
            return
        }
        val w = srcW.coerceIn(2, 2048)
        val h = (w.toLong() * srcH / srcW).toInt().coerceIn(2, 2048)
        // 截图必须是独立的一份：snapBitmap 会被每 220ms 的缩略图覆盖
        val bitmap = grab(w, h, srcW, srcH, reuse = false)
        if (bitmap != null) log("[GL] 截图 ${w}x$h · 非黑像素 ${inkPercent(bitmap)}%")
        sink(bitmap)
    }

    /**
     * 离屏渲染一帧并读回。
     *
     * **glReadPixels 读的永远是「当前绑定的帧缓冲」**，所以读像素时 FBO 必须还绑着。
     * v1.1.0 是先 `glBindFramebuffer(0)` 再读，等于从 16×16 的 pbuffer 里读，
     * 拿到一整片黑——截图全黑、「上一帧」垫图全黑（进全屏时一闪黑屏）都是这个原因。
     */
    private fun grab(w: Int, h: Int, srcW: Int, srcH: Int, reuse: Boolean): Bitmap? {
        if (!ensureSnapshotTarget(w, h)) return null
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, snapFbo)
        renderToTargetOnly(w, h, srcW, srcH)
        val bitmap = readPixels(w, h, reuse)
        val error = GLES20.glGetError()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        runCatching { EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context) }
        if (error != GLES20.GL_NO_ERROR) {
            log("[GL] readPixels 0x${Integer.toHexString(error)}")
        }
        return bitmap
    }

    /** 采样估算非黑像素比例。只进日志，用来一眼分辨“截到了画面”和“截了张全黑图”。 */
    private fun inkPercent(bitmap: Bitmap): Int {
        val cols = 32
        val rows = 20
        var hit = 0
        for (row in 0 until rows) {
            val y = (bitmap.height.toLong() * (row * 2 + 1) / (rows * 2)).toInt()
                .coerceIn(0, bitmap.height - 1)
            for (col in 0 until cols) {
                val x = (bitmap.width.toLong() * (col * 2 + 1) / (cols * 2)).toInt()
                    .coerceIn(0, bitmap.width - 1)
                val pixel = bitmap.getPixel(x, y)
                val luma = ((pixel shr 16 and 0xff) + (pixel shr 8 and 0xff) + (pixel and 0xff)) / 3
                if (luma > 8) hit++
            }
        }
        return hit * 100 / (cols * rows)
    }

    /** 快照渲染：直接画进当前 FBO，不切 EGLSurface。 */
    private fun renderToTargetOnly(dstW: Int, dstH: Int, srcW: Int, srcH: Int) {
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glViewport(0, 0, dstW, dstH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val scale = minOf(dstW.toFloat() / srcW, dstH.toFloat() / srcH)
        val drawW = (srcW * scale).toInt().coerceAtLeast(1)
        val drawH = (srcH * scale).toInt().coerceAtLeast(1)
        GLES20.glViewport((dstW - drawW) / 2, (dstH - drawH) / 2, drawW, drawH)
        drawQuad()
    }

    private fun ensureSnapshotTarget(w: Int, h: Int): Boolean {
        if (snapFbo != 0 && snapW == w && snapH == h) return true
        if (snapFbo != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(snapFbo), 0)
            GLES20.glDeleteTextures(1, intArrayOf(snapTexture), 0)
            snapFbo = 0
            snapTexture = 0
        }
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        snapTexture = textures[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, snapTexture)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

        val fbos = IntArray(1)
        GLES20.glGenFramebuffers(1, fbos, 0)
        snapFbo = fbos[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, snapFbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, snapTexture, 0,
        )
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            log("[GL] snapshot fbo incomplete 0x${Integer.toHexString(status)}")
            return false
        }
        snapW = w
        snapH = h
        snapBuffer = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        snapPixels = IntArray(w * h)
        return true
    }

    private fun readPixels(w: Int, h: Int, reuse: Boolean = true): Bitmap? {
        val buffer = snapBuffer ?: return null
        val pixels = snapPixels ?: return null
        buffer.position(0)
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer)
        buffer.position(0)
        var outIndex = 0
        for (row in 0 until h) {
            var source = (h - 1 - row) * w * 4
            for (col in 0 until w) {
                val r = buffer.get(source).toInt() and 0xff
                val g = buffer.get(source + 1).toInt() and 0xff
                val b = buffer.get(source + 2).toInt() and 0xff
                pixels[outIndex++] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
                source += 4
            }
        }
        val bitmap = if (reuse) {
            snapBitmap?.takeIf { it.width == w && it.height == h && !it.isRecycled }
                ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { snapBitmap = it }
        } else {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
        return bitmap
    }

    private fun initEgl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) throw IllegalStateException("no EGL display")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            throw IllegalStateException("eglInitialize failed")
        }
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) || count[0] <= 0) {
            throw IllegalStateException("no EGL config")
        }
        config = configs[0]
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )
        pbuffer = EGL14.eglCreatePbufferSurface(
            display, config,
            intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE), 0,
        )
        if (!EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) {
            throw IllegalStateException("eglMakeCurrent failed")
        }
    }

    private fun createExternalTexture(): Int {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[0])
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE,
        )
        return textures[0]
    }

    private fun buildProgram() {
        val vertex = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragment = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            throw IllegalStateException("program link failed: ${GLES20.glGetProgramInfoLog(program)}")
        }
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        aPosition = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uTexture = GLES20.glGetUniformLocation(program, "uTexture")
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            val info = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("shader compile failed: $info")
        }
        return shader
    }

    private fun destroyPreviewSurface() {
        if (previewSurface != EGL14.EGL_NO_SURFACE) {
            runCatching { EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context) }
            runCatching { EGL14.eglDestroySurface(display, previewSurface) }
            previewSurface = EGL14.EGL_NO_SURFACE
        }
        previewTarget = null
        previewWidth = 0
        previewHeight = 0
    }

    private fun destroyEncoderSurface() {
        if (encoderSurface != EGL14.EGL_NO_SURFACE) {
            runCatching { EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context) }
            runCatching { EGL14.eglDestroySurface(display, encoderSurface) }
            encoderSurface = EGL14.EGL_NO_SURFACE
        }
        encoderWidth = 0
        encoderHeight = 0
    }

    fun release() {
        if (released) return
        released = true
        sync {
            previewAttached = false
            destroyPreviewSurface()
            destroyEncoderSurface()
            runCatching {
                inputSurface?.release()
                surfaceTexture?.release()
            }
            inputSurface = null
            surfaceTexture = null
            runCatching { if (snapFbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(snapFbo), 0) }
            runCatching { if (snapTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(snapTexture), 0) }
            if (display != EGL14.EGL_NO_DISPLAY) {
                runCatching { EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) }
                runCatching { EGL14.eglDestroySurface(display, pbuffer) }
                runCatching { EGL14.eglDestroyContext(display, context) }
                runCatching { EGL14.eglTerminate(display) }
            }
            display = EGL14.EGL_NO_DISPLAY
            context = EGL14.EGL_NO_CONTEXT
            pbuffer = EGL14.EGL_NO_SURFACE
        }
        runCatching { thread.quitSafely() }
    }

    private fun <T> sync(block: () -> T): T? {
        if (Thread.currentThread().id == glThreadId) {
            return runCatching(block).getOrElse {
                log("[GL] ${it.javaClass.simpleName}: ${it.message}")
                null
            }
        }
        var result: T? = null
        val latch = CountDownLatch(1)
        val posted = handler.post {
            try {
                result = block()
            } catch (error: Exception) {
                log("[GL] ${error.javaClass.simpleName}: ${error.message}")
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return null
        if (!latch.await(3, TimeUnit.SECONDS)) log("[GL] blocked over 3s")
        return result
    }

    private val QUAD_POS: FloatBuffer = floatBufferOf(
        -1f, -1f,
        1f, -1f,
        -1f, 1f,
        1f, 1f,
    )

    private val QUAD_TEX: FloatBuffer = floatBufferOf(
        0f, 0f,
        1f, 0f,
        0f, 1f,
        1f, 1f,
    )

    private fun floatBufferOf(vararg values: Float): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(values)
                position(0)
            }
}

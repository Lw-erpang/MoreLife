package app.morelife

import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.morelife.core.MLog
import app.morelife.core.Shots
import app.morelife.core.worker
import app.morelife.databinding.ActivityFullscreenBinding
import app.morelife.ui.PreviewTouch
import kotlin.math.abs

/**
 * 全屏看画面。
 *
 * 用独立 Activity 而不是在主界面里把控件藏起来：这样能锁横屏、进沉浸式、
 * 而且预览 Surface 的绑定/解绑和主界面走同一套流程（Bridge.previewOwner 管归属），
 * 不会出现“两个页面互抢一个解码器输出”的黑屏。
 */
class FullscreenActivity : ComponentActivity() {

    private companion object {
        const val BAR_AUTO_HIDE_MS = 3_500L
    }

    private lateinit var binding: ActivityFullscreenBinding
    private val ui = Handler(Looper.getMainLooper())

    private var surface: Surface? = null
    private var attached = false

    /** 垫在 TextureView 上面的“上一帧”，只在新页面还没出画时挡一挡黑屏。 */
    private var lastSnapshot: Bitmap? = null
    private var covered = true
    private var downX = 0f
    private var downY = 0f

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 1_000)
        }
    }

    private val hideBar = Runnable { binding.fullscreenBar.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityFullscreenBinding.inflate(layoutInflater)
        setContentView(binding.root)
        enterImmersive()

        binding.fullscreenBack.setOnClickListener { finish() }
        binding.fullscreenCapture.setOnClickListener { capture() }
        binding.fullscreenTexture.setOnTouchListener { _, event -> onTouch(event) }
        binding.fullscreenRoot.setOnClickListener { toggleBar() }
        binding.fullscreenBar.setOnClickListener { toggleBar() }

        binding.fullscreenTexture.surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(t: android.graphics.SurfaceTexture, w: Int, h: Int) = bind()
            override fun onSurfaceTextureSizeChanged(t: android.graphics.SurfaceTexture, w: Int, h: Int) = bind()
            override fun onSurfaceTextureDestroyed(t: android.graphics.SurfaceTexture): Boolean {
                detach()
                return true
            }

            // 以「TextureView 真的拿到并上屏一帧」为准撤掉垫图，而不是看 GL 画了几帧：
            // GL 画完到 TextureView 上屏之间还有一次 UI 线程拷贝，早撤会闪一下黑。
            override fun onSurfaceTextureUpdated(t: android.graphics.SurfaceTexture) {
                if (!covered) return
                covered = false
                refresh()
            }
        }
        scheduleBarHide()
    }

    override fun onStart() {
        super.onStart()
        Bridge.previewOwner = this
        Bridge.engine?.setPreviewDemand(true)
        // 主界面留下的最后一帧先垫上：全屏页自己的 GL 表面要等第一帧才亮，
        // 中间那段空白以前就是纯黑，看上去像“闪黑屏”。
        if (lastSnapshot == null) lastSnapshot = Bridge.lastFrame
        Bridge.snapshotSink = { bitmap -> ui.post { lastSnapshot = bitmap; if (covered) refresh() } }
        bind()
        refresh()
        ui.post(ticker)
    }

    override fun onStop() {
        super.onStop()
        ui.removeCallbacks(ticker)
        ui.removeCallbacks(hideBar)
        // 只有自己还持有预览时才解绑，否则会把主界面刚绑好的画面拆掉
        if (Bridge.previewOwner === this) {
            detach()
            Bridge.engine?.setPreviewDemand(false)
            Bridge.snapshotSink = null
            Bridge.previewOwner = null
        } else {
            releaseLocalSurface()
        }
    }

    // ---------------- 预览 ----------------

    private fun bind() {
        val engine = Bridge.engine ?: return
        val texture = binding.fullscreenTexture
        if (!texture.isAvailable || texture.width <= 0 || texture.height <= 0) return
        val existing = surface
        if (attached && existing != null && existing.isValid) {
            if (!engine.attachPreview(existing, texture.width, texture.height)) detach()
            return
        }
        val st = texture.surfaceTexture ?: return
        detach()
        val created = Surface(st)
        if (engine.attachPreview(created, texture.width, texture.height)) {
            surface = created
            attached = true
            Bridge.previewOwner = this
            // 新表面在出第一帧前是空的，重新盖上垫图（内容就是刚过去的那一帧，看不出切换）
            covered = true
            refresh()
        } else {
            runCatching { created.release() }
            attached = false
        }
    }

    private fun releaseLocalSurface() {
        runCatching { surface?.release() }
        surface = null
        attached = false
    }

    private fun detach() {
        if (Bridge.previewOwner === this) runCatching { Bridge.engine?.detachPreview() }
        releaseLocalSurface()
    }

    /**
     * 垫图只在「还没上屏第一帧」时存在，之后永久撤掉。
     *
     * 以前是按 1 秒节拍比较 GL 帧号来决定显示实况还是垫图，帧号一秒没变就翻一次垫图；
     * 而那张垫图当时是坏的（全黑），于是全屏里每隔一会儿就闪一下黑。
     */
    private fun refresh() {
        if (covered) {
            val cover = lastSnapshot
            if (cover != null && !cover.isRecycled) {
                binding.fullscreenSnapshot.setImageBitmap(cover)
                binding.fullscreenSnapshot.visibility = View.VISIBLE
                binding.fullscreenHint.visibility = View.GONE
            } else {
                binding.fullscreenSnapshot.visibility = View.GONE
                binding.fullscreenHint.visibility = View.VISIBLE
            }
            return
        }
        binding.fullscreenSnapshot.visibility = View.GONE
        binding.fullscreenHint.visibility = View.GONE
    }

    // ---------------- 交互 ----------------

    private fun onTouch(event: android.view.MotionEvent): Boolean {
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
            }

            android.view.MotionEvent.ACTION_UP -> {
                val slop = 12 * resources.displayMetrics.density
                if (abs(event.x - downX) < slop && abs(event.y - downY) < slop) toggleBar()
            }

            else -> Unit
        }
        val forwarded = PreviewTouch.forward(
            Bridge.engine,
            Bridge.carLife,
            binding.fullscreenTexture.width,
            binding.fullscreenTexture.height,
            event,
        )
        return forwarded || event.actionMasked == android.view.MotionEvent.ACTION_DOWN
    }

    private fun toggleBar() {
        if (binding.fullscreenBar.visibility == View.VISIBLE) {
            binding.fullscreenBar.visibility = View.GONE
            ui.removeCallbacks(hideBar)
        } else {
            binding.fullscreenBar.visibility = View.VISIBLE
            scheduleBarHide()
        }
    }

    private fun scheduleBarHide() {
        ui.removeCallbacks(hideBar)
        ui.postDelayed(hideBar, BAR_AUTO_HIDE_MS)
    }

    private fun capture() {
        val engine = Bridge.engine
        if (engine == null) {
            toast("还没有画面")
            return
        }
        engine.capture { bitmap ->
            if (bitmap == null) {
                runOnUiThread { toast("暂时没有可截的画面") }
                return@capture
            }
            worker("morelife-shot") {
                val where = Shots.save(this, bitmap)
                runOnUiThread { toast(if (where != null) "已保存 · $where" else "截图保存失败") }
            }
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    // ---------------- 系统栏 ----------------

    private fun enterImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, binding.root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        MLog.i("[APP] 进入全屏预览")
    }
}

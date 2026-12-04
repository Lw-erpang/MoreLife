package app.morelife

import android.content.Intent
import android.content.res.Configuration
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
    }

    private lateinit var binding: ActivityFullscreenBinding
    private val ui = Handler(Looper.getMainLooper())

    private var surface: Surface? = null
    private var attached = false

    /** 垫在 TextureView 上面的“上一帧”，只在新页面还没出画时挡一挡黑屏。 */
    private var lastSnapshot: Bitmap? = null
    private var covered = true
    /** 浮钮拖动状态：起点用 raw 坐标，避免父布局偏移影响换算。 */
    private var dragFromRawX = 0f
    private var dragFromRawY = 0f
    private var dragFromX = 0f
    private var dragFromY = 0f
    private var dragging = false
    private val dragSlop: Float by lazy { 8 * resources.displayMetrics.density }

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 1_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityFullscreenBinding.inflate(layoutInflater)
        setContentView(binding.root)
        enterImmersive()

        bindFloating(binding.overlayBack) { finish() }
        bindFloating(binding.overlayCapture) { capture() }
        bindFloating(binding.overlayVoice) { voice() }
        binding.fullscreenTexture.setOnTouchListener { _, event -> onTouch(event) }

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
        val forwarded = PreviewTouch.forward(
            Bridge.engine,
            Bridge.carLife,
            binding.fullscreenTexture.width,
            binding.fullscreenTexture.height,
            event,
        )
        return forwarded || event.actionMasked == android.view.MotionEvent.ACTION_DOWN
    }

    /**
     * 小浮钮：按住能拖走，轻点才触发。
     *
     * 以前是一条横跨屏幕的标题栏，盖住画面又挡触摸；改成两个小圆钮后，
     * 只有这一小块吃事件。拖动阈值 8dp 是为了区分“手指抖了一下”和“真的要拖”，
     * 否则轻微滑动会被当成拖动，点击就失灵了。
     */
    private fun bindFloating(button: View, action: () -> Unit) {
        button.setOnTouchListener { view, event ->
            val bar = binding.overlayBar
            val parent = binding.fullscreenRoot
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    dragFromRawX = event.rawX
                    dragFromRawY = event.rawY
                    dragFromX = bar.x
                    dragFromY = bar.y
                    dragging = false
                    true
                }

                android.view.MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - dragFromRawX
                    val dy = event.rawY - dragFromRawY
                    if (!dragging && (abs(dx) > dragSlop || abs(dy) > dragSlop)) dragging = true
                    if (dragging) {
                        val maxX = (parent.width - bar.width).coerceAtLeast(0).toFloat()
                        val maxY = (parent.height - bar.height).coerceAtLeast(0).toFloat()
                        bar.x = (dragFromX + dx).coerceIn(0f, maxX)
                        bar.y = (dragFromY + dy).coerceIn(0f, maxY)
                    }
                    true
                }

                android.view.MotionEvent.ACTION_UP -> {
                    if (!dragging) action()
                    true
                }

                android.view.MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    true
                }

                else -> true
            }
        }
    }

    /**
     * 唤起手机端的语音助手。
     *
     * 先走 CarLife 的车机语音控制消息（0x10066）：这条是真的“车机让手机起语音”，
     * 由发送端去起识别并录手机麦克风，我们这边不碰 AudioRecord，不会和投屏音频抢设备。
     *
     * 但 0x10066 是新版发送端才认的（日志里 CarWith 对它的应答是写失败），
     * 所以发不出去时退一步直接叫系统语音助手——识别本来就在手机端做，
     * 绕开协议一样能说话，只是少了一层“假装车机在请求”的包装。
     */
    private fun voice() {
        val client = Bridge.carLife
        if (client != null && client.sendVoiceStart()) {
            toast("已唤起语音，请对着手机说话")
            return
        }
        if (launchAssistant()) {
            toast("已唤起手机语音助手，请说话")
        } else {
            toast("语音助手没响应，检查系统里的默认助手设置")
        }
    }

    /** 依次尝试两种标准入口；都失败才算真失败。 */
    private fun launchAssistant(): Boolean {
        val attempts = listOf(
            Intent(Intent.ACTION_VOICE_COMMAND),
            Intent(Intent.ACTION_ASSIST).addCategory(Intent.CATEGORY_DEFAULT),
        )
        for (intent in attempts) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val ok = runCatching { startActivity(intent) }.isSuccess
            MLog.i("[APP] 语音入口 ${intent.action} ${if (ok) "已打开" else "打不开"}")
            if (ok) return true
        }
        return false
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
        // 全屏页是 sensorLandscape、主界面是 portrait，进来一定要转一次屏。
        // 转屏会让发送端重启采集，车机那边就空几秒——把当时的尺寸记下来，
        // 下次“车机退出”能立刻判断是不是撞在这个窗口上。
        val metrics = resources.displayMetrics
        MLog.i(
            "[APP] 进入全屏预览（${if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) "横屏" else "竖屏"}" +
                " ${metrics.widthPixels}x${metrics.heightPixels}）",
        )
    }
}

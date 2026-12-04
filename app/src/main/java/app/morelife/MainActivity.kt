package app.morelife

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import app.morelife.carlife.SenderDetector
import app.morelife.core.Config
import app.morelife.core.Diag
import app.morelife.core.Garage
import app.morelife.core.LinkState
import app.morelife.core.MLog
import app.morelife.core.QrVehicle
import app.morelife.core.Row
import app.morelife.core.Shots
import app.morelife.core.Stage
import app.morelife.core.ThemeFx
import app.morelife.core.Vehicle
import app.morelife.core.worker
import app.morelife.databinding.ActivityMainBinding
import app.morelife.dash.DashIdentity
import app.morelife.svc.MirrorService
import app.morelife.ui.PreviewTouch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    private companion object {
        const val REQ_PERMISSIONS = 0x10
        const val CAPTION_IDLE = "控制画面 · 可直接触控手机"

        /** 多久没画出新帧才认为“不在出画”、需要拿垫图顶住。 */
        const val STALL_GRACE_MS = 3_000L
    }

    private lateinit var binding: ActivityMainBinding
    private val ui = Handler(Looper.getMainLooper())

    /** 车辆弹框的引用：行点击要先关掉它再弹重命名/新建，避免盖两层。 */
    private var dialogRef: AlertDialog? = null
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private var previewSurface: Surface? = null
    private var attached = false
    private var lastDrawnFrames = -1L

    /** 上一次真的画出新帧的时刻。判断“是否在出画”给它留 3 秒宽限。 */
    private var lastDrawAt = 0L
    private var lastSnapshot: Bitmap? = null
    private var snapshotAt = 0L
    private var previewHintBase = "等待手机画面"
    private var senderName: String? = null
    private var appliedTheme = ""

    private val ticker = object : Runnable {
        override fun run() {
            refreshPreviewState()
            binding.logTail.text = MLog.tail(2)
            ui.postDelayed(this, 1_000)
        }
    }

    private val scanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val vehicle = ScanActivity.readVehicle(result.data)
        if (vehicle == null) {
            Toast.makeText(this, "没有读到可用的车辆信息", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
        applyVehicle(vehicle, autoStart = true)
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ThemeFx.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appliedTheme = ThemeFx.mode(this)
        enableEdgeToEdge(
            statusBarStyle = barStyle(),
            navigationBarStyle = barStyle(),
        )
        window.isNavigationBarContrastEnforced = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        Config.init(this)
        DashIdentity.init(this)
        senderName = SenderDetector.detect(this)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyWindowInsets()

        binding.versionText.text = "v" + versionName()
        binding.startButton.setOnClickListener { toggleCasting() }
        binding.previewCta.setOnClickListener { openScanner() }
        binding.headerSubtitle.setOnClickListener { openScanner() }
        binding.settingsButton.setOnClickListener { openSettings() }
        binding.aboutButton.setOnClickListener { openAbout() }
        binding.vehicleRow.setOnClickListener { showVehiclePicker() }
        binding.captureButton.setOnClickListener { captureShot() }
        binding.fullscreenButton.setOnClickListener { openFullscreen() }
        binding.previewBox.setOnTouchListener { _, event ->
            PreviewTouch.forward(
                Bridge.engine,
                Bridge.carLife,
                binding.previewBox.width,
                binding.previewBox.height,
                event,
            )
        }
        // 连不上车机时，最想点的就是这里——把日志尾做成诊断入口
        binding.logTail.setOnClickListener { showDiag() }
        binding.versionText.setOnClickListener { showDiag() }

        LinkState.listener = { snapshot -> runOnUiThread { render(snapshot) } }
        render(LinkState.read())

        setupPreview()
        requestPermissionsIfNeeded()
    }

    override fun onStart() {
        super.onStart()
        Bridge.previewOwner = this
        Bridge.snapshotSink = { bitmap -> ui.post { onSnapshot(bitmap) } }
        Bridge.engine?.setPreviewDemand(true)
        bindPreviewIfPossible()
        ui.post(ticker)
    }

    override fun onStop() {
        super.onStop()
        ui.removeCallbacks(ticker)
        // 切到全屏页时，本页 onStop 发生在新页面 onResume 之后；
        // 只有自己仍是预览持有者才解绑，否则会把全屏页刚绑好的画面拆掉。
        if (Bridge.previewOwner === this) {
            detachPreview()
            Bridge.engine?.setPreviewDemand(false)
            Bridge.snapshotSink = null
            Bridge.previewOwner = null
        } else {
            // 页面被全屏页接管：只放掉自己的 Surface，别动对方的绑定与回调
            releaseLocalSurface()
        }
    }

    override fun onResume() {
        super.onResume()
        // 设置页里改了主题（或系统换了深浅色）：当场重建，让整页颜色立刻对齐
        if (appliedTheme != ThemeFx.mode(this)) {
            recreate()
            return
        }
        render(LinkState.read())
        bindPreviewIfPossible()
    }

    // ---------------- 系统栏与主题 ----------------

    private fun barStyle(): SystemBarStyle = if (ThemeFx.isDark(this)) {
        SystemBarStyle.dark(Color.TRANSPARENT)
    } else {
        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
    }

    private fun color(id: Int): Int = ContextCompat.getColor(this, id)

    /**
     * targetSdk 37 强制边到边，标题栏会被状态栏压住。这里按 systemBars + 刘海
     * 各边实际高度补 padding，横竖屏、手势/三键导航都能自动适配。
     */
    private fun applyWindowInsets() {
        val horizontal = dp(16)
        val bottom = dp(10)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.updatePadding(
                left = horizontal + bars.left,
                top = bars.top,
                right = horizontal + bars.right,
                bottom = bottom + bars.bottom,
            )
            insets
        }
    }

    // ---------------- 预览 ----------------

    private fun setupPreview() {
        binding.previewTexture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: android.graphics.SurfaceTexture, width: Int, height: Int) {
                attachPreview(width, height)
            }

            override fun onSurfaceTextureSizeChanged(texture: android.graphics.SurfaceTexture, width: Int, height: Int) {
                attachPreview(width, height)
            }

            override fun onSurfaceTextureDestroyed(texture: android.graphics.SurfaceTexture): Boolean {
                detachPreview()
                return true
            }

            override fun onSurfaceTextureUpdated(texture: android.graphics.SurfaceTexture) = Unit
        }
    }

    private fun bindPreviewIfPossible() {
        val texture = binding.previewTexture
        if (!texture.isAvailable) return
        attachPreview(texture.width, texture.height)
    }

    private fun attachPreview(width: Int, height: Int) {
        val engine = Bridge.engine ?: return
        if (width <= 0 || height <= 0) return
        val texture = binding.previewTexture.surfaceTexture ?: return
        val existing = previewSurface
        // 复用手上的 Surface：TextureView 布局微调非常频繁（真机上 992x1335/1338/1341/1344
        // 一秒内来回好几次），原来每次都 detach + new Surface，等于每帧重建一次 EGL 表面，
        // 预览会白闪，还可能把刚到的 IDR 丢掉。同一个 Surface 只更新尺寸即可。
        if (attached && existing != null && existing.isValid) {
            if (!engine.attachPreview(existing, width, height)) detachPreview()
            return
        }
        detachPreview()
        val surface = Surface(texture)
        val ok = engine.attachPreview(surface, width, height)
        if (ok) {
            previewSurface = surface
            attached = true
            Bridge.previewOwner = this
            lastDrawnFrames = -1L
            lastDrawAt = SystemClock.elapsedRealtime()
        } else {
            runCatching { surface.release() }
            attached = false
            ui.postDelayed({ if (!attached) bindPreviewIfPossible() }, 400)
        }
    }

    private fun detachPreview() {
        if (Bridge.previewOwner === this) runCatching { Bridge.engine?.detachPreview() }
        releaseLocalSurface()
    }

    private fun releaseLocalSurface() {
        runCatching { previewSurface?.release() }
        previewSurface = null
        attached = false
    }

    private fun onSnapshot(bitmap: Bitmap) {
        lastSnapshot = bitmap
        snapshotAt = System.currentTimeMillis()
        lastDrawAt = SystemClock.elapsedRealtime()
        if (!attached) {
            binding.previewSnapshot.setImageBitmap(bitmap)
            binding.previewSnapshot.visibility = View.VISIBLE
            binding.previewEmpty.visibility = View.GONE
            binding.previewCaption.text = "显示上一帧 · ${clock.format(Date(snapshotAt))}"
        }
    }

    /**
     * 预览是否真的在出画：只有 GL 帧号在增长才算“活的”，
     * 否则宁可显示上一帧快照，也不留一块黑屏。
     */
    private fun refreshPreviewState() {
        val engine = Bridge.engine
        val running = LinkState.read().running
        binding.previewCta.visibility = if (running) View.GONE else View.VISIBLE
        applyPreviewHeight()

        if (engine == null || !running) {
            binding.previewSnapshot.visibility = View.GONE
            binding.previewEmpty.visibility = View.VISIBLE
            binding.previewHint.visibility = View.VISIBLE
            binding.previewHint.text = previewHintBase
            binding.previewCaption.text = CAPTION_IDLE
            return
        }
        val drawn = engine.drawnFrames
        // 必须是“真的画过帧且在增长”：drawn>0 这一条能挡掉刚启动时 0 != -1 的误判。
        // 判定用时间宽限而不是单次采样——按 1 秒节拍比帧号，只要有一拍正好没变化，
        // 就会把垫图翻上来，看上去像闪了一下。
        if (drawn != lastDrawnFrames) {
            lastDrawnFrames = drawn
            if (drawn > 0) lastDrawAt = SystemClock.elapsedRealtime()
        }
        val live = attached && drawn > 0 &&
            SystemClock.elapsedRealtime() - lastDrawAt < STALL_GRACE_MS
        if (live) {
            binding.previewSnapshot.visibility = View.GONE
            binding.previewEmpty.visibility = View.GONE
            binding.previewCaption.text = CAPTION_IDLE
            return
        }
        val shot = lastSnapshot
        if (shot != null) {
            binding.previewSnapshot.setImageBitmap(shot)
            binding.previewSnapshot.visibility = View.VISIBLE
            binding.previewEmpty.visibility = View.GONE
            binding.previewCaption.text = "显示上一帧 · ${clock.format(Date(snapshotAt))}"
            return
        }
        binding.previewSnapshot.visibility = View.GONE
        binding.previewEmpty.visibility = View.VISIBLE
        binding.previewHint.visibility = View.VISIBLE
        binding.previewHint.text = previewHintBase
        binding.previewCaption.text = CAPTION_IDLE
    }

    /**
     * 预览高度跟真实画面比例走，而不是吃掉全部剩余空间。
     * 1024x515 这种宽屏画到手机上只有 180dp 左右，正好把位置让给状态与按钮。
     */
    private fun applyPreviewHeight() {
        val rootWidth = binding.root.width
        val rootHeight = binding.root.height
        if (rootWidth <= 0 || rootHeight <= 0) return
        val engine = Bridge.engine
        val srcW = engine?.sourceWidth?.takeIf { it > 0 } ?: Config.fallbackWidth
        val srcH = engine?.sourceHeight?.takeIf { it > 0 } ?: Config.fallbackHeight
        if (srcW <= 0 || srcH <= 0) return

        val available = rootWidth - dp(32)
        val minHeight = dp(150)
        val maxHeight = (rootHeight * 0.40f).toInt().coerceAtLeast(minHeight)
        // 画面本身很宽（1024x515 ≈ 1.99:1），严格等比会只剩一小条；
        // 放大 1.2 倍留一点上下黑边，观感更接近视频播放器。
        val target = (available * (srcH.toFloat() / srcW) * 1.2f).toInt().coerceIn(minHeight, maxHeight)
        val params = binding.previewBox.layoutParams
        if (params.height != target) {
            params.height = target
            binding.previewBox.layoutParams = params
        }
    }

    // ---------------- 全屏与截图 ----------------

    private fun openFullscreen() {
        if (Bridge.engine == null || !LinkState.read().running) {
            Toast.makeText(this, "先开始投屏再看全屏", Toast.LENGTH_SHORT).show()
            return
        }
        startActivity(Intent(this, FullscreenActivity::class.java))
    }

    private fun captureShot() {
        val engine = Bridge.engine
        if (engine == null) {
            Toast.makeText(this, "还没有画面", Toast.LENGTH_SHORT).show()
            return
        }
        val context = this
        engine.capture { bitmap ->
            if (bitmap == null) {
                runOnUiThread { Toast.makeText(context, "暂时没有可截的画面", Toast.LENGTH_SHORT).show() }
                return@capture
            }
            worker("morelife-shot") {
                val where = Shots.save(context, bitmap)
                runOnUiThread {
                    Toast.makeText(
                        context,
                        if (where != null) "已保存 · $where" else "截图保存失败",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    // ---------------- 状态渲染 ----------------

    private fun render(snapshot: LinkState.Snapshot) {
        binding.headState.text = snapshot.headline
        tintPill(snapshot.headlineStage)
        applyRow(binding.dotWifi, binding.stateWifi, wifiRow(snapshot))
        applyRow(binding.dotSender, binding.stateSender, snapshot.sender)
        applyRow(binding.dotDash, binding.stateDash, snapshot.dash)
        applyRow(binding.dotKeys, binding.stateKeys, snapshot.keys)
        applyRow(binding.dotStream, binding.stateStream, snapshot.stream)

        val vehicle = Garage.active()
        binding.stateVehicle.text = vehicle.displayName
        tintDot(
            binding.dotVehicle,
            if (vehicle.ssid.isNotBlank()) Stage.OK else Stage.OFF,
        )
        binding.vehicleSwitch.text = "切换 ›"
        binding.headerSubtitle.text = subtitle(snapshot, vehicle)

        val running = snapshot.running
        binding.startButton.text = if (running) "停止投屏" else "开始投屏"
        binding.startButton.background = getDrawable(
            if (running) R.drawable.bg_btn_secondary else R.drawable.bg_btn_primary,
        )
        binding.startButton.setTextColor(
            if (running) color(R.color.btn_secondary_text) else color(R.color.on_accent),
        )
        binding.previewCta.visibility = if (running) View.GONE else View.VISIBLE
        binding.helpHint.text = helpHint(vehicle)
        previewHintBase = when {
            running -> "正在等待发送端画面\n请在手机 CarWith / CarLife+ 里进入“无线连接”"
            senderName == null -> "未检测到 CarWith / CarLife+\n点画面中间「扫码连接车辆」配对仪表，或先装一个发送端"
            else -> "等待手机画面\n发送端：$senderName"
        }
        binding.logTail.text = MLog.tail(2)
    }

    /** 停止状态下链路行还是默认值，这里按当前车辆补一个自洽的描述。 */
    private fun wifiRow(snapshot: LinkState.Snapshot): Row {
        val ssid = Garage.active().ssid
        if (!snapshot.running && snapshot.wifi.stage == Stage.OFF) {
            return if (ssid.isBlank()) Row("未配置", Stage.OFF) else Row("$ssid · 待连接", Stage.OFF)
        }
        return snapshot.wifi
    }

    private fun subtitle(snapshot: LinkState.Snapshot, vehicle: Vehicle): String {
        val unnamed = vehicle.name.isBlank() && vehicle.ssid.isBlank()
        if (unnamed) return "摩托车仪表投屏 · 还没添加车辆"
        // 只有画面真的进来了才写“投屏中”；填了热点才算配对，空着就老实说没配对
        return when {
            snapshot.headlineStage == Stage.OK -> "投屏中 · ${vehicle.displayName}"
            vehicle.ssid.isNotBlank() -> "已配对 · ${vehicle.displayName}"
            else -> "未配对 · ${vehicle.displayName}"
        }
    }

    private fun helpHint(vehicle: Vehicle): String = buildString {
        append("车机没有喇叭，声音回到手机播放（连着蓝牙就走蓝牙）。")
        append("画面区右上角可截图、进全屏。")
        if (vehicle.ssid.isBlank()) append("这台车还没填仪表 Wi-Fi，去设置里补一下。")
    }

    private fun applyRow(dot: View, label: TextView, row: Row) {
        label.text = row.text
        tintDot(dot, row.stage)
    }

    private fun tintDot(dot: View, stage: Stage) {
        dot.backgroundTintList = ColorStateList.valueOf(stageColor(stage))
    }

    private fun tintPill(stage: Stage) {
        val background = when (stage) {
            Stage.OK -> R.color.state_ok_pill
            Stage.WAIT -> R.color.state_wait_pill
            Stage.ERROR -> R.color.state_error_pill
            Stage.OFF -> R.color.state_off_pill
        }
        binding.statusPill.backgroundTintList = ColorStateList.valueOf(color(background))
        binding.headState.setTextColor(
            when (stage) {
                Stage.OK -> color(R.color.state_ok)
                Stage.WAIT -> color(R.color.state_wait)
                Stage.ERROR -> color(R.color.state_error)
                Stage.OFF -> color(R.color.text_secondary)
            },
        )
    }

    private fun stageColor(stage: Stage): Int = when (stage) {
        Stage.OK -> color(R.color.state_ok)
        Stage.WAIT -> color(R.color.state_wait)
        Stage.ERROR -> color(R.color.state_error)
        Stage.OFF -> color(R.color.state_off)
    }

    // ---------------- 车辆 ----------------

    private fun showVehiclePicker() {
        val vehicles = Garage.all()
        val active = Garage.active()

        val view = layoutInflater.inflate(R.layout.dialog_vehicle_picker, null)
        val list = view.findViewById<LinearLayout>(R.id.vehicleList)
        vehicles.forEachIndexed { index, vehicle ->
            list.addView(
                vehiclePickerRow(vehicle, vehicle.id == active.id) {
                    dialogRef?.dismiss()
                    switchVehicle(vehicle)
                },
            )
            if (index != vehicles.lastIndex) list.addView(rowDivider())
        }

        val dialog = AlertDialog.Builder(this, R.style.Theme_MoreLife_Dialog)
            .setView(view)
            .create()
        dialogRef = dialog

        view.findViewById<TextView>(R.id.renameAction).setOnClickListener {
            dialog.dismiss()
            promptRename(active)
        }
        view.findViewById<TextView>(R.id.addAction).setOnClickListener {
            dialog.dismiss()
            promptNewVehicle()
        }
        view.findViewById<TextView>(R.id.deleteAction).apply {
            // 只剩一辆时不给删，按钮直接收起来，免得点了没反应
            visibility = if (vehicles.size > 1) View.VISIBLE else View.GONE
            setOnClickListener {
                dialog.dismiss()
                confirmDeleteVehicle(active)
            }
        }

        dialog.setOnDismissListener { if (dialogRef === dialog) dialogRef = null }
        dialog.show()
        // 自定义视图用 match_parent 量不到宽度，这里按屏幕 88% 收一下（最宽 360dp）
        dialog.window?.setLayout(
            minOf((resources.displayMetrics.widthPixels * 0.88f).toInt(), dp(360)),
            WindowManager.LayoutParams.WRAP_CONTENT,
        )
    }

    /** 弹框里的一行车辆：名字 + 热点/画布摘要，当前这辆带「当前」标记。 */
    private fun vehiclePickerRow(vehicle: Vehicle, selected: Boolean, onClick: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = getDrawable(R.drawable.bg_card_tap)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

        val dot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8))
            background = getDrawable(R.drawable.bg_dot)
            backgroundTintList = ColorStateList.valueOf(
                color(if (selected) R.color.accent else R.color.state_off),
            )
        }
        row.addView(dot)

        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(10), 0, dp(8), 0)
        }
        texts.addView(
            TextView(this).apply {
                text = vehicle.displayName
                textSize = 14f
                setTextColor(color(if (selected) R.color.accent else R.color.text_primary))
                setTypeface(typeface, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
        )
        texts.addView(
            TextView(this).apply {
                text = vehicle.summary
                textSize = 10f
                setTextColor(color(R.color.text_muted))
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            },
        )
        row.addView(texts)

        if (selected) {
            row.addView(
                TextView(this).apply {
                    text = "当前"
                    textSize = 10f
                    setTextColor(color(R.color.accent))
                    background = getDrawable(R.drawable.bg_chip)
                    setPadding(dp(9), dp(3), dp(9), dp(3))
                },
            )
        }
        return row
    }

    private fun rowDivider(): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        setBackgroundColor(color(R.color.divider))
    }

    private fun switchVehicle(vehicle: Vehicle) {
        if (vehicle.id == Garage.activeId()) return
        val wasRunning = LinkState.read().running
        Garage.select(vehicle.id)
        render(LinkState.read())
        Toast.makeText(this, "已切换到 ${vehicle.displayName}", Toast.LENGTH_SHORT).show()
        MLog.i("[CAR] 切换到车辆 ${vehicle.displayName}（${vehicle.ssid}）")
        if (wasRunning) {
            // 换车等于换热点：先停再起，别让旧会话把新网络当成抖动
            stopCasting()
            ui.postDelayed({ startCasting() }, 900)
        }
    }

    private fun promptRename(vehicle: Vehicle) {
        val input = EditText(this).apply {
            setText(vehicle.name.ifBlank { vehicle.displayName })
            hint = "例如：春风 450SR"
            setTextColor(color(R.color.text_primary))
            setHintTextColor(color(R.color.text_muted))
            setSingleLine()
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = getDrawable(R.drawable.bg_field)
        }
        val wrapper = android.widget.FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }
        AlertDialog.Builder(this, R.style.Theme_MoreLife_Dialog)
            .setTitle("车辆名称")
            .setView(wrapper)
            .setPositiveButton("保存") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isBlank()) {
                    Toast.makeText(this, "名称不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                Garage.rename(vehicle.id, name)
                render(LinkState.read())
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun promptNewVehicle() {
        val input = EditText(this).apply {
            hint = "例如：第二台车 / 春风 800MT"
            setTextColor(color(R.color.text_primary))
            setHintTextColor(color(R.color.text_muted))
            setSingleLine()
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = getDrawable(R.drawable.bg_field)
        }
        val wrapper = android.widget.FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }
        AlertDialog.Builder(this, R.style.Theme_MoreLife_Dialog)
            .setTitle("新建车辆")
            .setMessage("会先建一辆空车并切换过去，Wi-Fi 可以在设置里填，或直接扫码。")
            .setView(wrapper)
            .setPositiveButton("创建") { _, _ ->
                val created = Garage.add(name = input.text.toString().trim())
                render(LinkState.read())
                Toast.makeText(this, "已新建 ${created.displayName}", Toast.LENGTH_SHORT).show()
                openSettings()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDeleteVehicle(vehicle: Vehicle) {
        if (Garage.all().size <= 1) return
        AlertDialog.Builder(this, R.style.Theme_MoreLife_Dialog)
            .setTitle("删除车辆")
            .setMessage("会从列表里移除「${vehicle.displayName}」及其画面 / 音频设置与诊断记录，手机上的热点配置不受影响。")
            .setPositiveButton("删除") { _, _ ->
                if (Garage.remove(vehicle.id)) {
                    render(LinkState.read())
                    Toast.makeText(this, "已删除", Toast.LENGTH_SHORT).show()
                    if (LinkState.read().running) {
                        stopCasting()
                        ui.postDelayed({ startCasting() }, 900)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 启停 ----------------

    private fun toggleCasting() {
        if (LinkState.read().running) {
            stopCasting()
            Toast.makeText(this, "已停止投屏", Toast.LENGTH_SHORT).show()
            return
        }
        startCasting()
    }

    private fun startCasting(): Boolean {
        if (!hasRequiredPermissions()) {
            requestPermissionsIfNeeded()
            Toast.makeText(this, "请先授予必要权限", Toast.LENGTH_SHORT).show()
            return false
        }
        if (Config.bikeSsid.isBlank()) {
            Toast.makeText(this, "提示：这台车还没填热点，将使用当前网络", Toast.LENGTH_SHORT).show()
        }
        val intent = Intent(this, MirrorService::class.java).setAction(MirrorService.ACTION_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        ui.postDelayed({ bindPreviewIfPossible() }, 600)
        return true
    }

    private fun stopCasting() {
        startService(Intent(this, MirrorService::class.java).setAction(MirrorService.ACTION_STOP))
    }

    // ---------------- 页面跳转与扫码 ----------------

    private fun openScanner() {
        scanLauncher.launch(Intent(this, ScanActivity::class.java))
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun openAbout() {
        startActivity(Intent(this, AboutActivity::class.java))
    }

    /**
     * 扫码结果落到车辆：
     *  - 库里已有同热点 → 直接切过去并更新密码/IP
     *  - 当前车还没填热点 → 填进当前车
     *  - 否则新建一辆，避免把两台车的信息搅在一起
     */
    private fun applyVehicle(vehicle: QrVehicle, autoStart: Boolean) {
        val existing = Garage.all().firstOrNull { it.ssid.equals(vehicle.ssid, ignoreCase = true) }
        val target = when {
            existing != null -> existing
            Garage.active().ssid.isBlank() -> Garage.active()
            else -> Garage.add(name = vehicle.name ?: vehicle.ssid, ssid = vehicle.ssid)
        }
        Garage.select(target.id)
        Garage.updateActive {
            it.copy(
                ssid = vehicle.ssid,
                password = vehicle.password,
                host = vehicle.host ?: it.host,
                name = it.name.ifBlank { vehicle.name ?: vehicle.ssid },
                model = vehicle.modelId ?: it.model,
                mac = vehicle.mac ?: it.mac,
            )
        }

        val detail = buildString {
            append("已识别 ")
            append(vehicle.label)
            vehicle.host?.let { append(" · ").append(it) }
            if (vehicle.isOpen) append(" · 开放网络")
        }
        Toast.makeText(this, detail, Toast.LENGTH_LONG).show()
        MLog.i("[QR] $detail")
        render(LinkState.read())

        if (!autoStart) return
        if (LinkState.read().running) {
            // 换了车辆就得重连：先停再起，避免旧会话把新热点当成断线抖动
            stopCasting()
            ui.postDelayed({ startCasting() }, 900)
        } else {
            startCasting()
        }
    }

    // ---------------- 权限 ----------------

    private fun requiredPermissions(): Array<String> {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            permissions += Manifest.permission.POST_NOTIFICATIONS
            permissions += Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            permissions += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 37) {
            permissions += "android.permission.ACCESS_LOCAL_NETWORK"
        }
        return permissions.toTypedArray()
    }

    /**
     * 实际去申请的权限 = 必要 + 可选。
     *
     * Android 13+ 读当前 Wi-Fi 名称仍然要位置权限。它不影响投屏本身，但拿不到名称就
     * 判断不出“手机是不是已经连着车机热点了”，只能每次都发 requestNetwork ——
     * 系统那个“正在搜索设备”的配网框就会反复弹。所以还是申请一下，用户拒绝也不拦着启动。
     */
    private fun desiredPermissions(): Array<String> {
        val list = requiredPermissions().toMutableList()
        if (Build.VERSION.SDK_INT >= 33) {
            // Android 12+ 必须把粗略/精确定位一起申请，只给 FINE 会被系统直接忽略
            list += Manifest.permission.ACCESS_COARSE_LOCATION
            list += Manifest.permission.ACCESS_FINE_LOCATION
        }
        // 车把按键要读配对设备与 A2DP 状态；没给也不拦着投屏，只是收不到手把键
        if (Build.VERSION.SDK_INT >= 31) {
            list += Manifest.permission.BLUETOOTH_CONNECT
        }
        // 语音输入：投屏时把本机麦克风送进 CarLife 语音通道
        list += Manifest.permission.RECORD_AUDIO
        return list.distinct().toTypedArray()
    }

    private fun hasRequiredPermissions(): Boolean = requiredPermissions().all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestPermissionsIfNeeded() {
        val missing = desiredPermissions().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) return
        runCatching { requestPermissions(missing.toTypedArray(), REQ_PERMISSIONS) }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            val missing = requiredPermissions().filter {
                checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }
            if (missing.isNotEmpty()) {
                Toast.makeText(this, "缺少必要权限，投屏可能无法工作", Toast.LENGTH_LONG).show()
            } else if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
            ) {
                Toast.makeText(this, "未授予位置权限：读不到当前热点，连接车辆时会弹系统配网框", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------------- 诊断 ----------------

    private var diagText = ""

    /**
     * 诊断报告：自检要连端口，会阻塞几百毫秒到两秒，所以先弹空壳再后台填内容。
     * 生成的文本同时可复制、可分享（落成 ZIP 走 FileProvider，含落盘日志与崩溃记录），并按车留一份缓存。
     */
    private fun showDiag() {
        val view = TextView(this).apply {
            text = "正在自检…\n\n会依次检查权限、车辆 Wi-Fi、仪表端口和发送端回环端口。"
            setTextColor(color(R.color.text_secondary))
            textSize = 10f
            setPadding(dp(20), dp(16), dp(20), dp(16))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply { addView(view) }
        val dialog = AlertDialog.Builder(this, R.style.Theme_MoreLife_Dialog)
            .setTitle("诊断报告 · ${Garage.active().displayName}")
            .setView(scroll)
            .setPositiveButton("分享", null)
            .setNeutralButton("复制", null)
            .setNegativeButton("关闭", null)
            .create()
        dialog.setOnShowListener {
            val share = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val copy = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            share.isEnabled = false
            copy.isEnabled = false
            share.setOnClickListener { shareDiag(dialog) }
            copy.setOnClickListener {
                copyToClipboard(diagText)
                Toast.makeText(this, "已复制诊断报告", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        }
        dialog.show()

        val vehicleId = Garage.activeId()
        Thread({
            val text = runCatching { Diag.report(this) }.getOrElse { error ->
                "诊断生成失败：${error.javaClass.simpleName}: ${error.message}\n\n" + MLog.dump()
            }
            Garage.saveDiag(vehicleId, text)
            runOnUiThread {
                diagText = text
                view.text = text
                if (!dialog.isShowing) return@runOnUiThread
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled = true
            }
        }, "morelife-diag").apply { isDaemon = true }.start()
    }

    private fun shareDiag(dialog: AlertDialog) {
        val text = diagText.ifBlank { MLog.dump() }
        val file = Diag.export(this, text)
        val uri = file?.let {
            runCatching { FileProvider.getUriForFile(this, "$packageName.files", it) }.getOrNull()
        }
        // 导出的是 ZIP 包（摘要 + 落盘日志 + 崩溃记录），类型要跟着改，
        // 否则部分接收方会把它当成纯文本打开，附件反而更难看。
        val mime = if (file?.name?.endsWith(".zip") == true) "application/zip" else "text/plain"
        val intent = if (uri != null) {
            Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "MoreLife 诊断报告")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "MoreLife 诊断报告")
                putExtra(Intent.EXTRA_TEXT, text)
            }
        }
        runCatching { startActivity(Intent.createChooser(intent, "分享诊断报告")) }
            .onFailure { Toast.makeText(this, "没有可用的分享应用", Toast.LENGTH_SHORT).show() }
        dialog.dismiss()
    }

    private fun copyToClipboard(text: String) {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("MoreLife 诊断", text))
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun versionName(): String =
        runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0"
        }.getOrDefault("1.0.0")
}

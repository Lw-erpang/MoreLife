package app.morelife

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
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
import app.morelife.audio.AudioOut
import app.morelife.core.Config
import app.morelife.core.Diag
import app.morelife.core.Garage
import app.morelife.core.MLog
import app.morelife.core.ThemeFx
import app.morelife.core.Vehicle
import app.morelife.core.themeModeLabel
import app.morelife.core.worker
import app.morelife.databinding.ActivitySettingsBinding

/**
 * 设置页。
 *
 * 一处改全局的老毛病在于换车要重填一遍；这里把「画面 / 音频 / 网络 / 诊断」全部
 * 挂在车辆上：顶部的药丸切车，下面的表单立刻换成那辆车的值，保存只影响它自己。
 */
class SettingsActivity : ComponentActivity() {

    companion object {
        const val EXTRA_VEHICLE_ID = "vehicle_id"
    }

    private lateinit var binding: ActivitySettingsBinding
    private var appliedTheme = ""
    private var currentId = ""

    /** 回填表单时把监听器静音，避免“打开页面就把配置改了”。 */
    private var bindingFields = false

    private var diagText = ""

    /** 换主题会重建页面，记一下滚动位置，回到原来的地方（否则一点外观就跳回顶部）。 */
    private var restoreScroll = -1

    private val scanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val vehicle = ScanActivity.readVehicle(result.data) ?: return@registerForActivityResult
        binding.ssidInput.setText(vehicle.ssid)
        binding.passwordInput.setText(vehicle.password)
        vehicle.host?.let { binding.hostInput.setText(it) }
        if (binding.nameInput.text.isNullOrBlank()) {
            binding.nameInput.setText(vehicle.name ?: vehicle.ssid)
        }
        Toast.makeText(this, "已填入，记得保存", Toast.LENGTH_SHORT).show()
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ThemeFx.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appliedTheme = ThemeFx.mode(this)
        enableEdgeToEdge(statusBarStyle = barStyle(), navigationBarStyle = barStyle())
        window.isNavigationBarContrastEnforced = false
        Config.init(this)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsets()

        val requested = intent?.getStringExtra(EXTRA_VEHICLE_ID)
        if (!requested.isNullOrBlank()) Garage.select(requested)
        currentId = Garage.activeId()

        setupSpinners()
        setupThemeOptions()
        binding.backButton.setOnClickListener { finish() }
        binding.scanFillButton.setOnClickListener {
            scanLauncher.launch(Intent(this, ScanActivity::class.java))
        }
        binding.saveButton.setOnClickListener { save(quiet = false) }
        binding.diagButton.setOnClickListener { showDiag() }
        binding.audioTestButton.setOnClickListener { playAudioTest() }

        rebuildChips()
        bindFields(Garage.active())
        updateDiagHint()
        if (restoreScroll > 0) {
            val target = restoreScroll
            restoreScroll = -1
            binding.settingsScroll.post { binding.settingsScroll.scrollTo(0, target) }
        }
    }

    override fun onResume() {
        super.onResume()
        if (appliedTheme != ThemeFx.mode(this)) {
            recreate()
            return
        }
        // 从主界面换过车再进来，药丸和表单要跟着走
        if (Garage.activeId() != currentId) {
            currentId = Garage.activeId()
            rebuildChips()
            bindFields(Garage.active())
            updateDiagHint()
        }
    }

    private fun barStyle(): SystemBarStyle = if (ThemeFx.isDark(this)) {
        SystemBarStyle.dark(Color.TRANSPARENT)
    } else {
        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
    }

    private fun applyInsets() {
        val horizontal = dp(16)
        val bottom = dp(6)
        ViewCompat.setOnApplyWindowInsetsListener(binding.settingsRoot) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.updatePadding(
                left = horizontal + bars.left,
                right = horizontal + bars.right,
                top = bars.top,
                bottom = bottom + bars.bottom,
            )
            insets
        }
    }

    // ---------------- 表单 ----------------

    private fun setupSpinners() {
        binding.modeSpinner.adapter = spinAdapter(
            listOf("自动（推荐：尺寸接近直通，差异大转码）", "强制直通（最省电）", "强制转码（最稳）"),
        )
        binding.audioRouteSpinner.adapter = spinAdapter(
            listOf("跟随系统（连着蓝牙就走蓝牙）", "只用手机扬声器"),
        )

        binding.audioCheck.setOnCheckedChangeListener { _, checked ->
            binding.audioRouteSpinner.isEnabled = checked
            binding.audioRouteSpinner.alpha = if (checked) 1f else 0.45f
        }
    }

    /**
     * 试听：不连车机也能验证本机音频输出。
     *
     * 走的是投屏时同一套 AudioTrack 参数（同 AudioAttributes、同采集豁免），
     * 所以听得到就说明输出没问题；听不到就是被系统/发送端拦了，日志里有明细。
     */
    private fun playAudioTest() {
        val speakerOnly = binding.audioRouteSpinner.selectedItemPosition == 1
        MLog.i("[APP] 试听 · ${if (speakerOnly) "强制扬声器" else "跟随系统"} · 接管音频=${if (binding.audioCheck.isChecked) "开" else "关"}")
        binding.audioTestHint.text = "正在播放…（按当前音频设置走 ${if (speakerOnly) "扬声器" else "系统路由"}）"
        worker("audio-test") {
            AudioOut.playTone(this, speakerOnly, 2.0)
            val route = AudioOut.Stats.route
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                binding.audioTestHint.text = "已播放完 · 出口 $route ｜ 没声音就点“生成并查看”把报告发我"
                Toast.makeText(this, "试听结束：听到“嘟”说明本机输出正常", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 外观是三选一，直接摆三个按钮，比下拉少一次点击。 */    private fun setupThemeOptions() {
        binding.themeAuto.setOnClickListener { chooseTheme(ThemeFx.AUTO) }
        binding.themeLight.setOnClickListener { chooseTheme(ThemeFx.LIGHT) }
        binding.themeDark.setOnClickListener { chooseTheme(ThemeFx.DARK) }
        renderThemeOptions()
    }

    private fun renderThemeOptions() {
        val mode = ThemeFx.mode(this)
        listOf(
            ThemeFx.AUTO to binding.themeAuto,
            ThemeFx.LIGHT to binding.themeLight,
            ThemeFx.DARK to binding.themeDark,
        ).forEach { (value, view) ->
            val selected = value == mode
            view.isSelected = selected
            view.background = ContextCompat.getDrawable(
                this,
                if (selected) R.drawable.bg_chip else R.drawable.bg_segment,
            )
            view.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (selected) R.color.accent else R.color.btn_ghost_text,
                ),
            )
            view.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
        binding.themeBadge.text = themeModeLabel(mode)
    }

    private fun chooseTheme(mode: String) {
        if (mode == ThemeFx.mode(this)) return
        // 先把手上的输入落盘，再换主题重建——否则刚填的会丢
        save(quiet = true)
        restoreScroll = binding.settingsScroll.scrollY
        ThemeFx.setMode(this, mode)
        recreate()
    }

    private fun spinAdapter(items: List<String>) =
        ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)

    private fun bindFields(vehicle: Vehicle) {
        bindingFields = true
        binding.nameInput.setText(vehicle.name)
        binding.ssidInput.setText(vehicle.ssid)
        binding.passwordInput.setText(vehicle.password)
        binding.hostInput.setText(vehicle.host)
        binding.widthInput.setText(vehicle.width.toString())
        binding.heightInput.setText(vehicle.height.toString())
        binding.fpsInput.setText(vehicle.fps.toString())
        binding.insetInput.setText(vehicle.bottomInset.toString())
        binding.modeSpinner.setSelection(
            when (vehicle.videoMode) {
                "direct" -> 1
                "transcode" -> 2
                else -> 0
            },
        )
        binding.audioCheck.isChecked = vehicle.audioEnabled
        binding.audioRouteSpinner.isEnabled = vehicle.audioEnabled
        binding.audioRouteSpinner.alpha = if (vehicle.audioEnabled) 1f else 0.45f
        binding.audioRouteSpinner.setSelection(if (vehicle.audioForceSpeaker) 1 else 0)
        binding.bindCheck.isChecked = vehicle.bindToBike
        binding.keysCheck.isChecked = vehicle.keysEnabled
        binding.duckCheck.isChecked = vehicle.duckMusic
        renderThemeOptions()
        bindingFields = false
    }

    /** 把表单写回当前车辆，返回落盘后的对象。 */
    private fun save(quiet: Boolean): Vehicle {
        val current = Garage.all().firstOrNull { it.id == currentId } ?: Garage.active()
        val updated = current.copy(
            name = binding.nameInput.text?.toString()?.trim().orEmpty(),
            ssid = binding.ssidInput.text?.toString()?.trim().orEmpty(),
            password = binding.passwordInput.text?.toString().orEmpty(),
            host = binding.hostInput.text?.toString()?.trim().orEmpty(),
            width = binding.widthInput.text?.toString()?.toIntOrNull() ?: current.width,
            height = binding.heightInput.text?.toString()?.toIntOrNull() ?: current.height,
            fps = binding.fpsInput.text?.toString()?.toIntOrNull() ?: current.fps,
            videoMode = when (binding.modeSpinner.selectedItemPosition) {
                1 -> "direct"
                2 -> "transcode"
                else -> "auto"
            },
            bottomInset = binding.insetInput.text?.toString()?.toIntOrNull() ?: current.bottomInset,
            audioEnabled = binding.audioCheck.isChecked,
            audioForceSpeaker = binding.audioRouteSpinner.selectedItemPosition == 1,
            bindToBike = binding.bindCheck.isChecked,
            keysEnabled = binding.keysCheck.isChecked,
            duckMusic = binding.duckCheck.isChecked,
        )
        val saved = Garage.save(updated)
        currentId = saved.id
        if (!quiet) {
            updateDiagHint()
            Toast.makeText(this, "已保存 · 投屏中请停止再开始让新参数生效", Toast.LENGTH_LONG).show()
        }
        return saved
    }

    // ---------------- 车辆切换 ----------------

    private fun rebuildChips() {
        val box = binding.vehicleChips
        box.removeAllViews()
        val activeId = Garage.activeId()
        Garage.all().forEach { vehicle ->
            val chip = TextView(this, null, 0, R.style.VehicleChip).apply {
                text = if (vehicle.id == activeId) "● ${vehicle.displayName}" else vehicle.displayName
                setTextColor(
                    ContextCompat.getColor(
                        this@SettingsActivity,
                        if (vehicle.id == activeId) R.color.accent else R.color.btn_ghost_text,
                    ),
                )
                background = ContextCompat.getDrawable(
                    this@SettingsActivity,
                    if (vehicle.id == activeId) R.drawable.bg_chip else R.drawable.bg_btn_ghost,
                )
                setOnClickListener { switchTo(vehicle) }
                setOnLongClickListener {
                    if (Garage.all().size > 1) confirmDelete(vehicle)
                    true
                }
            }
            box.addView(chip, chipParams())
        }

        val add = TextView(this, null, 0, R.style.VehicleChip).apply {
            text = "＋ 新建"
            setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.text_secondary))
            background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.bg_btn_ghost)
            setOnClickListener { promptNewVehicle() }
        }
        box.addView(add, chipParams())
    }

    /**
     * 药丸的布局参数。样式里的 android:layout_height 只对 XML 里声明的控件生效——
     * 代码 new 出来的 TextView 由父容器按 AttributeSet 生成 LayoutParams，
     * 拿不到样式里的 layout_*，所以高度必须在这里显式给。
     * 40dp 与「外观」那三个按钮一致。
     */
    private fun chipParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            dp(40),
        ).apply { marginEnd = dp(8) }

    private fun switchTo(vehicle: Vehicle) {
        if (vehicle.id == currentId) return
        save(quiet = true)
        Garage.select(vehicle.id)
        currentId = vehicle.id
        rebuildChips()
        bindFields(Garage.active())
        updateDiagHint()
    }

    private fun promptNewVehicle() {
        val input = EditText(this).apply {
            hint = "例如：春风 800MT"
            setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.text_muted))
            setSingleLine()
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.bg_field)
        }
        val wrapper = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }
        AlertDialog.Builder(this, R.style.Theme_MoreLife_Dialog)
            .setTitle("新建车辆")
            .setView(wrapper)
            .setPositiveButton("创建") { _, _ ->
                save(quiet = true)
                val created = Garage.add(name = input.text.toString().trim())
                currentId = created.id
                rebuildChips()
                bindFields(created)
                updateDiagHint()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmDelete(vehicle: Vehicle) {
        AlertDialog.Builder(this, R.style.Theme_MoreLife_Dialog)
            .setTitle("删除车辆")
            .setMessage("移除「${vehicle.displayName}」以及它的画面 / 音频设置与诊断记录？")
            .setPositiveButton("删除") { _, _ ->
                if (!Garage.remove(vehicle.id)) return@setPositiveButton
                currentId = Garage.activeId()
                rebuildChips()
                bindFields(Garage.active())
                updateDiagHint()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 诊断 ----------------

    private fun updateDiagHint() {
        val cached = Garage.lastDiag(currentId)
        binding.diagHint.text = if (cached.isBlank()) {
            "还没有这辆车的报告。报告会按车辆保存，换车就是另一份现场快照。"
        } else {
            "已保存这辆车的上一份报告（${cached.length} 字），点上面按钮可重新生成。"
        }
    }

    private fun showDiag() {
        save(quiet = true)
        val cached = Garage.lastDiag(currentId)
        val view = TextView(this).apply {
            text = cached.ifBlank { "正在自检…\n\n会依次检查权限、车辆 Wi-Fi、仪表端口和发送端回环端口。" }
            setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.text_secondary))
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
            if (cached.isBlank()) {
                share.isEnabled = false
                copy.isEnabled = false
            } else {
                diagText = cached
            }
            share.setOnClickListener { shareDiag(dialog) }
            copy.setOnClickListener {
                copyToClipboard(diagText)
                Toast.makeText(this, "已复制诊断报告", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        }
        dialog.show()

        val vehicleId = currentId
        Thread({
            val text = runCatching { Diag.report(this) }.getOrElse { error ->
                "诊断生成失败：${error.javaClass.simpleName}: ${error.message}\n\n" + MLog.dump()
            }
            Garage.saveDiag(vehicleId, text)
            runOnUiThread {
                diagText = text
                view.text = text
                updateDiagHint()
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
}

package app.morelife

import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import app.morelife.core.ApkDownload
import app.morelife.core.CheckResult
import app.morelife.core.Release
import app.morelife.core.Releases
import app.morelife.core.ThemeFx
import app.morelife.core.Versions
import app.morelife.core.themeModeLabel
import app.morelife.databinding.ActivityAboutBinding
import java.util.concurrent.Executors

/**
 * 关于页：项目是什么、能做什么、协议细节从哪来。
 *
 * 放在独立页面而不是弹窗：内容不多但需要读者自己扫，弹窗里小字滚动体验很差。
 */
class AboutActivity : ComponentActivity() {

    private lateinit var binding: ActivityAboutBinding
    private var appliedTheme = ""

    /** 单线程就够：同一时刻只允许一次检查，点快了也只会排一个。 */
    private val net = Executors.newSingleThreadExecutor()
    private var checking = false
    private var pending: Release? = null
    private var downloadId = -1L
    private var downloading = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ThemeFx.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appliedTheme = ThemeFx.mode(this)
        enableEdgeToEdge(statusBarStyle = barStyle(), navigationBarStyle = barStyle())
        window.isNavigationBarContrastEnforced = false
        binding = ActivityAboutBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsets()

        binding.backButton.setOnClickListener { finish() }
        binding.aboutVersion.text = "v" + versionName() + " · " + themeModeLabel(ThemeFx.mode(this)) + "主题"
        binding.aboutFooter.text = "Made for the ride · MoreLife v" + versionName()

        binding.aboutGithubRow.setOnClickListener { openUrl(Releases.PAGE) }
        binding.aboutUpdateRow.setOnClickListener { checkForUpdate(manual = true) }
        binding.updateDownload.setOnClickListener { pending?.let(::confirmDownload) }
        // 进页面顺手查一次：有新版本直接把按钮亮出来，失败就保持沉默——
        // 骑车时手机常连在没有外网的车机热点上，一进来就报错只会吓人。
        checkForUpdate(manual = false)
    }

    override fun onResume() {
        super.onResume()
        if (appliedTheme != ThemeFx.mode(this)) recreate()
    }

    override fun onDestroy() {
        downloading = false
        binding.root.removeCallbacks(poller)
        net.shutdownNow()
        super.onDestroy()
    }

    private fun checkForUpdate(manual: Boolean) {
        if (checking) return
        if (downloading) {
            if (manual) toast("更新包正在下载，等它下完")
            return
        }
        checking = true
        pending = null
        binding.updateState.setTextColor(getColor(R.color.text_muted))
        binding.updateState.text = "检查中…"
        binding.updateNotes.visibility = View.GONE
        binding.updateDownload.visibility = View.GONE

        val current = versionName()
        net.execute {
            val result = Releases.latest(current)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                checking = false
                apply(result, manual)
            }
        }
    }

    private fun apply(result: CheckResult, manual: Boolean) {
        binding.updateState.setTextColor(getColor(R.color.text_muted))
        binding.updateNotes.visibility = View.GONE
        binding.updateDownload.visibility = View.GONE

        when (result) {
            is CheckResult.Newer -> {
                val release = result.release
                pending = release
                binding.updateState.text = "有新版本 " + prettyTag(release.tag)
                binding.updateState.setTextColor(getColor(R.color.state_ok))
                binding.updateNotes.text = Versions.summary(release.notes)
                    .ifBlank { "这个版本没有写更新说明，点下载到发布页看。" }
                binding.updateNotes.visibility = View.VISIBLE
                binding.updateDownload.visibility = View.VISIBLE
                if (!downloading) {
                    val size = release.sizeText()
                    binding.updateDownload.text = if (size.isBlank()) "下载更新" else "下载更新 · $size"
                }
            }

            is CheckResult.Current -> {
                pending = null
                if (result.release == null) {
                    binding.updateState.text = "还没有发布版本"
                    if (manual) toast("GitHub 上还没发布过版本")
                } else {
                    binding.updateState.text = "已是最新 " + prettyTag(result.release.tag)
                    if (manual) toast("已是最新版本（v" + versionName() + "）")
                }
            }

            is CheckResult.Failed -> {
                pending = null
                if (manual) {
                    binding.updateState.text = "检查失败"
                    binding.updateState.setTextColor(getColor(R.color.state_wait))
                    binding.updateNotes.text = result.message
                    binding.updateNotes.visibility = View.VISIBLE
                } else {
                    binding.updateState.text = "点一下检查"
                }
            }
        }
    }

    private fun confirmDownload(release: Release) {
        if (release.apkUrl == null) {
            AlertDialog.Builder(this, R.style.Theme_MoreLife_Dialog)
                .setTitle("更新到 " + prettyTag(release.tag))
                .setMessage("这个版本没有上传 APK，会打开 GitHub 发布页，从 Assets 里取安装包。")
                .setPositiveButton("打开发布页") { _, _ -> openUrl(release.pageUrl) }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        if (!ApkDownload.canInstall(this)) {
            AlertDialog.Builder(this, R.style.Theme_MoreLife_Dialog)
                .setTitle("需要允许安装应用")
                .setMessage(
                    "系统默认不允许应用自己发起安装。\n\n" +
                        "点「去设置」，在「安装未知应用」里给 MoreLife 打开权限，回来再点一次下载。\n\n" +
                        "只装从本仓库 Release 下载的包，签名和当前版本一致，覆盖安装不会丢车辆配置。",
                )
                .setPositiveButton("去设置") { _, _ -> ApkDownload.openInstallSettings(this) }
                .setNegativeButton("取消", null)
                .show()
            return
        }

        val id = ApkDownload.start(this, release.apkUrl, release.tag)
        if (id == null) {
            toast("启动下载失败，去 GitHub 页面手动下载吧")
            openUrl(release.pageUrl)
            return
        }
        downloadId = id
        downloading = true
        binding.updateDownload.isEnabled = false
        binding.updateDownload.alpha = 0.75f
        binding.updateDownload.text = "正在下载 0%"
        binding.root.post(poller)
    }

    private val poller = object : Runnable {
        override fun run() {
            if (!downloading) return
            val progress = ApkDownload.progress(this@AboutActivity, downloadId)
            when {
                progress == null -> finishDownload("下载记录丢了，去通知栏里点开安装包")
                progress.state == DownloadManager.STATUS_SUCCESSFUL -> {
                    downloading = false
                    resetDownloadButton("重新下载")
                    val error = ApkDownload.install(this@AboutActivity, downloadId)
                    if (error != null) {
                        binding.updateNotes.text = "安装包已下载，但系统没能唤起安装器：$error"
                        binding.updateNotes.visibility = View.VISIBLE
                        toast("去通知栏点开安装包")
                    }
                }
                progress.state == DownloadManager.STATUS_FAILED -> {
                    finishDownload("下载失败，网络断了或 GitHub 连不上，可以再试一次")
                }
                else -> {
                    val percent = (progress.fraction * 100).toInt()
                    binding.updateDownload.text = "正在下载 $percent%"
                    binding.root.postDelayed(this, 500)
                }
            }
        }
    }

    private fun finishDownload(message: String) {
        downloading = false
        resetDownloadButton("重试下载")
        toast(message)
        binding.updateNotes.text = message
        binding.updateNotes.visibility = View.VISIBLE
    }

    private fun resetDownloadButton(text: String) {
        binding.updateDownload.isEnabled = true
        binding.updateDownload.alpha = 1f
        val size = pending?.sizeText().orEmpty()
        binding.updateDownload.text = if (size.isBlank()) text else "$text · $size"
    }

    /** 标签有的带 v 有的不带，展示前统一一次，别出现 vv1.1.4。 */
    private fun prettyTag(tag: String): String =
        if (tag.startsWith("v", ignoreCase = true)) tag else "v" + tag

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            toast("这台设备上没有能打开网页的应用")
        }
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun barStyle(): SystemBarStyle = if (ThemeFx.isDark(this)) {
        SystemBarStyle.dark(Color.TRANSPARENT)
    } else {
        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
    }

    private fun applyInsets() {
        val horizontal = dp(16)
        val bottom = dp(8)
        ViewCompat.setOnApplyWindowInsetsListener(binding.aboutRoot) { view, insets ->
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

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun versionName(): String =
        runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "1.0.0"
        }.getOrDefault("1.0.0")
}

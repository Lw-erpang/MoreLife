package app.morelife

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import app.morelife.core.ThemeFx
import app.morelife.core.themeModeLabel
import app.morelife.databinding.ActivityAboutBinding

/**
 * 关于页：项目是什么、能做什么、协议细节从哪来。
 *
 * 放在独立页面而不是弹窗：内容不多但需要读者自己扫，弹窗里小字滚动体验很差。
 */
class AboutActivity : ComponentActivity() {

    private lateinit var binding: ActivityAboutBinding
    private var appliedTheme = ""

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
    }

    override fun onResume() {
        super.onResume()
        if (appliedTheme != ThemeFx.mode(this)) recreate()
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

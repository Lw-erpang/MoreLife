package app.morelife

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import app.morelife.core.QrVehicle
import app.morelife.core.QrVehicleParser
import app.morelife.databinding.ActivityScanBinding
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executors

/**
 * 扫码页。
 *
 * 只负责“把码读出来”，连接策略留给主界面：扫码结果以 SSID/密码/可选 IP 的形式回传，
 * 由主界面决定是填配置还是立刻开始投屏。识别不了时提供相册与粘贴两条兜底路径。
 */
class ScanActivity : ComponentActivity() {

    companion object {
        const val EXTRA_SSID = "vehicle_ssid"
        const val EXTRA_PASSWORD = "vehicle_password"
        const val EXTRA_HOST = "vehicle_host"
        const val EXTRA_NAME = "vehicle_name"
        const val EXTRA_MODEL = "vehicle_model"
        const val EXTRA_MAC = "vehicle_mac"

        fun readVehicle(intent: Intent?): QrVehicle? {
            val data = intent ?: return null
            val ssid = data.getStringExtra(EXTRA_SSID)?.takeIf { it.isNotBlank() } ?: return null
            return QrVehicle(
                ssid = ssid,
                password = data.getStringExtra(EXTRA_PASSWORD).orEmpty(),
                host = data.getStringExtra(EXTRA_HOST)?.takeIf { it.isNotBlank() },
                name = data.getStringExtra(EXTRA_NAME)?.takeIf { it.isNotBlank() },
                modelId = data.getStringExtra(EXTRA_MODEL)?.takeIf { it.isNotBlank() },
                mac = data.getStringExtra(EXTRA_MAC)?.takeIf { it.isNotBlank() },
            )
        }
    }

    private lateinit var binding: ActivityScanBinding
    private val worker = Executors.newSingleThreadExecutor()
    private val scanner: BarcodeScanner by lazy {
        BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(
                    Barcode.FORMAT_QR_CODE,
                    Barcode.FORMAT_DATA_MATRIX,
                    Barcode.FORMAT_AZTEC,
                    Barcode.FORMAT_PDF417,
                )
                .build(),
        )
    }

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null

    @Volatile
    private var handled = false

    private var torchOn = false

    private val cameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) startCamera() else status("没有相机权限", "可以在设置里授权，或改用「粘贴文本」手填配对信息。")
    }

    private val photoPicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@registerForActivityResult
        decodeImage(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        window.isNavigationBarContrastEnforced = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityScanBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.scanRoot) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            binding.topBar.updateLayoutParams<FrameLayout.LayoutParams> { topMargin = bars.top + dp(10) }
            binding.bottomPanel.updatePadding(
                left = dp(20) + bars.left,
                right = dp(20) + bars.right,
                bottom = dp(18) + bars.bottom,
            )
            insets
        }

        binding.backButton.setOnClickListener { finish() }
        binding.torchButton.setOnClickListener { toggleTorch() }
        binding.pickButton.setOnClickListener { photoPicker.launch("image/*") }
        binding.pasteButton.setOnClickListener { showPasteDialog() }

        pulseTarget()

        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onDestroy() {
        provider?.unbindAll()
        runCatching { scanner.close() }
        worker.shutdownNow()
        super.onDestroy()
    }

    // ---------------- 相机 ----------------

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val cameraProvider = runCatching { future.get() }.getOrNull()
            if (cameraProvider == null) {
                status("相机不可用", "请改用「粘贴文本」输入二维码内容。")
                return@addListener
            }
            provider = cameraProvider
            val preview = Preview.Builder().build().also {
                it.surfaceProvider = binding.previewView.surfaceProvider
            }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(worker, ::analyze)
            try {
                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis,
                )
            } catch (error: Exception) {
                status("相机启动失败", "请改用「粘贴文本」输入二维码内容。")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        if (handled) {
            proxy.close()
            return
        }
        val media = proxy.image
        if (media == null) {
            proxy.close()
            return
        }
        val image = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
        scanner.process(image)
            .addOnSuccessListener { barcodes -> handleBarcodes(barcodes) }
            .addOnCompleteListener { proxy.close() }
    }

    private fun handleBarcodes(barcodes: List<Barcode>) {
        if (handled || barcodes.isEmpty()) return
        for (barcode in barcodes) {
            val raw = barcode.rawValue ?: continue
            val vehicle = QrVehicleParser.parse(raw) ?: continue
            deliver(vehicle)
            return
        }
        if (barcodes.any { !it.rawValue.isNullOrBlank() }) {
            status("这个码不是车辆配对码", "请对准仪表投屏页上的二维码；也可以从相册选图或粘贴文本。")
        }
    }

    private fun decodeImage(uri: android.net.Uri) {
        status("正在识别图片…", "如果一直没反应，可以改用「粘贴文本」。")
        val image = runCatching { InputImage.fromFilePath(this, uri) }.getOrNull()
        if (image == null) {
            status("图片读取失败", "换一张二维码截图，或改用「粘贴文本」。")
            return
        }
        scanner.process(image)
            .addOnSuccessListener { barcodes -> handleBarcodes(barcodes) }
            .addOnFailureListener { status("识别失败", "换一张更清晰的二维码截图试试。") }
    }

    // ---------------- 结果 ----------------

    private fun deliver(vehicle: QrVehicle) {
        if (handled) return
        handled = true
        setResult(
            RESULT_OK,
            Intent().apply {
                putExtra(EXTRA_SSID, vehicle.ssid)
                putExtra(EXTRA_PASSWORD, vehicle.password)
                vehicle.host?.let { putExtra(EXTRA_HOST, it) }
                vehicle.name?.let { putExtra(EXTRA_NAME, it) }
                vehicle.modelId?.let { putExtra(EXTRA_MODEL, it) }
                vehicle.mac?.let { putExtra(EXTRA_MAC, it) }
            },
        )
        finish()
    }

    // ---------------- 交互 ----------------

    private fun toggleTorch() {
        val control = camera?.cameraControl ?: return
        torchOn = !torchOn
        control.enableTorch(torchOn)
        binding.torchButton.alpha = if (torchOn) 1f else 0.55f
    }

    private fun showPasteDialog() {
        val density = resources.displayMetrics.density
        val input = EditText(this).apply {
            hint = "粘贴二维码里的整段文本"
            setTextColor(ContextCompat.getColor(this@ScanActivity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@ScanActivity, R.color.text_muted))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            setPadding((16 * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (12 * density).toInt())
        }
        val wrapper = FrameLayout(this).apply {
            setPadding((8 * density).toInt(), (8 * density).toInt(), (8 * density).toInt(), 0)
            addView(input)
        }
        val dialog = android.app.AlertDialog.Builder(this, R.style.Theme_MoreLife_Dialog)
            .setTitle("粘贴配对信息")
            .setView(wrapper)
            .setPositiveButton("识别") { _, _ ->
                val vehicle = QrVehicleParser.parse(input.text.toString())
                if (vehicle == null) {
                    Toast.makeText(this, "这段文本里没有可用的热点信息", Toast.LENGTH_LONG).show()
                } else {
                    deliver(vehicle)
                }
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.show()
    }

    private fun status(title: String, hint: String) {
        binding.statusText.text = title
        binding.hintText.text = hint
    }

    private fun pulseTarget() {
        val target: View = binding.scanTarget
        val animator = android.animation.ObjectAnimator.ofFloat(target, "alpha", 1f, 0.45f).apply {
            duration = 1_100L
            repeatCount = android.animation.ValueAnimator.INFINITE
            repeatMode = android.animation.ValueAnimator.REVERSE
        }
        animator.start()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}

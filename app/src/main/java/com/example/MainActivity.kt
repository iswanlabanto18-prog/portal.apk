package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import java.io.File
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Portal Siswa (Kiosk CBT). Antarmuka & logika ujian = assets/index.html.
 * Lapisan keamanan super ketat native:
 * - Anti-Screenshot & Anti-Screen-Recording (FLAG_SECURE selalu aktif + ScreenCaptureCallback API 34+)
 * - Anti-Bagi-Layar (resizeableActivity=false + deteksi isInMultiWindowMode runtime)
 * - Anti-Aplikasi-Mengambang / Overlay / PiP (HIDE_OVERLAY_WINDOWS API 31+, supportsPictureInPicture=false, focus monitor)
 * - Paksa Volume di atas 50% (dipertahankan >= 70% & blokir tombol Volume Down / Mute)
 * - Sirine Alarm Native keras saat terjadi pelanggaran + kunci layar ujian
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val HOST = "appassets.androidplatform.net"
        private const val START_URL = "https://$HOST/assets/index.html"
        private const val MIN_VOLUME_RATIO = 0.70 // Tetapkan di atas 50% (70% agar sesuai batas wajib)
        private const val EXAM_GRACE_MS = 5000L
    }

    private lateinit var webContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var assetLoader: WebViewAssetLoader
    private lateinit var audio: AudioManager
    private var examActive = false
    private var leftApp = false
    private var internalDialogOpen = false
    private var examStartTime = 0L
    private var rendererRecoveryCount = 0
    private var pendingRequest: PermissionRequest? = null
    private var multiWindowDialog: AlertDialog? = null
    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var nativeAlarmRunning = false
    private var alarmThread: Thread? = null
    private var screenCaptureCallback: Any? = null

    private val securityGuard = object : Runnable {
        override fun run() {
            if (!examActive && !nativeAlarmRunning) return
            enforceVolume()
            if (examActive) {
                checkMultiWindowOrOverlay()
            }
            handler.postDelayed(this, 500)
        }
    }

    private val focusLossTrigger = Runnable {
        if (examActive && !internalDialogOpen && !hasWindowFocus() &&
            System.currentTimeMillis() - examStartTime > EXAM_GRACE_MS
        ) {
            leftApp = true
            triggerExamViolation()
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            internalDialogOpen = false
            val req = pendingRequest ?: return@registerForActivityResult
            pendingRequest = null
            val ok = req.resources.filter { r -> androidPermission(r)?.let { hasPermission(it) } == true }
            if (ok.isEmpty()) req.deny() else req.grant(ok.toTypedArray())
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Keamanan Super Ketat: Anti-Screenshot & Anti-Overlay diterapkan sejak awal
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            window.setHideOverlayWindows(true)
        }

        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        volumeControlStream = AudioManager.STREAM_MUSIC
        enforceVolume()

        webContainer = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        setContentView(webContainer)

        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webContainer.post {
            if (!isFinishing && !isDestroyed && !::webView.isInitialized) {
                attachNewWebView(useSoftwareFallback = isEmulator())
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (examActive && ::webView.isInitialized) {
                    webView.evaluateJavascript("if(typeof bukaModalKeluar==='function')bukaModalKeluar();", null)
                } else {
                    finish()
                }
            }
        })

        checkMultiWindowOrOverlay()
    }

    private fun getSystemProperty(key: String): String {
        return try {
            val clazz = Class.forName("android.os.SystemProperties")
            val get = clazz.getMethod("get", String::class.java)
            (get.invoke(null, key) as? String).orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun isEmulator(): Boolean {
        val fingerprint = Build.FINGERPRINT.lowercase()
        val model = Build.MODEL.lowercase()
        val manufacturer = Build.MANUFACTURER.lowercase()
        val brand = Build.BRAND.lowercase()
        val device = Build.DEVICE.lowercase()
        val product = Build.PRODUCT.lowercase()
        val hardware = Build.HARDWARE.lowercase()
        val board = Build.BOARD.lowercase()
        val qemuProp = getSystemProperty("ro.kernel.qemu")
        val bootQemu = getSystemProperty("ro.boot.qemu")
        val virtualDev = getSystemProperty("ro.hardware.virtual_device")
        val hasX86Abi = Build.SUPPORTED_ABIS.any { it.contains("x86", ignoreCase = true) }
        val hasQemuPipe = try {
            File("/dev/qemu_pipe").exists() || File("/dev/goldfish_pipe").exists()
        } catch (_: Exception) {
            false
        }

        return qemuProp == "1" ||
            bootQemu == "1" ||
            virtualDev == "1" ||
            hasQemuPipe ||
            hasX86Abi ||
            fingerprint.contains("generic") ||
            fingerprint.startsWith("unknown") ||
            fingerprint.contains("emulator") ||
            model.contains("google_sdk") ||
            model.contains("emulator") ||
            model.contains("cuttlefish") ||
            model.contains("android sdk built for") ||
            manufacturer.contains("genymotion") ||
            (brand.startsWith("generic") && device.startsWith("generic")) ||
            device.contains("emu") ||
            device.contains("vsoc") ||
            device.contains("cutf") ||
            product.contains("google_sdk") ||
            product.contains("sdk_gphone") ||
            product.contains("sdk_phone") ||
            product.contains("emulator") ||
            product.contains("cf_") ||
            product.contains("vsoc") ||
            product.contains("gce_") ||
            hardware.contains("goldfish") ||
            hardware.contains("ranchu") ||
            hardware.contains("cutf") ||
            hardware.contains("vsoc") ||
            hardware.contains("qemu") ||
            hardware.contains("virtio") ||
            board.contains("goldfish") ||
            board.contains("cutf")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun attachNewWebView(useSoftwareFallback: Boolean) {
        val wv = WebView(this)
        if (useSoftwareFallback) {
            wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }
        // Blokir long-press copy / context menu
        wv.isLongClickable = false
        wv.isHapticFeedbackEnabled = false
        wv.setOnLongClickListener { true }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }
        wv.addJavascriptInterface(Bridge(), "AndroidBridge")

        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?, request: WebResourceRequest?
            ): WebResourceResponse? {
                request ?: return null
                return assetLoader.shouldInterceptRequest(request.url)
            }

            // Halaman utama tidak boleh berpindah ke situs lain
            override fun shouldOverrideUrlLoading(
                view: WebView?, request: WebResourceRequest?
            ): Boolean = request != null && request.isForMainFrame && request.url.host != HOST

            override fun onRenderProcessGone(
                view: WebView?, detail: RenderProcessGoneDetail?
            ): Boolean {
                if (isFinishing || isDestroyed) return true
                webContainer.removeAllViews()
                try {
                    view?.destroy()
                } catch (_: Exception) {}
                if (rendererRecoveryCount < 3) {
                    rendererRecoveryCount++
                    handler.post {
                        if (!isFinishing && !isDestroyed) {
                            attachNewWebView(useSoftwareFallback = true)
                        }
                    }
                }
                return true
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                request ?: return
                runOnUiThread { handlePermission(request) }
            }

            override fun onJsConfirm(
                view: WebView?, url: String?, message: String?, result: JsResult?
            ): Boolean {
                internalDialogOpen = true
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setPositiveButton("OK") { _, _ -> result?.confirm() }
                    .setNegativeButton("Batal") { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .setOnDismissListener { internalDialogOpen = false }
                    .show()
                return true
            }

            override fun onJsAlert(
                view: WebView?, url: String?, message: String?, result: JsResult?
            ): Boolean {
                internalDialogOpen = true
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setPositiveButton("OK") { _, _ -> result?.confirm() }
                    .setOnCancelListener { result?.confirm() }
                    .setOnDismissListener { internalDialogOpen = false }
                    .show()
                return true
            }
        }

        webView = wv
        webContainer.addView(
            wv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        wv.post {
            if (!isFinishing && !isDestroyed && webView === wv) {
                wv.loadUrl(START_URL)
            }
        }
    }

    // ---------- Blokir tombol fisik Volume Down / Mute & Recent Apps saat ujian ----------
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_VOLUME_MUTE) {
            enforceVolume()
            return true
        }
        if (code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val min = ceil(max * MIN_VOLUME_RATIO).toInt().coerceAtLeast(1)
            val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (cur <= min) {
                enforceVolume()
                return true
            }
            val handled = super.dispatchKeyEvent(event)
            enforceVolume()
            return handled
        }
        if (examActive && (code == KeyEvent.KEYCODE_APP_SWITCH || code == KeyEvent.KEYCODE_MENU)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    // ---------- Izin kamera / mikrofon untuk WebView ----------
    private fun androidPermission(resource: String): String? = when (resource) {
        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> Manifest.permission.CAMERA
        PermissionRequest.RESOURCE_AUDIO_CAPTURE -> Manifest.permission.RECORD_AUDIO
        else -> null
    }

    private fun hasPermission(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun handlePermission(request: PermissionRequest) {
        if (request.origin.host != HOST) { request.deny(); return }
        val needed = request.resources.mapNotNull { androidPermission(it) }.distinct()
        if (needed.isEmpty()) { request.deny(); return }
        val missing = needed.filter { !hasPermission(it) }
        if (missing.isEmpty()) {
            request.grant(request.resources.filter { androidPermission(it) != null }.toTypedArray())
        } else {
            pendingRequest?.deny()
            pendingRequest = request
            internalDialogOpen = true
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    // ---------- Mode kiosk & keamanan super ketat ----------
    private fun setExamActive(active: Boolean) {
        if (examActive == active) return
        examActive = active
        val ctrl = WindowInsetsControllerCompat(window, window.decorView)
        if (active) {
            examStartTime = System.currentTimeMillis()
            leftApp = false
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                window.setHideOverlayWindows(true)
            }
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
            try { startLockTask() } catch (_: Exception) {}
            enforceVolume()
            handler.removeCallbacks(securityGuard)
            handler.post(securityGuard)
            checkMultiWindowOrOverlay()
        } else {
            handler.removeCallbacks(focusLossTrigger)
            handler.removeCallbacks(securityGuard)
            stopNativeAlarm()
            try { stopLockTask() } catch (_: Exception) {}
            ctrl.show(WindowInsetsCompat.Type.systemBars())
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            leftApp = false
        }
    }

    private fun enforceVolume() {
        try {
            if (audio.isStreamMute(AudioManager.STREAM_MUSIC)) {
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
            }
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (max > 0) {
                val min = ceil(max * MIN_VOLUME_RATIO).toInt().coerceAtLeast(1)
                if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) < min) {
                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, min, 0)
                }
            }
        } catch (_: Exception) {}
    }

    private fun getCurrentVolumePercent(): Int {
        return try {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (max <= 0) 100 else ((audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f) / max).roundToInt()
        } catch (_: Exception) {
            100
        }
    }

    // ---------- Anti Bagi Layar & Anti Aplikasi Mengambang ----------
    private fun isFloatingOrSplitScreen(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
            (isInMultiWindowMode || isInPictureInPictureMode)
    }

    private fun checkMultiWindowOrOverlay() {
        if (isFloatingOrSplitScreen()) {
            if (examActive && System.currentTimeMillis() - examStartTime > EXAM_GRACE_MS) {
                triggerExamViolation()
            }
            showMultiWindowBlockedDialog()
        } else {
            multiWindowDialog?.let {
                if (it.isShowing) it.dismiss()
                multiWindowDialog = null
            }
        }
    }

    private fun showMultiWindowBlockedDialog() {
        if (isFinishing || isDestroyed) return
        if (multiWindowDialog?.isShowing == true) return
        internalDialogOpen = true
        multiWindowDialog = AlertDialog.Builder(this)
            .setTitle("Mode Bagi Layar / Mengambang Dilarang")
            .setMessage("Keamanan ujian melarang fitur Bagi Layar (Split Screen) dan Aplikasi Mengambang. Kembalikan aplikasi ke layar penuh untuk melanjutkan.")
            .setCancelable(false)
            .setPositiveButton("Tutup Aplikasi") { _, _ -> finish() }
            .setOnDismissListener { internalDialogOpen = false }
            .show()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        if (isInMultiWindowMode) {
            checkMultiWindowOrOverlay()
        } else {
            multiWindowDialog?.dismiss()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            checkMultiWindowOrOverlay()
        }
    }

    // ---------- Sirine Alarm Native Keras ----------
    private fun startNativeAlarm() {
        enforceVolume()
        if (nativeAlarmRunning) return
        nativeAlarmRunning = true
        handler.removeCallbacks(securityGuard)
        handler.post(securityGuard)

        alarmThread = Thread {
            val sampleRate = 22050
            val chunkSamples = sampleRate / 10 // 100ms chunks
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(chunkSamples * 2)

            val track = try {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            } catch (_: Exception) {
                null
            }

            if (track == null) {
                nativeAlarmRunning = false
                return@Thread
            }

            try {
                track.play()
                val buf = ShortArray(chunkSamples)
                var phase = 0.0
                var tick = 0
                while (nativeAlarmRunning) {
                    val freq = if ((tick / 3) % 2 == 0) 980.0 else 720.0
                    val phaseInc = 2.0 * PI * freq / sampleRate
                    for (i in buf.indices) {
                        buf[i] = (sin(phase) * 28000.0).toInt().toShort()
                        phase += phaseInc
                        if (phase > 2.0 * PI) phase -= 2.0 * PI
                    }
                    track.write(buf, 0, buf.size)
                    if (tick % 12 == 0) {
                        vibrateWarning()
                    }
                    tick++
                }
            } catch (_: Exception) {
            } finally {
                try {
                    track.stop()
                    track.release()
                } catch (_: Exception) {}
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun stopNativeAlarm() {
        nativeAlarmRunning = false
        alarmThread?.interrupt()
        alarmThread = null
    }

    private fun vibrateWarning() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(350, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(350)
            }
        } catch (_: Exception) {}
    }

    // ---------- Deteksi keluar aplikasi, screenshot, atau aplikasi mengambang ----------
    override fun onStart() {
        super.onStart()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val cb = Activity.ScreenCaptureCallback {
                if (examActive && System.currentTimeMillis() - examStartTime > EXAM_GRACE_MS) {
                    triggerExamViolation()
                }
            }
            screenCaptureCallback = cb
            try {
                registerScreenCaptureCallback(mainExecutor, cb)
            } catch (_: Exception) {}
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (examActive && System.currentTimeMillis() - examStartTime > EXAM_GRACE_MS) {
            leftApp = true
            triggerExamViolation()
        }
    }

    override fun onStop() {
        super.onStop()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            (screenCaptureCallback as? Activity.ScreenCaptureCallback)?.let {
                try { unregisterScreenCaptureCallback(it) } catch (_: Exception) {}
            }
            screenCaptureCallback = null
        }
        if (examActive && !isChangingConfigurations && System.currentTimeMillis() - examStartTime > EXAM_GRACE_MS) {
            leftApp = true
            startNativeAlarm()
        }
    }

    override fun onResume() {
        super.onResume()
        enforceVolume()
        if (examActive) {
            val ctrl = WindowInsetsControllerCompat(window, window.decorView)
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
        }
        checkMultiWindowOrOverlay()
        reportIfReturned()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            handler.removeCallbacks(focusLossTrigger)
            reportIfReturned()
        } else if (examActive && !internalDialogOpen &&
            System.currentTimeMillis() - examStartTime > EXAM_GRACE_MS
        ) {
            handler.removeCallbacks(focusLossTrigger)
            handler.postDelayed(focusLossTrigger, 900)
        }
    }

    private fun triggerExamViolation() {
        if (!examActive) return
        startNativeAlarm()
        if (::webView.isInitialized) {
            webView.post {
                webView.evaluateJavascript(
                    "if(typeof handleExamViolation==='function'&&isExamActive)handleExamViolation();",
                    null
                )
            }
        }
    }

    private fun reportIfReturned() {
        if (examActive && leftApp) {
            leftApp = false
            handler.postDelayed({
                if (::webView.isInitialized) {
                    webView.evaluateJavascript(
                        "if(typeof handleExamViolation==='function'&&isExamActive)handleExamViolation();",
                        null
                    )
                }
            }, 400)
        }
    }

    override fun onDestroy() {
        stopNativeAlarm()
        handler.removeCallbacksAndMessages(null)
        webContainer.removeAllViews()
        if (::webView.isInitialized) {
            webView.destroy()
        }
        super.onDestroy()
    }

    // ---------- Jembatan JavaScript <-> Android ----------
    private inner class Bridge {
        @JavascriptInterface
        fun onExamState(active: Boolean) {
            runOnUiThread { setExamActive(active) }
        }

        @JavascriptInterface
        fun startNativeAlarm() {
            runOnUiThread { this@MainActivity.startNativeAlarm() }
        }

        @JavascriptInterface
        fun stopNativeAlarm() {
            runOnUiThread { this@MainActivity.stopNativeAlarm() }
        }

        @JavascriptInterface
        fun getVolumePercent(): Int = getCurrentVolumePercent()

        @JavascriptInterface
        fun getClipboard(): String {
            if (examActive) return ""
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip ?: return ""
            if (clip.itemCount == 0) return ""
            return clip.getItemAt(0).coerceToText(this@MainActivity)?.toString() ?: ""
        }
    }
}

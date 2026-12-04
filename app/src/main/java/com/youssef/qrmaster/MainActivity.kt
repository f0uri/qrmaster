package com.youssef.qrmaster

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Base64
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import org.json.JSONObject
import java.util.Locale

class MainActivity : ComponentActivity() {

    companion object {
        private const val APP_HOST = "appassets.qrmaster.local"
        private const val ENTRY_URL = "https://appassets.qrmaster.local/index.html"
    }

    private lateinit var webView: WebView
    private lateinit var rootLayout: FrameLayout
    private lateinit var otaManager: OtaUpdateManager
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPermission: PermissionRequest? = null

    private val pickFileLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = fileChooserCallback
        fileChooserCallback = null
        if (callback != null) {
            val uris = if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            } else {
                null
            }
            callback.onReceiveValue(uris)
        }
    }

    private val cameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val req = pendingWebPermission
        pendingWebPermission = null
        if (req != null) {
            if (granted) req.grant(req.resources) else req.deny()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applySystemBars(isDark = false)

        otaManager = OtaUpdateManager(
            context = applicationContext,
            onEvent = { event ->
                val quoted = JSONObject.quote(event.toString())
                runOnUiThread {
                    if (::webView.isInitialized) {
                        webView.evaluateJavascript(
                            "window.__onOtaEvent && window.__onOtaEvent(JSON.parse($quoted))",
                            null
                        )
                    }
                }
            },
            onReloadRequested = {
                runOnUiThread {
                    if (::webView.isInitialized) {
                        webView.clearCache(true)
                        webView.loadUrl(ENTRY_URL)
                    }
                }
            }
        )
        otaManager.prepareForLaunch()

        webView = WebView(this).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.parseColor("#F7F5F0"))

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = true
                cacheMode = WebSettings.LOAD_NO_CACHE
                mediaPlaybackRequiresUserGesture = false
                useWideViewPort = true
                loadWithOverviewMode = true
                textZoom = 100
                userAgentString = "$userAgentString QRMasterApp"
            }

            addJavascriptInterface(QRMasterBridge(), "QRMasterBridge")

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    val uri = request?.url ?: return null
                    if ("https".equals(uri.scheme, ignoreCase = true) &&
                        APP_HOST.equals(uri.host, ignoreCase = true)
                    ) {
                        val rawPath = uri.path.orEmpty()
                        val relPath = if (rawPath.isEmpty() || rawPath == "/") "index.html" else rawPath.trimStart('/')
                        val stream = otaManager.openAsset(relPath) ?: return WebResourceResponse(
                            "text/plain",
                            "UTF-8",
                            404,
                            "Not Found",
                            mapOf("Cache-Control" to "no-store"),
                            "".byteInputStream()
                        )
                        val (mime, encoding) = resolveMimeAndEncoding(relPath)
                        val headers = mapOf(
                            "Cache-Control" to "no-store, no-cache, must-revalidate",
                            "Access-Control-Allow-Origin" to "https://$APP_HOST"
                        )
                        return WebResourceResponse(mime, encoding, 200, "OK", headers, stream)
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
                    if (scheme == "https" && APP_HOST.equals(uri.host, ignoreCase = true)) {
                        return false
                    }
                    if (scheme == "data" || scheme == "blob") {
                        return false
                    }
                    if (scheme == "http" || scheme == "https") {
                        openExternalUri(uri)
                        return true
                    }
                    return true
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    fileChooserCallback?.onReceiveValue(null)
                    fileChooserCallback = filePathCallback
                    return try {
                        val intent = fileChooserParams?.createIntent()
                            ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "image/*"
                            }
                        pickFileLauncher.launch(intent)
                        true
                    } catch (_: Exception) {
                        fileChooserCallback = null
                        false
                    }
                }

                override fun onPermissionRequest(request: PermissionRequest?) {
                    if (request == null) return
                    val wantsCamera = request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                    if (!wantsCamera) {
                        request.deny()
                        return
                    }
                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA)
                        == PackageManager.PERMISSION_GRANTED
                    ) {
                        request.grant(request.resources)
                    } else {
                        pendingWebPermission = request
                        cameraPermLauncher.launch(Manifest.permission.CAMERA)
                    }
                }
            }
        }

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#F7F5F0"))
            addView(
                webView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars()).let {
                Insets.of(it.left, it.top, it.right, it.bottom)
            }
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            view.updatePadding(
                left = systemBars.left,
                top = systemBars.top,
                right = systemBars.right,
                bottom = maxOf(systemBars.bottom, ime)
            )
            WindowInsetsCompat.CONSUMED
        }
        setContentView(rootLayout)
        webView.loadUrl(ENTRY_URL)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("window.__handleBackPress && window.__handleBackPress()") { res ->
                    if (res != "true") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })
    }

    override fun onResume() {
        super.onResume()
        if (::otaManager.isInitialized) {
            otaManager.resumePendingApkInstallIfPermitted(this)
            otaManager.checkForUpdates(manual = false)
        }
    }

    private fun resolveMimeAndEncoding(path: String): Pair<String, String?> {
        val lower = path.lowercase(Locale.US)
        return when {
            lower.endsWith(".html") -> "text/html" to "UTF-8"
            lower.endsWith(".js") || lower.endsWith(".mjs") -> "application/javascript" to "UTF-8"
            lower.endsWith(".css") -> "text/css" to "UTF-8"
            lower.endsWith(".json") -> "application/json" to "UTF-8"
            lower.endsWith(".svg") -> "image/svg+xml" to "UTF-8"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg" to null
            lower.endsWith(".png") -> "image/png" to null
            lower.endsWith(".webp") -> "image/webp" to null
            lower.endsWith(".woff2") -> "font/woff2" to null
            else -> "application/octet-stream" to null
        }
    }

    @Suppress("DEPRECATION")
    private fun applySystemBars(isDark: Boolean) {
        val bg = if (isDark) Color.parseColor("#0D1117") else Color.parseColor("#F7F5F0")
        window.statusBarColor = bg
        window.navigationBarColor = bg
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isDark
            isAppearanceLightNavigationBars = !isDark
        }
        if (::rootLayout.isInitialized) {
            rootLayout.setBackgroundColor(bg)
        }
        if (::webView.isInitialized) {
            webView.setBackgroundColor(bg)
        }
    }

    private fun openExternalUri(uri: Uri) {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
            }
            startActivity(intent)
        }
    }

    private fun emitScanResult(status: String, value: String? = null) {
        val payload = JSONObject().apply {
            put("status", status)
            if (value != null) put("value", value)
        }
        val quoted = JSONObject.quote(payload.toString())
        runOnUiThread {
            webView.evaluateJavascript(
                "window.__onNativeScanResult && window.__onNativeScanResult(JSON.parse($quoted))",
                null
            )
        }
    }

    inner class QRMasterBridge {

        @JavascriptInterface
        fun startScan() {
            runOnUiThread {
                val options = GmsBarcodeScannerOptions.Builder()
                    .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                    .enableAutoZoom()
                    .build()

                GmsBarcodeScanning.getClient(this@MainActivity, options)
                    .startScan()
                    .addOnSuccessListener { barcode ->
                        val raw = barcode.rawValue
                        if (!raw.isNullOrBlank()) {
                            emitScanResult("ok", raw)
                        } else {
                            emitScanResult("cancel")
                        }
                    }
                    .addOnCanceledListener {
                        emitScanResult("cancel")
                    }
                    .addOnFailureListener {
                        emitScanResult("error")
                    }
            }
        }

        @JavascriptInterface
        fun saveQrPng(dataUrl: String): String {
            return runCatching {
                val comma = dataUrl.indexOf(',')
                val base64Part = if (comma >= 0) dataUrl.substring(comma + 1) else dataUrl
                val bytes = Base64.decode(base64Part, Base64.DEFAULT)

                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "QRMaster_${System.currentTimeMillis()}.png")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/QRMaster")
                    }
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore URI null")
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                    out.flush()
                } ?: throw IllegalStateException("OutputStream null")
                "ok"
            }.getOrDefault("err")
        }

        @JavascriptInterface
        fun shareText(text: String) {
            if (text.isBlank()) return
            runOnUiThread {
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                startActivity(Intent.createChooser(sendIntent, "مشاركة الرمز"))
            }
        }

        @JavascriptInterface
        fun copyText(text: String) {
            if (text.isBlank()) return
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("QRMaster", text))
        }

        @JavascriptInterface
        fun openUrl(url: String) {
            val trimmed = url.trim()
            if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                runOnUiThread {
                    openExternalUri(Uri.parse(trimmed))
                }
            }
        }

        @JavascriptInterface
        fun setTheme(mode: String) {
            val dark = mode.equals("dark", ignoreCase = true)
            runOnUiThread {
                applySystemBars(dark)
            }
        }

        @JavascriptInterface
        fun getOtaInfo(): String {
            return otaManager.getInfoJson()
        }

        @JavascriptInterface
        fun checkOtaUpdate(manual: Boolean) {
            otaManager.checkForUpdates(manual)
        }

        @JavascriptInterface
        fun applyPendingOta(): Boolean {
            return otaManager.applyPendingOta()
        }

        @JavascriptInterface
        fun installPendingApk() {
            runOnUiThread {
                otaManager.downloadAndInstallPendingApk(this@MainActivity)
            }
        }

        @JavascriptInterface
        fun markBootHealthy() {
            otaManager.markBootHealthy()
        }
    }
}

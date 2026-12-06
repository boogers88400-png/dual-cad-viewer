package com.mct.dualcadviewer

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.webkit.WebViewAssetLoader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {

    enum class EngineMode { NONE, ENGINE_2D, ENGINE_3D }

    private val ext2D = setOf("dwg", "dxf")
    private val ext3D = setOf("step", "stp", "iges", "igs", "brep", "brp", "stl", "obj", "ply", "glb", "gltf")

    private lateinit var rootLayout: FrameLayout
    private lateinit var webView: WebView
    private lateinit var emptyOverlay: LinearLayout
    private lateinit var statusLabel: TextView
    private lateinit var assetLoader: WebViewAssetLoader

    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var currentMode: EngineMode = EngineMode.NONE
    private var isEnginePageReady: Boolean = false
    private var pendingFileToLoad: Pair<String, Long>? = null // (fileName, timestamp)
    private var activeCadFile: File? = null
    private var hasTriggeredInitialPicker: Boolean = false

    private val openDocLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            handleCadUri(uri)
        } else if (currentMode == EngineMode.NONE) {
            emptyOverlay.visibility = View.VISIBLE
            statusLabel.text = "2D (DWG·DXF)  |  3D (STEP·IGES·STL·OBJ·GLB)"
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#0B1120")
        window.navigationBarColor = Color.parseColor("#0B1120")

        setupAssetLoader()
        buildUi()

        val incomingUri = extractUriFromIntent(intent)
        if (incomingUri != null) {
            emptyOverlay.visibility = View.GONE
            handleCadUri(incomingUri)
        } else {
            // 앱 아이콘 단독 실행 시 바로 파일 선택 창 오픈
            emptyOverlay.visibility = View.VISIBLE
            if (!hasTriggeredInitialPicker) {
                hasTriggeredInitialPicker = true
                rootLayout.post { launchFilePicker() }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val uri = extractUriFromIntent(intent)
        if (uri != null) {
            emptyOverlay.visibility = View.GONE
            handleCadUri(uri)
        }
    }

    private fun setupAssetLoader() {
        // 정확한 MIME(application/wasm, application/javascript 등)을 보장하는 Assets 핸들러
        val strictAssetsHandler = WebViewAssetLoader.PathHandler { path ->
            try {
                val cleanPath = path.removePrefix("/")
                val stream = assets.open(cleanPath)
                val mime = when {
                    cleanPath.endsWith(".html", true) -> "text/html"
                    cleanPath.endsWith(".js", true) || cleanPath.endsWith(".mjs", true) -> "application/javascript"
                    cleanPath.endsWith(".wasm", true) -> "application/wasm"
                    cleanPath.endsWith(".css", true) -> "text/css"
                    cleanPath.endsWith(".svg", true) -> "image/svg+xml"
                    cleanPath.endsWith(".json", true) -> "application/json"
                    else -> "application/octet-stream"
                }
                val headers = mapOf(
                    "Access-Control-Allow-Origin" to "*",
                    "Cache-Control" to "no-cache"
                )
                WebResourceResponse(mime, "UTF-8", 200, "OK", headers, stream)
            } catch (_: Exception) {
                null
            }
        }

        // 대용량 CAD 바이너리를 Base64 없이 원시 바이트로 WebView에 직접 전달하는 핸들러
        val cadFileHandler = WebViewAssetLoader.PathHandler { _ ->
            val file = activeCadFile
            if (file != null && file.exists()) {
                try {
                    val headers = mapOf(
                        "Access-Control-Allow-Origin" to "*",
                        "Cache-Control" to "no-store"
                    )
                    WebResourceResponse(
                        "application/octet-stream",
                        null,
                        200,
                        "OK",
                        headers,
                        FileInputStream(file)
                    )
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
        }

        assetLoader = WebViewAssetLoader.Builder()
            .setDomain("appassets.androidplatform.net")
            .addPathHandler("/assets/", strictAssetsHandler)
            .addPathHandler("/cadfile/", cadFileHandler)
            .build()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildUi() {
        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            webChromeClient = WebChromeClient()
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    return assetLoader.shouldInterceptRequest(request.url)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    isEnginePageReady = true
                    val pending = pendingFileToLoad
                    if (pending != null) {
                        pendingFileToLoad = null
                        dispatchFileToWebView(pending.first, pending.second)
                    }
                }
            }
        }
        rootLayout.addView(
            webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // 파일 선택 취소 시에만 보이는 초간단 단독 실행 대기 화면
        emptyOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0B1120"))
            val pad = dp(28)
            setPadding(pad, pad, pad, pad)

            val title = TextView(this@MainActivity).apply {
                text = "CAD 뷰어 (2D · 3D)"
                setTextColor(Color.parseColor("#F8FAFC"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                gravity = Gravity.CENTER
            }
            addView(title)

            statusLabel = TextView(this@MainActivity).apply {
                text = "2D (DWG·DXF)  |  3D (STEP·IGES·STL·OBJ·GLB)"
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
                setPadding(0, dp(10), 0, dp(24))
            }
            addView(statusLabel)

            val openBtn = Button(this@MainActivity).apply {
                text = "📂 CAD 파일 바로 열기"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                isAllCaps = false
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#2563EB"))
                    cornerRadius = dp(14).toFloat()
                }
                setPadding(dp(26), dp(14), dp(26), dp(14))
                setOnClickListener { launchFilePicker() }
            }
            addView(
                openBtn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        rootLayout.addView(
            emptyOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        setContentView(rootLayout)
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun launchFilePicker() {
        try {
            openDocLauncher.launch(arrayOf("*/*"))
        } catch (e: Exception) {
            Toast.makeText(this, "파일 선택 창을 열 수 없습니다: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    @Suppress("DEPRECATION")
    private fun extractUriFromIntent(intent: Intent?): Uri? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
            }
            else -> intent.data
        }
    }

    private fun handleCadUri(uri: Uri) {
        ioExecutor.execute {
            try {
                val rawName = queryDisplayName(uri) ?: "drawing"
                val destFile = File(cacheDir, "active_cad_file.bin")

                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(destFile).use { output ->
                        input.copyTo(output, 65536)
                    }
                } ?: throw IllegalStateException("파일 데이터를 읽을 수 없습니다.")

                if (destFile.length() == 0L) {
                    throw IllegalStateException("비어 있는 파일입니다.")
                }

                // 확장자 판별 + 확장자 누락 시 파일 헤더(매직바이트) 자동 분석
                var ext = rawName.substringAfterLast('.', "").lowercase(Locale.ROOT)
                var finalName = rawName
                if (ext !in ext2D && ext !in ext3D) {
                    val detected = sniffCadExtension(destFile)
                    if (detected != null) {
                        ext = detected
                        finalName = "$rawName.$detected"
                    }
                }

                val targetMode = when {
                    ext in ext2D -> EngineMode.ENGINE_2D
                    ext in ext3D -> EngineMode.ENGINE_3D
                    else -> EngineMode.NONE
                }

                if (targetMode == EngineMode.NONE) {
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            "CAD 파일만 열 수 있습니다.\n(2D: DWG·DXF / 3D: STEP·IGES·STL·OBJ·GLB)",
                            Toast.LENGTH_LONG
                        ).show()
                        if (currentMode == EngineMode.NONE) {
                            emptyOverlay.visibility = View.VISIBLE
                        }
                    }
                    return@execute
                }

                activeCadFile = destFile
                val stamp = System.currentTimeMillis()

                runOnUiThread {
                    emptyOverlay.visibility = View.GONE
                    routeToEngine(targetMode, finalName, stamp)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "파일 열기 오류: ${e.message}", Toast.LENGTH_LONG).show()
                    if (currentMode == EngineMode.NONE) {
                        emptyOverlay.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    private fun routeToEngine(targetMode: EngineMode, fileName: String, stamp: Long) {
        val targetUrl = when (targetMode) {
            EngineMode.ENGINE_2D -> "https://appassets.androidplatform.net/assets/viewer2d.html"
            EngineMode.ENGINE_3D -> "https://appassets.androidplatform.net/assets/viewer3d.html"
            EngineMode.NONE -> return
        }

        if (currentMode == targetMode && isEnginePageReady) {
            dispatchFileToWebView(fileName, stamp)
        } else {
            currentMode = targetMode
            isEnginePageReady = false
            pendingFileToLoad = fileName to stamp
            webView.loadUrl(targetUrl)
        }
    }

    private fun dispatchFileToWebView(fileName: String, stamp: Long) {
        val encodedName = URLEncoder.encode(fileName, "UTF-8")
        val fileUrl = "https://appassets.androidplatform.net/cadfile/current?t=$stamp&name=$encodedName"
        val escapedName = fileName.replace("\\", "\\\\").replace("'", "\\'")
        val js = "window.loadCadFromUrl && window.loadCadFromUrl('$fileUrl', '$escapedName');"
        webView.evaluateJavascript(js, null)
    }

    private fun queryDisplayName(uri: Uri): String? {
        if (uri.scheme == "content") {
            try {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (idx >= 0) return cursor.getString(idx)
                        }
                    }
            } catch (_: Exception) {
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun sniffCadExtension(file: File): String? {
        val head = ByteArray(1024)
        val n = try {
            FileInputStream(file).use { it.read(head) }
        } catch (_: Exception) {
            return null
        }
        if (n <= 4) return null

        val ascii = String(head, 0, n, Charsets.ISO_8859_1)
        val upper = ascii.uppercase(Locale.ROOT)

        // 2D DWG (AC10xx)
        if (ascii.startsWith("AC10")) return "dwg"
        // 3D GLB
        if (head[0] == 0x67.toByte() && head[1] == 0x6C.toByte() && head[2] == 0x54.toByte() && head[3] == 0x46.toByte()) return "glb"
        // 3D STEP
        if (upper.contains("ISO-10303-21")) return "step"
        // 3D PLY
        if (ascii.startsWith("ply\n") || ascii.startsWith("ply\r")) return "ply"
        // 2D DXF
        if (upper.contains("SECTION") && (upper.contains("HEADER") || upper.contains("ENTITIES") || upper.contains("CLASSES"))) return "dxf"
        // 3D IGES (fixed 80-char column 73 = 'S')
        if (n >= 80 && head[72] == 'S'.code.toByte()) return "iges"
        // 3D Binary STL check
        if (file.length() >= 84 && n >= 84) {
            val triCount = ((head[80].toInt() and 0xFF)) or
                ((head[81].toInt() and 0xFF) shl 8) or
                ((head[82].toInt() and 0xFF) shl 16) or
                ((head[83].toInt() and 0xFF) shl 24)
            if (triCount > 0 && 84L + triCount.toLong() * 50L == file.length()) return "stl"
        }
        // 3D ASCII STL
        if (ascii.trimStart().startsWith("solid", ignoreCase = true) && upper.contains("FACET")) return "stl"
        // 3D OBJ
        if (ascii.contains("\nv ") && ascii.contains("\nf ")) return "obj"
        // 3D glTF JSON
        if (ascii.trimStart().startsWith("{") && ascii.contains("\"asset\"") && ascii.contains("\"meshes\"")) return "gltf"

        return null
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun openFilePicker() {
            runOnUiThread { launchFilePicker() }
        }
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        webView.destroy()
        super.onDestroy()
    }
}

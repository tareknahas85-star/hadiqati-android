package com.hadiqati.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.view.View
import android.view.WindowManager
import android.webkit.*
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*

private const val MAX_BACKUP_BYTES = 25 * 1024 * 1024

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var container: FrameLayout
    private var cameraUri: Uri? = null

    // Set from JS right before window.open(): true = hidden silent token refresh
    @Volatile private var nextPopupSilent = false

    private val launcher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uri: Uri? = when {
                result.data == null && cameraUri != null -> cameraUri
                result.data?.data != null               -> result.data!!.data
                result.data?.clipData != null           ->
                    result.data!!.clipData!!.getItemAt(0).uri
                else -> null
            }
            cameraUri = null
            uri?.let { readAndSendImage(it) }
        } else {
            cameraUri = null
        }
    }

    private fun readAndSendImage(uri: Uri) {
        Thread {
            try {
                val stream = contentResolver.openInputStream(uri) ?: return@Thread
                val bytes  = stream.readBytes()
                stream.close()
                val mime   = contentResolver.getType(uri) ?: "image/jpeg"
                val b64    = Base64.encodeToString(bytes, Base64.NO_WRAP)
                val data   = "data:$mime;base64,$b64"
                runOnUiThread {
                    webView.evaluateJavascript("onNativePhoto('$data')", null)
                }
            } catch (_: Exception) {
                runOnUiThread {
                    webView.evaluateJavascript("toast('\u274c \u062e\u0637\u0623 \u0641\u064a \u0642\u0631\u0627\u0621\u0629 \u0627\u0644\u0635\u0648\u0631\u0629')", null)
                }
            }
        }.start()
    }

    // ── Backup file: save / open through the system file picker ──────────
    // The backup waits in a private cache file while the picker is open, so it
    // survives Android recreating the activity in the meantime.
    private val pendingBackupFile get() = File(cacheDir, "pending-backup.json")

    private val saveBackupLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || uri == null) {
            pendingBackupFile.delete()
            callJs("onBackupSaved", "cancelled")
        } else {
            Thread {
                try {
                    val bytes = pendingBackupFile.readBytes()
                    val out = contentResolver.openOutputStream(uri, "wt")
                        ?: throw IOException("Cannot open the file")
                    out.use { it.write(bytes) }
                    callJs("onBackupSaved", null)
                } catch (e: Exception) {
                    // Do not leave an empty file behind that looks like a backup
                    try { DocumentsContract.deleteDocument(contentResolver, uri) } catch (_: Exception) {}
                    callJs("onBackupSaved", e.message ?: "Write failed")
                } finally {
                    pendingBackupFile.delete()
                }
            }.start()
        }
    }

    private val openBackupLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = result.data?.data
        if (result.resultCode == Activity.RESULT_OK && uri != null) {
            Thread {
                try {
                    val input = contentResolver.openInputStream(uri)
                        ?: throw IOException("Cannot open the file")
                    val out = ByteArrayOutputStream()
                    input.use {
                        val buf = ByteArray(16384)
                        while (true) {
                            val n = it.read(buf)
                            if (n == -1) break
                            out.write(buf, 0, n)
                            if (out.size() > MAX_BACKUP_BYTES) throw IOException("File is too large")
                        }
                    }
                    callJs("onBackupOpened", out.toString("UTF-8"), null)
                } catch (e: Exception) {
                    callJs("onBackupOpened", null, e.message ?: "Read failed")
                }
            }.start()
        }
    }

    /** Calls a page function with string (or null) arguments, safely quoted. */
    private fun callJs(fn: String, vararg args: String?) {
        val list = args.joinToString(",") { a ->
            if (a == null) "null"
            else JSONObject.quote(a).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        }
        runOnUiThread { webView.evaluateJavascript("$fn($list)", null) }
    }

    private fun createImageFile(): File? = try {
        val ts  = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val dir = getExternalFilesDir(Environment.DIRECTORY_PICTURES)
        File.createTempFile("PLANT_${ts}_", ".jpg", dir)
    } catch (_: Exception) { null }

    private fun launchCamera() {
        val file = createImageFile() ?: run {
            webView.post { webView.evaluateJavascript("toast('\u274c \u0644\u0627 \u064a\u0645\u0643\u0646 \u0627\u0644\u0648\u0635\u0648\u0644 \u0644\u0644\u0643\u0627\u0645\u064a\u0631\u0627')", null) }
            return
        }
        cameraUri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
        launcher.launch(
            Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, cameraUri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
        )
    }

    private fun launchGallery() {
        launcher.launch(Intent(Intent.ACTION_PICK).apply { type = "image/*" })
    }

    // Chrome-like user agent (remove WebView "wv" flag for Google OAuth)
    private fun cleanUserAgent(ua: String): String =
        ua.replace("; wv)", ")").replace("Version/4.0 ", "")

    private fun openFollowedConnection(urlStr: String, timeoutMs: Int): HttpURLConnection {
        var current = urlStr
        var redirects = 0
        while (redirects < 6) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", "Hadiqati-Android")
            }
            val code = conn.responseCode
            if (code in 301..308 && code != 304) {
                val loc = conn.getHeaderField("Location") ?: break
                conn.disconnect()
                current = URL(URL(current), loc).toString()
                redirects++
                continue
            }
            return conn
        }
        throw Exception("Too many redirects")
    }

    private fun applySystemBars(isDark: Boolean) {
        val bgColor = Color.parseColor(if (isDark) "#0F2038" else "#FFFFFF")
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = bgColor
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.navigationBarColor = bgColor
        }
        val ctrl = WindowInsetsControllerCompat(window, window.decorView)
        ctrl.isAppearanceLightStatusBars = !isDark
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctrl.isAppearanceLightNavigationBars = !isDark
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun openCamera()  = runOnUiThread { launchCamera() }

        @JavascriptInterface
        fun openGallery() = runOnUiThread { launchGallery() }

        @JavascriptInterface
        fun saveBackup(fileName: String, json: String) {
            try {
                pendingBackupFile.writeText(json, Charsets.UTF_8)
            } catch (e: Exception) {
                callJs("onBackupSaved", e.message ?: "Write failed")
                return
            }
            runOnUiThread {
                try {
                    saveBackupLauncher.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/json"
                        putExtra(Intent.EXTRA_TITLE, fileName)
                    })
                } catch (e: Exception) {
                    pendingBackupFile.delete()
                    callJs("onBackupSaved", e.message ?: "No file picker")
                }
            }
        }

        @JavascriptInterface
        fun openBackup() = runOnUiThread {
            try {
                // Any type: many file managers do not label .json files correctly
                openBackupLauncher.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                })
            } catch (e: Exception) {
                callJs("onBackupOpened", null, e.message ?: "No file picker")
            }
        }

        @JavascriptInterface
        fun setPopupSilent(silent: Boolean) { nextPopupSilent = silent }

        @JavascriptInterface
        fun setSystemBars(isDark: Boolean) = runOnUiThread { applySystemBars(isDark) }

        @JavascriptInterface
        fun getAppVersion(): String {
            return try {
                val pi = packageManager.getPackageInfo(packageName, 0)
                val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
                JSONObject()
                    .put("versionCode", vc)
                    .put("versionName", pi.versionName ?: "2.0.0")
                    .toString()
            } catch (_: Exception) {
                """{"versionCode":2,"versionName":"2.0.0"}"""
            }
        }

        @JavascriptInterface
        fun checkForUpdate(url: String) {
            Thread {
                var conn: HttpURLConnection? = null
                try {
                    conn = openFollowedConnection(url, 15000)
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        val err = JSONObject.quote("HTTP $code")
                        runOnUiThread { webView.evaluateJavascript("onUpdateCheckResult(null, $err)", null) }
                        return@Thread
                    }
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val quoted = JSONObject.quote(body)
                    runOnUiThread { webView.evaluateJavascript("onUpdateCheckResult($quoted, null)", null) }
                } catch (e: Exception) {
                    val err = JSONObject.quote(e.message ?: "Network error")
                    runOnUiThread { webView.evaluateJavascript("onUpdateCheckResult(null, $err)", null) }
                } finally {
                    conn?.disconnect()
                }
            }.start()
        }

        @JavascriptInterface
        fun downloadAndInstallUpdate(apkUrl: String) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                runOnUiThread {
                    webView.evaluateJavascript("onUpdateNeedPermission()", null)
                    try {
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                    } catch (_: Exception) {}
                }
                return
            }
            Thread {
                var conn: HttpURLConnection? = null
                try {
                    conn = openFollowedConnection(apkUrl, 30000)
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        val err = JSONObject.quote("HTTP $code")
                        runOnUiThread { webView.evaluateJavascript("onUpdateError($err)", null) }
                        return@Thread
                    }
                    val total = conn.contentLength.toLong()
                    val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: cacheDir
                    if (!dir.exists()) dir.mkdirs()
                    val outFile = File(dir, "hadiqati-update.apk")
                    if (outFile.exists()) outFile.delete()

                    conn.inputStream.use { input ->
                        FileOutputStream(outFile).use { output ->
                            val buf = ByteArray(16384)
                            var downloaded = 0L
                            var lastPct = -1
                            while (true) {
                                val read = input.read(buf)
                                if (read == -1) break
                                output.write(buf, 0, read)
                                downloaded += read
                                if (total > 0) {
                                    val pct = ((downloaded * 100) / total).toInt().coerceIn(0, 100)
                                    if (pct - lastPct >= 4 || pct == 100) {
                                        lastPct = pct
                                        runOnUiThread { webView.evaluateJavascript("onUpdateProgress($pct)", null) }
                                    }
                                }
                            }
                        }
                    }

                    if (!outFile.exists() || outFile.length() < 100_000L) {
                        val err = JSONObject.quote("Downloaded APK is invalid or incomplete")
                        runOnUiThread { webView.evaluateJavascript("onUpdateError($err)", null) }
                        return@Thread
                    }

                    val apkUri = FileProvider.getUriForFile(this@MainActivity, "${packageName}.fileprovider", outFile)
                    runOnUiThread {
                        webView.evaluateJavascript("onUpdateDownloadDone()", null)
                        val installIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(apkUri, "application/vnd.android.package-archive")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(installIntent)
                    }
                } catch (e: Exception) {
                    val err = JSONObject.quote(e.message ?: "Download failed")
                    runOnUiThread { webView.evaluateJavascript("onUpdateError($err)", null) }
                } finally {
                    conn?.disconnect()
                }
            }.start()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        val nightMode = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        applySystemBars(nightMode)

        container = FrameLayout(this)

        webView = WebView(this).apply {
            settings.apply {
                javaScriptEnabled        = true
                domStorageEnabled        = true
                allowFileAccess          = true
                cacheMode                = WebSettings.LOAD_DEFAULT
                mixedContentMode         = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                javaScriptCanOpenWindowsAutomatically = true
                setSupportMultipleWindows(true)
                setGeolocationEnabled(true)
                // Remove WebView identifier so Google OAuth works
                userAgentString = cleanUserAgent(userAgentString)
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val url = request.url.toString()
                    if (url.contains("accounts.google.com") || url.contains("googleapis.com")) {
                        return false
                    }
                    if (url.startsWith("http")) {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        return true
                    }
                    return false
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView,
                    callback: ValueCallback<Array<Uri>>,
                    params: FileChooserParams
                ): Boolean {
                    callback.onReceiveValue(null)
                    return true
                }

                override fun onGeolocationPermissionsShowPrompt(
                    origin: String,
                    callback: GeolocationPermissions.Callback
                ) { callback.invoke(origin, true, false) }

                // Handle Google Sign-In popup
                override fun onCreateWindow(
                    view: WebView, isDialog: Boolean,
                    isUserGesture: Boolean, resultMsg: Message?
                ): Boolean {
                    // Capture + reset the silent flag set from JS before window.open()
                    val isSilent = nextPopupSilent
                    nextPopupSilent = false
                    val popup = WebView(this@MainActivity).apply {
                        // Silent refresh windows must NEVER be visible, even on
                        // Google error pages whose URL no longer contains prompt=none
                        if (isSilent) visibility = View.INVISIBLE
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        // Same clean user agent for popup
                        settings.userAgentString = cleanUserAgent(settings.userAgentString)

                        webViewClient = object : WebViewClient() {
                            override fun onPageStarted(v: WebView, url: String, favicon: android.graphics.Bitmap?) {
                                // Silent token refresh: keep the popup invisible
                                if (url.contains("prompt=none") || url.contains("prompt%3Dnone")) {
                                    v.visibility = View.INVISIBLE
                                }
                            }

                            override fun shouldOverrideUrlLoading(v: WebView, req: WebResourceRequest): Boolean {
                                val u = req.url.toString()
                                // Intercept OAuth redirect
                                if (u.startsWith("https://hadiqati-garden.web.app/callback")) {
                                    // Token is in fragment - but fragment not in URL here
                                    // Load the URL to get the fragment via JS
                                    return false
                                }
                                return false
                            }

                            override fun onPageFinished(v: WebView, url: String) {
                                // Google terminal error page (e.g. invalid_client / access blocked):
                                // never redirects to callback, so close silent popups here
                                if (isSilent && url.contains("accounts.google.com") &&
                                    (url.contains("/oauth/error") || url.contains("authError"))) {
                                    runOnUiThread {
                                        webView.evaluateJavascript("onOAuthError('oauth_error')", null)
                                        container.removeView(v)
                                        v.destroy()
                                    }
                                    return
                                }
                                // Check if we landed on the callback page
                                if (url.startsWith("https://hadiqati-garden.web.app/callback")) {
                                    // Extract token from URL fragment via JS
                                    v.evaluateJavascript(
                                        "(function(){ return window.location.hash; })()"
                                    ) { hash ->
                                        val h = hash.replace("\"", "")
                                        if (h.contains("access_token")) {
                                            val params = h.removePrefix("#").split("&")
                                            var token = ""
                                            var expires = "3600"
                                            for (p in params) {
                                                val kv = p.split("=", limit = 2)
                                                if (kv.size == 2) {
                                                    when (kv[0]) {
                                                        "access_token" -> token = kv[1]
                                                        "expires_in"   -> expires = kv[1]
                                                    }
                                                }
                                            }
                                            if (token.isNotEmpty()) {
                                                runOnUiThread {
                                                    // Persist Google session cookies for silent re-auth
                                                    CookieManager.getInstance().flush()
                                                    // Pass token back to main WebView
                                                    webView.evaluateJavascript(
                                                        "onOAuthToken('$token','$expires')", null
                                                    )
                                                    // Close popup
                                                    container.removeView(v)
                                                    v.destroy()
                                                }
                                            }
                                        } else if (h.contains("error")) {
                                            val err = h.removePrefix("#").split("&")
                                                .firstOrNull { it.startsWith("error=") }
                                                ?.substringAfter("=") ?: "unknown"
                                            runOnUiThread {
                                                webView.evaluateJavascript("onOAuthError('$err')", null)
                                                container.removeView(v)
                                                v.destroy()
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        webChromeClient = object : WebChromeClient() {
                            override fun onCloseWindow(window: WebView) {
                                container.removeView(window)
                                window.destroy()
                            }
                        }
                    }

                    container.addView(popup, FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    ))
                    val transport = resultMsg?.obj as? WebView.WebViewTransport
                    transport?.webView = popup
                    resultMsg?.sendToTarget()
                    // Watchdog: kill stuck silent-auth popups (regardless of visibility)
                    popup.postDelayed({
                        if (popup.parent != null && (isSilent || popup.visibility == View.INVISIBLE)) {
                            container.removeView(popup)
                            popup.destroy()
                            webView.evaluateJavascript("onOAuthError('timeout')", null)
                        }
                    }, 25000)
                    return true
                }

                override fun onCloseWindow(window: WebView) {
                    container.removeView(window)
                    window.destroy()
                }
            }

            addJavascriptInterface(Bridge(), "Android")
            loadUrl("file:///android_asset/index.html")
        }

        container.addView(webView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        setContentView(container)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (container.childCount > 1) {
                    val popup = container.getChildAt(container.childCount - 1)
                    container.removeView(popup)
                    if (popup is WebView) popup.destroy()
                    return
                }
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })
    }
}

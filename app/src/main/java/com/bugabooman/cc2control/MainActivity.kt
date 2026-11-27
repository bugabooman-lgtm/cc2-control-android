package com.bugabooman.cc2control

import android.annotation.SuppressLint
import android.app.Dialog
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.provider.MediaStore
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

class MainActivity : AppCompatActivity() {

    companion object {
        const val ACTION_SETTINGS = "com.bugabooman.cc2control.SETTINGS"
        const val DEFAULT_ADDRESS = "192.168.4.152:8081"
        const val DEFAULT_PORT = "8081"
        private const val KEY_ADDRESS = "address"
        private const val KEY_AWAKE = "keep_awake"
        private const val KEY_FULLSCREEN = "fullscreen"
        private const val KEY_GEAR = "show_gear"
        private const val RETRY_MS = 10_000L

        /**
         * Catches downloads the page makes from blob:/data: links (exports, snapshots)
         * and hands the bytes to Android, since WebView can't save those on its own.
         */
        private const val DOWNLOAD_HOOK_JS = """
(function(){
  if (window.__cc2hook) return; window.__cc2hook = 1;
  function grab(a){
    var h = a.href || '';
    if (!a.hasAttribute('download')) return false;
    if (h.indexOf('blob:') !== 0 && h.indexOf('data:') !== 0) return false;
    var name = a.getAttribute('download') || 'download';
    fetch(h).then(function(r){ return r.blob(); }).then(function(b){
      var fr = new FileReader();
      fr.onload = function(){ CC2Android.save(fr.result, name, b.type || ''); };
      fr.readAsDataURL(b);
    }).catch(function(e){ CC2Android.fail(String(e)); });
    return true;
  }
  var origClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function(){
    if (grab(this)) return;
    return origClick.apply(this, arguments);
  };
  document.addEventListener('click', function(e){
    var t = e.target;
    var a = t && t.closest ? t.closest('a[download]') : null;
    if (a && grab(a)) { e.preventDefault(); e.stopPropagation(); }
  }, true);
})();
"""

        /** "http://1.2.3.4:8081/#x" or "1.2.3.4" -> "1.2.3.4:8081"; null if invalid. */
        fun normalizeAddress(input: String): String? {
            var s = input.trim()
            s = s.removePrefix("http://").removePrefix("https://")
            s = s.substringBefore('/').substringBefore('#').substringBefore('?')
            if (s.isEmpty()) return null
            if (!s.contains(':')) s = "$s:$DEFAULT_PORT"
            return if (Regex("^[A-Za-z0-9.\\-]+:\\d{1,5}$").matches(s)) s else null
        }
    }

    private lateinit var web: WebView
    private lateinit var offline: View
    private lateinit var offlineDetail: TextView
    private lateinit var progress: ProgressBar
    private lateinit var gear: ImageButton

    private val prefs by lazy { getSharedPreferences("cc2", MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var mainFrameFailed = false
    private var popupDialog: Dialog? = null
    private val retryRunnable = Runnable { if (offline.visibility == View.VISIBLE) loadHome() }

    private val address: String
        get() = prefs.getString(KEY_ADDRESS, null) ?: DEFAULT_ADDRESS
    private val host: String
        get() = address.substringBefore(':')
    private val homeUrl: String
        get() = "http://$address/"

    private val filePicker =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val cb = fileCallback ?: return@registerForActivityResult
            fileCallback = null
            val data = result.data
            if (result.resultCode != RESULT_OK || data == null) {
                cb.onReceiveValue(null)
                return@registerForActivityResult
            }
            val uris = mutableListOf<Uri>()
            val clip = data.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
            } else {
                data.data?.let { uris.add(it) }
            }
            cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        val root = findViewById<FrameLayout>(R.id.root)
        web = findViewById(R.id.webview)
        offline = findViewById(R.id.offline)
        offlineDetail = findViewById(R.id.offline_detail)
        progress = findViewById(R.id.progress)
        gear = findViewById(R.id.settings_button)

        // Keep the page clear of the status/nav bars and the keyboard.
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        findViewById<Button>(R.id.retry).setOnClickListener { loadHome() }
        findViewById<Button>(R.id.offline_settings).setOnClickListener { showSettings() }
        gear.setOnClickListener { showSettings() }

        setupWebView()
        applyPrefs()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (offline.visibility != View.VISIBLE && web.canGoBack()) web.goBack()
                else moveTaskToBack(true) // keep the page loaded in the background
            }
        })

        loadHome()
        if (intent?.action == ACTION_SETTINGS) showSettings()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ACTION_SETTINGS) showSettings()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configure(view: WebView) {
        with(view.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true          // the page remembers the LAN code here
            @Suppress("DEPRECATION")
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(true)   // camera pop-out / snapshot use window.open
            javaScriptCanOpenWindowsAutomatically = true
            allowFileAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        view.setBackgroundColor(Color.parseColor("#031622"))
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        view.addJavascriptInterface(DownloadBridge(), "CC2Android")
        view.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            handleDownload(url, userAgent, contentDisposition, mimeType)
        }
    }

    private fun setupWebView() {
        WebView.setWebContentsDebuggingEnabled(true) // inspect from a PC via chrome://inspect
        configure(web)

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(web, DOWNLOAD_HOOK_JS, setOf("*"))
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                return openExternallyIfForeign(request.url)
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                progress.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView, url: String?) {
                progress.visibility = View.GONE
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    view.evaluateJavascript(DOWNLOAD_HOOK_JS, null)
                }
                if (!mainFrameFailed) hideOffline()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    mainFrameFailed = true
                    showOffline(error.description?.toString() ?: "Unknown error")
                }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                // WebView crashed or was killed for memory; rebuild the screen.
                recreate()
                return true
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                // Accept anything: Android has no MIME type for .gcode, so a filtered
                // picker would hide the files we actually want.
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                }
                return try {
                    filePicker.launch(Intent.createChooser(intent, "Choose file"))
                    true
                } catch (e: ActivityNotFoundException) {
                    fileCallback = null
                    toast("No file picker available")
                    false
                }
            }

            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message
            ): Boolean {
                openPopup(resultMsg)
                return true
            }

            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.visibility = if (newProgress < 100) View.VISIBLE else View.GONE
            }
        }
    }

    /** Pages on the printer stay in the app; anything else (GitHub, docs) opens in the browser. */
    private fun openExternallyIfForeign(uri: Uri): Boolean {
        val scheme = uri.scheme ?: return false
        if ((scheme == "http" || scheme == "https") && uri.host == host) return false
        if (scheme == "blob" || scheme == "data" || scheme == "about" || scheme == "javascript") return false
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: ActivityNotFoundException) {
            toast("No app can open $uri")
        }
        return true
    }

    /** Full-screen window for the page's pop-outs (live camera, snapshots). */
    private fun openPopup(resultMsg: Message) {
        popupDialog?.dismiss()
        val popup = WebView(this)
        configure(popup)
        popup.webChromeClient = object : WebChromeClient() {
            override fun onCloseWindow(window: WebView) {
                popupDialog?.dismiss()
            }
        }
        popup.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                return openExternallyIfForeign(request.url)
            }
        }

        val frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        frame.addView(popup, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val close = TextView(this).apply {
            text = "✕"
            textSize = 22f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#99031622"))
            setPadding(36, 18, 36, 18)
        }
        frame.addView(close, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END
        ).apply { setMargins(0, 48, 24, 0) })

        val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.setContentView(frame)
        dialog.setOnDismissListener {
            popup.stopLoading()
            popup.destroy()
            popupDialog = null
        }
        close.setOnClickListener { dialog.dismiss() }
        popupDialog = dialog
        dialog.show()

        val transport = resultMsg.obj as WebView.WebViewTransport
        transport.webView = popup
        resultMsg.sendToTarget()
    }

    private fun handleDownload(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?) {
        when {
            url.startsWith("blob:") -> {
                // Normally caught by the hook first; this is the fallback.
                val js = "fetch('$url').then(r=>r.blob()).then(b=>{const f=new FileReader();" +
                    "f.onload=()=>CC2Android.save(f.result,'download',b.type||'');f.readAsDataURL(b);})" +
                    ".catch(e=>CC2Android.fail(String(e)))"
                web.evaluateJavascript(js, null)
            }
            url.startsWith("data:") -> DownloadBridge().save(url, "download", mimeType ?: "")
            else -> {
                try {
                    val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
                    val req = DownloadManager.Request(Uri.parse(url)).apply {
                        setMimeType(mimeType)
                        CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
                        if (userAgent != null) addRequestHeader("User-Agent", userAgent)
                        setTitle(name)
                        setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "CC2/$name")
                    }
                    (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
                    toast("Downloading $name")
                } catch (e: Exception) {
                    toast("Download failed: ${e.message}")
                }
            }
        }
    }

    /** Saves bytes the page hands over into Downloads/CC2. */
    inner class DownloadBridge {
        @JavascriptInterface
        fun save(dataUrl: String, fileName: String, mimeType: String) {
            try {
                val comma = dataUrl.indexOf(',')
                if (comma < 0) throw IllegalArgumentException("bad data")
                val header = dataUrl.substring(0, comma)
                val payload = dataUrl.substring(comma + 1)
                val bytes = if (header.endsWith(";base64")) Base64.decode(payload, Base64.DEFAULT)
                else Uri.decode(payload).toByteArray()
                val mime = mimeType.ifEmpty {
                    header.removePrefix("data:").substringBefore(';').ifEmpty { "application/octet-stream" }
                }
                val safeName = fileName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifEmpty { "download" }

                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CC2")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("couldn't create file")
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: throw IllegalStateException("couldn't write file")
                runOnUiThread { toast("Saved to Downloads/CC2/$safeName") }
            } catch (e: Exception) {
                runOnUiThread { toast("Save failed: ${e.message}") }
            }
        }

        @JavascriptInterface
        fun fail(message: String) {
            runOnUiThread { toast("Download failed: $message") }
        }
    }

    private fun loadHome() {
        handler.removeCallbacks(retryRunnable)
        mainFrameFailed = false
        web.loadUrl(homeUrl)
    }

    private fun showOffline(detail: String) {
        offlineDetail.text = "$homeUrl\n$detail\n\nRetrying every ${RETRY_MS / 1000} seconds…"
        offline.visibility = View.VISIBLE
        handler.removeCallbacks(retryRunnable)
        handler.postDelayed(retryRunnable, RETRY_MS)
    }

    private fun hideOffline() {
        handler.removeCallbacks(retryRunnable)
        offline.visibility = View.GONE
    }

    private fun applyPrefs() {
        if (prefs.getBoolean(KEY_AWAKE, true)) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (prefs.getBoolean(KEY_FULLSCREEN, false)) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false

        gear.visibility = if (prefs.getBoolean(KEY_GEAR, true)) View.VISIBLE else View.GONE
    }

    private fun showSettings() {
        val v = layoutInflater.inflate(R.layout.dialog_settings, null)
        val addressField = v.findViewById<EditText>(R.id.address)
        val awake = v.findViewById<CheckBox>(R.id.keep_awake)
        val fullscreen = v.findViewById<CheckBox>(R.id.fullscreen)
        val showGear = v.findViewById<CheckBox>(R.id.show_gear)

        val appVersion = packageManager.getPackageInfo(packageName, 0).versionName
        v.findViewById<TextView>(R.id.about).text =
            "CC2 Control $appVersion\nTested with CC2 Community Firmware 4.4.4 · Control Center 1.2.29, 1.2.30"

        addressField.setText(address)
        awake.isChecked = prefs.getBoolean(KEY_AWAKE, true)
        fullscreen.isChecked = prefs.getBoolean(KEY_FULLSCREEN, false)
        showGear.isChecked = prefs.getBoolean(KEY_GEAR, true)

        val dialog = AlertDialog.Builder(this)
            .setTitle("CC2 Control settings")
            .setView(v)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Reload page", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val newAddress = normalizeAddress(addressField.text.toString())
                if (newAddress == null) {
                    addressField.error = "Enter an IP like 192.168.4.152 (port optional)"
                    return@setOnClickListener
                }
                val changed = newAddress != address
                prefs.edit()
                    .putString(KEY_ADDRESS, newAddress)
                    .putBoolean(KEY_AWAKE, awake.isChecked)
                    .putBoolean(KEY_FULLSCREEN, fullscreen.isChecked)
                    .putBoolean(KEY_GEAR, showGear.isChecked)
                    .apply()
                applyPrefs()
                dialog.dismiss()
                if (changed || offline.visibility == View.VISIBLE) loadHome()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                dialog.dismiss()
                if (offline.visibility == View.VISIBLE) loadHome() else web.reload()
            }
        }
        dialog.show()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyPrefs() // re-hide bars after dialogs in full-screen mode
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
    }

    override fun onPause() {
        web.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        popupDialog?.dismiss()
        web.destroy()
        super.onDestroy()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}

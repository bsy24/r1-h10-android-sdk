package com.ringfitness.capture.demo

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var page: WebView
    private lateinit var nearby: NearbyDevices
    private var pending: Pair<String, JSONObject>? = null
    private val prefs by lazy { getSharedPreferences("devices_ui", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        nearby = NearbyDevices(applicationContext)
        val app = applicationContext
        kotlin.concurrent.thread(name = "restore-upload-queue") {
            runCatching { CloudUploads.restore(app) }.onFailure {
                android.util.Log.w("CloudUploads", "Unable to restore upload queue", it)
            }
        }
        val bg = Color.rgb(244, 245, 239)
        window.setDecorFitsSystemWindows(false)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        page = WebView(this)
        page.setBackgroundColor(bg)
        val viewport = FrameLayout(this)
        viewport.setBackgroundColor(bg)
        viewport.addView(page, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        viewport.setOnApplyWindowInsetsListener { v, insets ->
            val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
            v.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            WindowInsets.CONSUMED
        }
        page.settings.javaScriptEnabled = true
        page.settings.allowFileAccess = false
        page.settings.allowContentAccess = false
        page.settings.blockNetworkLoads = true
        page.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
        }
        page.addJavascriptInterface(Controls(), "CaptureApp")
        setContentView(viewport)
        // PhoneWindow needs an installed DecorView before its insets controller can be queried.
        window.insetsController?.setSystemBarsAppearance(
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
        fun asset(name: String) = assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText() }
        val html = asset("capture.html")
            .replace("<link rel=\"stylesheet\" href=\"capture.css\">", "<style>" + asset("capture.css") + "</style>")
            .replace("<script src=\"capture.js\"></script>", "<script>" + asset("capture.js") + "</script>")
        page.loadDataWithBaseURL("https://capture.invalid/", html, "text/html", "UTF-8", null)
    }

    private inner class Controls {
        @JavascriptInterface fun config(): String = JSONObject(prefs.getString("config", "{}") ?: "{}").apply {
            if (!has("ring")) put("ring", this@MainActivity.getString(R.string.ring_address).uppercase())
            if (!has("polar")) put("polar", this@MainActivity.getString(R.string.polar_address).uppercase())
            val share = this@MainActivity.getString(R.string.cloud_share)
            if (share.isNotEmpty()) {
                put("uploadFolder", "cloud.tsinghua.edu.cn/d/$share/")
            }
        }.toString()
        @JavascriptInterface fun save(value: String) {
            val cleaned = runCatching { clean(JSONObject(value)) }.getOrNull() ?: return
            prefs.edit().putString("config", cleaned.toString()).apply()
        }
        @JavascriptInterface fun state(): String = CaptureService.state(applicationContext).toString()
        @JavascriptInterface fun devices(): String = nearby.snapshot().toString()
        @JavascriptInterface fun act(action: String, arguments: String) {
            if (arguments.length > 4096) return
            val at = SystemClock.elapsedRealtimeNanos()
            runOnUiThread {
                try {
                    if (action == "shakeShown" && !hasWindowFocus()) return@runOnUiThread
                    if (pending != null) { notice("请先完成当前权限确认"); return@runOnUiThread }
                    val data = JSONObject(arguments)
                    val permissions = needed(action).toMutableList()
                    val mayScanForRing = action == "probe" || action == "recover" ||
                        (action == "start" && data.optString("mode") != "h10")
                    if (Build.VERSION.SDK_INT >= 31 && mayScanForRing && !prefs.getBoolean("ringScanAsked", false) &&
                        checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED)
                        permissions.add(Manifest.permission.BLUETOOTH_SCAN)
                    if (permissions.isNotEmpty()) {
                        pending = Pair(action, data)
                        requestPermissions(permissions.toTypedArray(), 31)
                    } else dispatch(action, data, at)
                } catch (e: Exception) { notice(e.message ?: "操作失败") }
            }
        }
    }

    private fun clean(data: JSONObject): JSONObject {
        val mode = data.optString("mode")
        require(mode in setOf("both", "ring", "h10")) { "请选择采集设备" }
        val result = JSONObject().put("mode", mode)
        for (key in listOf("ring", "polar")) {
            val mac = data.optString(key).trim().uppercase()
            // An unconfigured build lets the user select one device at a time.
            require(mac.isEmpty() || BluetoothAdapter.checkBluetoothAddress(mac)) { "请检查设备蓝牙地址" }
            result.put(key, mac)
        }
        val ringHz = data.optInt("ringTargetHz", 200)
        require(ringHz == 200 || ringHz == 50 || (mode == "ring" && ringHz == 100)) { "请选择本模式支持的戒指 IMU 采样率" }
        val transport = SessionArchive.ringTransportFor(mode, ringHz, data.optString("ringTransport", "offline"))
        result.put("ringTransport", transport)
        return result.put("ringTargetHz", ringHz)
            .put("sport", data.optString("sport").take(32)).put("participant", data.optString("participant").trim().take(40))
    }

    private fun needed(action: String): List<String> {
        val required = mutableListOf<String>()
        if (action in setOf("start","probe","recover","scan")) {
            if (Build.VERSION.SDK_INT >= 31) {
                required += Manifest.permission.BLUETOOTH_CONNECT
                if (action == "scan") required += Manifest.permission.BLUETOOTH_SCAN
            } else if (action == "scan") required += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (action == "start" && Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("notificationAsked", false)) {
            required += Manifest.permission.POST_NOTIFICATIONS
        }
        return required.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code != 31) return
        val command = pending ?: return
        pending = null
        if (Build.VERSION.SDK_INT >= 33 && Manifest.permission.POST_NOTIFICATIONS in permissions)
            prefs.edit().putBoolean("notificationAsked", true).apply()
        if (Build.VERSION.SDK_INT >= 31 && Manifest.permission.BLUETOOTH_SCAN in permissions)
            prefs.edit().putBoolean("ringScanAsked", true).apply()
        if (needed(command.first).isNotEmpty()) {
            notice(if (command.first == "scan") "未获扫描权限，可手填地址。连接设备需要蓝牙权限。" else "请在应用设置中允许「附近的设备」后重试")
            return
        }
        try { dispatch(command.first, command.second) } catch (e: Exception) { notice(e.message ?: "操作失败") }
    }

    private fun dispatch(action: String, data: JSONObject, at: Long = SystemClock.elapsedRealtimeNanos()) {
        if (action == "scanStop") { nearby.stop(); return }
        if (action == "scan") {
            val kind = data.optString("kind")
            require(kind in setOf("ring", "polar"))
            nearby.begin(kind, data.optString("address"))
            return
        }
        require(action in setOf("start", "stop", "mark", "probe", "export", "exportRaw", "exportDeviceClock", "recover", "delete", "upload", "cancelUpload",
            "shakeShown", "shakeDone", "shakeRetry", "shakeSkip", "shakeAbort"))
        nearby.stop()
        val intent = Intent(this, CaptureService::class.java).setAction("capture." + action)
        when (action) {
            "stop", "shakeShown", "shakeDone", "shakeRetry", "shakeSkip", "shakeAbort" -> {
                intent.putExtra("session", data.optString("session")); intent.putExtra("step", data.optString("step"))
                intent.putExtra("attempt", data.optInt("attempt", -1)); intent.putExtra("uiElapsedNs", at)
            }
            "start", "probe" -> {
                val config = clean(data)
                val mode = config.getString("mode")
                if (action == "probe" || mode != "h10") require(config.getString("ring").isNotEmpty()) { "请先选择 R1 戒指" }
                if (action == "start" && mode != "ring") require(config.getString("polar").isNotEmpty()) { "请先选择 Polar H10" }
                for (key in listOf("mode", "ring", "polar", "sport", "participant", "ringTransport"))
                    intent.putExtra(key, config.getString(key))
                intent.putExtra("ringTargetHz", config.getInt("ringTargetHz"))
                prefs.edit().putString("config", config.toString()).apply()
            }
            "mark" -> {
                val label = data.optString("label")
                require(label in setOf("运动", "休息")) { "无效的阶段标记" }
                intent.putExtra("label", label)
            }
            "export", "exportRaw", "exportDeviceClock", "recover", "delete", "upload", "cancelUpload" -> {
                val id = data.optString("session")
                require(id.isNotBlank() && id.length <= 120 && !id.contains('/') && !id.contains('\\') && id != "." && id != "..")
                intent.putExtra("session", id)
            }
        }
        if (action == "start" || action == "recover") startForegroundService(intent) else startService(intent)
    }

    private fun notice(text: String) {
        page.evaluateJavascript("window.captureNotice(" + JSONObject.quote(text) + ")", null)
    }

    @Deprecated("System back support for Android 11 and later")
    override fun onBackPressed() {
        page.evaluateJavascript("window.captureBack ? window.captureBack() : false") {
            if (it != "true") finish()
        }
    }

    override fun onDestroy() {
        nearby.stop()
        page.removeJavascriptInterface("CaptureApp")
        page.destroy()
        super.onDestroy()
    }
}

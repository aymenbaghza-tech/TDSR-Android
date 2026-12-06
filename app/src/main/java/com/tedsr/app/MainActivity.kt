package com.tedsr.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.drawerlayout.widget.DrawerLayout
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    companion object {
        private const val PREFS = "tdsr_points"
        private const val PROFILES_KEY = "profiles"
        private const val STORAGE_PERMISSION_REQUEST = 4102
        private const val POINTS_PASSWORD = "ay123++123"
    }

    private data class SitePoint(val name: String, val ip: String, val domain: String, val url: String)
    private data class DownloadInfo(val url: String, val userAgent: String?, val contentDisposition: String?, val mimeType: String?)

    private var activePoint: SitePoint? = null
    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingDownload: DownloadInfo? = null

    private var websiteShown = false
    private val vpnReadyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.getBooleanExtra("success", false) == true) {
                val point = activePoint
                if (point != null) {
                    if (websiteShown && ::webView.isInitialized) webView.reload()
                    else showWebsite(point)
                }
            } else {
                websiteShown = false
                Toast.makeText(this@MainActivity, "تعذر تجهيز اتصال DNS المحلي. تحقق من اتصال الهاتف بالشبكة ثم أعد المحاولة.", Toast.LENGTH_LONG).show()
                showPointsScreen()
            }
        }
    }

    private val vpnConsentLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) activePoint?.let { startLocalDns(it) }
        else {
            Toast.makeText(this, "يلزم السماح بالاتصال المحلي حتى يعمل اسم الموقع.", Toast.LENGTH_LONG).show()
            showPointsScreen()
        }
    }

    private val filePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = filePathCallback
        filePathCallback = null
        if (callback != null) {
            val uris = if (result.resultCode == RESULT_OK && result.data != null)
                WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data) else null
            callback.onReceiveValue(uris)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val filter = IntentFilter(LocalDnsVpnService.ACTION_READY)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(vpnReadyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            registerReceiver(vpnReadyReceiver, filter)
        }
        showPointsScreen()
    }

    private fun loadPoints(): MutableList<SitePoint> {
        val raw = getSharedPreferences(PREFS, MODE_PRIVATE).getString(PROFILES_KEY, "[]") ?: "[]"
        val result = mutableListOf<SitePoint>()
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                result.add(SitePoint(item.optString("name"), item.optString("ip"), item.optString("domain"), item.optString("url")))
            }
        } catch (_: Exception) {}
        return result
    }

    private fun savePoints(points: List<SitePoint>) {
        val array = JSONArray()
        points.forEach { p ->
            array.put(JSONObject().apply {
                put("name", p.name); put("ip", p.ip); put("domain", p.domain); put("url", p.url)
            })
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(PROFILES_KEY, array.toString()).apply()
    }

    private fun showPointsScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(20))
            setBackgroundColor(0xFFF4F6FA.toInt())
        }
        root.addView(TextView(this).apply {
            text = "معهدك - مدرس"; textSize = 28f; typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(0xFF243B80.toInt()); gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "اختر نقطة الاتصال للدخول إلى النظام"; textSize = 16f
            setTextColor(0xFF334155.toInt()); gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(20))
        })

        val points = loadPoints()
        if (points.isEmpty()) {
            root.addView(TextView(this).apply {
                text = "لم تتم إضافة أي نقطة بعد. أضف بيانات الخادم والموقع للبدء."
                textSize = 14f; setTextColor(0xFF475569.toInt()); gravity = Gravity.CENTER
                setPadding(dp(8), dp(12), dp(8), dp(18))
            })
        } else {
            points.forEach { point ->
                val button = Button(this).apply {
                    text = point.name
                    isAllCaps = false
                    setOnClickListener { requestLocalConnection(point) }
                    setOnLongClickListener { showPointOptions(point); true }
                }
                root.addView(button, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            }
        }

        root.addView(Button(this).apply {
            text = if (points.isEmpty()) "إعداد نقطة الاتصال الأولى" else "إضافة نقطة اتصال جديدة"
            isAllCaps = false; setOnClickListener { requirePointsPassword { showPointEditor(null) } }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        root.addView(TextView(this).apply {
            text = "عند أول اتصال سيطلب Android الإذن لإنشاء اتصال VPN محلي. لا نتصل بخادم VPN خارجي؛ هذه الخدمة داخل التطبيق لتوجيه اسم الموقع إلى عنوان IP الذي تحدده."
            textSize = 12f; setTextColor(0xFF64748B.toInt()); setPadding(0, dp(18), 0, 0)
        })
        setContentView(ScrollView(this).apply { addView(root) })

        if (points.isEmpty() && !getPreferences(MODE_PRIVATE).getBoolean("first_point_prompted", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("first_point_prompted", true).apply()
            root.post { showPointEditor(null) }
        }
    }

    private fun requirePointsPassword(onAuthorized: () -> Unit) {
        val passwordField = EditText(this).apply {
            hint = "كلمة المرور"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(passwordField)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("التحقق من كلمة المرور")
            .setMessage("أدخل كلمة المرور للسماح بإدارة نقاط الاتصال.")
            .setView(container)
            .setNegativeButton("إلغاء", null)
            .setPositiveButton("متابعة", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (passwordField.text.toString() == POINTS_PASSWORD) {
                    dialog.dismiss()
                    onAuthorized()
                } else {
                    passwordField.error = "كلمة المرور غير صحيحة"
                    passwordField.text?.clear()
                }
            }
        }
        dialog.show()
    }

    private fun showPointOptions(point: SitePoint) {
        requirePointsPassword { showPointOptionsAfterAuthorization(point) }
    }

    private fun showPointOptionsAfterAuthorization(point: SitePoint) {
        AlertDialog.Builder(this).setTitle(point.name)
            .setItems(arrayOf("تعديل النقطة", "حذف النقطة")) { _, which ->
                if (which == 0) showPointEditor(point)
                else AlertDialog.Builder(this).setMessage("هل تريد حذف نقطة ${point.name}؟")
                    .setNegativeButton("إلغاء", null)
                    .setPositiveButton("حذف") { _, _ ->
                        savePoints(loadPoints().filterNot { it.name == point.name && it.domain == point.domain })
                        showPointsScreen()
                    }.show()
            }.setNegativeButton("إغلاق", null).show()
    }

    private fun showPointEditor(existing: SitePoint?) {
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        fun field(hint: String, value: String, inputType: Int = android.text.InputType.TYPE_CLASS_TEXT): EditText {
            val edit = EditText(this).apply { this.hint = hint; setText(value); this.inputType = inputType; textSize = 15f; isSingleLine = true }
            form.addView(edit)
            return edit
        }
        val name = field("اسم النقطة (مثال: المركز الرئيسي)", existing?.name.orEmpty())
        val ip = field("عنوان IP للخادم (مثال: 192.168.1.3)", existing?.ip ?: "192.168.1.3")
        val domain = field("اسم الموقع / النطاق (مثال: tedsr.local)", existing?.domain ?: "tedsr.local")
        val url = field("رابط الموقع (مثال: http://tedsr.local/)", existing?.url ?: "http://tedsr.local/",
            android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI)

        val dialog = AlertDialog.Builder(this).setTitle(if (existing == null) "إضافة نقطة اتصال" else "تعديل نقطة الاتصال")
            .setView(form).setNegativeButton("إلغاء", null).setPositiveButton("حفظ", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val pointName = name.text.toString().trim()
                val serverIp = ip.text.toString().trim()
                val host = domain.text.toString().trim().lowercase().removePrefix("http://").removePrefix("https://").substringBefore("/")
                val siteUrl = url.text.toString().trim()
                val uri = Uri.parse(siteUrl)
                if (pointName.isBlank() || !isValidIpv4(serverIp) || !isValidDomain(host) ||
                    (uri.scheme != "http" && uri.scheme != "https") || uri.host.isNullOrBlank() || !uri.host.equals(host, ignoreCase = true)) {
                    Toast.makeText(this, "تحقق من الاسم وعنوان IP واسم النطاق ورابط الموقع.", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                val updated = loadPoints().filterNot { existing != null && it.name == existing.name && it.domain == existing.domain }.toMutableList()
                updated.add(SitePoint(pointName, serverIp, host, siteUrl))
                savePoints(updated)
                dialog.dismiss()
                showPointsScreen()
            }
        }
        dialog.show()
    }

    private fun isValidIpv4(value: String): Boolean {
        val parts = value.split(".")
        return parts.size == 4 && parts.all { part -> val n = part.toIntOrNull(); n != null && n in 0..255 }
    }

    private fun isValidDomain(value: String): Boolean =
        value.isNotBlank() && !value.contains("://") && !value.contains("/") && !value.contains(" ") &&
            value.split(".").all { it.isNotBlank() && it.length <= 63 }

    private fun requestLocalConnection(point: SitePoint) {
        websiteShown = false
        activePoint = point
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) vpnConsentLauncher.launch(prepareIntent) else startLocalDns(point)
    }

    private fun startLocalDns(point: SitePoint) {
        val intent = Intent(this, LocalDnsVpnService::class.java).apply {
            putExtra(LocalDnsVpnService.EXTRA_DOMAIN, point.domain)
            putExtra(LocalDnsVpnService.EXTRA_IP, point.ip)
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "تعذر تشغيل خدمة الاتصال: ${e.localizedMessage ?: ""}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showWebsite(point: SitePoint) {
        activePoint = point
        websiteShown = true
        buildWebsiteScreen()
        configureWebView()
        // Give Android a short settling interval after the DNS worker confirms readiness.
        webView.postDelayed({ if (websiteShown && !isFinishing) webView.loadUrl(point.url) }, 250)
    }

    private fun buildWebsiteScreen() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFFF4F6FA.toInt()) }
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4)); setBackgroundColor(0xFF243B80.toInt())
        }
        toolbar.addView(TextView(this).apply {
            text = "معهدك - مدرس • ${activePoint?.name.orEmpty()}"; textSize = 16f
            setTextColor(0xFFFFFFFF.toInt()); typeface = android.graphics.Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f); gravity = Gravity.CENTER_VERTICAL
        })
        val drawer = DrawerLayout(this)
        val sideMenu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(24), dp(18), dp(18))
            setBackgroundColor(0xFFFFFFFF.toInt())
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        sideMenu.addView(TextView(this).apply {
            text = "معهدك - مدرس"
            textSize = 22f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(0xFF243B80.toInt())
            setPadding(dp(4), dp(8), dp(4), dp(4))
        })
        sideMenu.addView(TextView(this).apply {
            text = activePoint?.name.orEmpty()
            textSize = 13f
            setTextColor(0xFF64748B.toInt())
            setPadding(dp(4), 0, dp(4), dp(22))
        })
        fun addMenuItem(label: String, action: () -> Unit) {
            val item = Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 15f
                gravity = Gravity.CENTER_VERTICAL or Gravity.RIGHT
                setTextColor(0xFF243B80.toInt())
                setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFFEFF3FA.toInt()))
                setOnClickListener {
                    drawer.closeDrawer(sideMenu)
                    action()
                }
            }
            sideMenu.addView(item, LinearLayout.LayoutParams(-1, dp(52)).apply { bottomMargin = dp(9) })
        }
        addMenuItem("نقاط الاتصال") {
            websiteShown = false
            webView.stopLoading()
            showPointsScreen()
        }
        addMenuItem("تحديث الصفحة") {
            statusText.visibility = View.GONE
            webView.reload()
        }
        addMenuItem("رجوع للصفحة السابقة") {
            if (webView.canGoBack()) webView.goBack()
            else Toast.makeText(this, "لا توجد صفحة سابقة", Toast.LENGTH_SHORT).show()
        }
        addMenuItem("إغلاق التطبيق") { finish() }
        sideMenu.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1f))
        sideMenu.addView(TextView(this).apply {
            text = "بوابة المعهد التعليمية"
            textSize = 11f
            setTextColor(0xFF94A3B8.toInt())
            gravity = Gravity.CENTER
        })

        toolbar.addView(Button(this).apply {
            text = "☰ القائمة"
            isAllCaps = false
            setOnClickListener { drawer.openDrawer(sideMenu) }
        })
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; visibility = View.GONE }
        statusText = TextView(this).apply {
            textSize = 14f; setTextColor(0xFF334155.toInt()); setPadding(dp(14), dp(10), dp(14), dp(10)); visibility = View.GONE
        }
        webView = WebView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
        root.addView(toolbar)
        root.addView(progressBar, LinearLayout.LayoutParams(-1, dp(3)))
        root.addView(statusText)
        root.addView(webView)
        drawer.addView(root, DrawerLayout.LayoutParams(-1, -1))
        drawer.addView(sideMenu, DrawerLayout.LayoutParams(dp(290), -1, Gravity.END))
        setContentView(drawer)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        webView.settings.apply {
            javaScriptEnabled = true; domStorageEnabled = true; databaseEnabled = true
            loadsImagesAutomatically = true; javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false); cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false; allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = "$userAgentString MaahadakTeacher/2.2"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) safeBrowsingEnabled = true
        }
        CookieManager.getInstance().apply { setAcceptCookie(true); setAcceptThirdPartyCookies(webView, true) }

        webView.webViewClient = object : WebViewClient() {
            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                if (url.isNullOrBlank()) return false
                return handleNavigation(Uri.parse(url))
            }
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                return handleNavigation(uri)
            }
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                progressBar.visibility = View.VISIBLE; statusText.visibility = View.GONE
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                progressBar.visibility = View.GONE; CookieManager.getInstance().flush()
            }
            @Suppress("DEPRECATION")
            override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                if (errorCode == WebViewClient.ERROR_HOST_LOOKUP) {
                    showLoadError("تعذر الوصول إلى اسم الموقع. افحص إحصاءات DNS وmDNS أدناه ثم تحقق من اتصال الهاتف بالشبكة.")
                } else showLoadError()
            }
            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request == null || request.isForMainFrame) {
                    if (error?.errorCode == WebViewClient.ERROR_HOST_LOOKUP) {
                        showLoadError("تعذر الوصول إلى اسم الموقع. افحص إحصاءات DNS وmDNS أدناه ثم تحقق من اتصال الهاتف بالشبكة.")
                    } else showLoadError()
                }
            }
            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: android.webkit.WebResourceResponse?) {
                if (request?.isForMainFrame == true && (errorResponse?.statusCode ?: 200) >= 400)
                    showLoadError("استجاب الموقع بخطأ ${errorResponse?.statusCode}. تحقق من تشغيل النظام على الخادم.")
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.progress = newProgress
                progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }
            override fun onShowFileChooser(webView: WebView?, callback: ValueCallback<Array<Uri>>?, fileChooserParams: FileChooserParams?): Boolean {
                filePathCallback?.onReceiveValue(null); filePathCallback = callback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        type = "*/*"; addCategory(Intent.CATEGORY_OPENABLE)
                    }
                    filePicker.launch(intent); true
                } catch (_: Exception) {
                    filePathCallback?.onReceiveValue(null); filePathCallback = null
                    Toast.makeText(this@MainActivity, "تعذر فتح مدير الملفات في الهاتف", Toast.LENGTH_LONG).show(); true
                }
            }
        }
        webView.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            startDownload(DownloadInfo(url, userAgent, contentDisposition, mimeType))
        })
    }

    private fun handleNavigation(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase() ?: return true
        if (scheme == "http" || scheme == "https") {
            val host = uri.host?.lowercase().orEmpty()
            val allowedHost = activePoint?.domain?.lowercase().orEmpty()
            if (allowedHost.isNotBlank() && host == allowedHost) return false
            Toast.makeText(this, "تم منع فتح موقع خارج النطاق المعتمد.", Toast.LENGTH_SHORT).show()
            return true
        }
        openExternal(uri)
        return true
    }

    private fun showLoadError(message: String = "تعذر تحميل الموقع. تحقق من اتصال الهاتف بشبكة الخادم ثم اضغط تحديث.") {
        val dns = getSharedPreferences("dns_diagnostics", MODE_PRIVATE)
        val details = "تشخيص DNS: UDP/53=${dns.getInt("udp53", 0)}، TCP/53=${dns.getInt("tcp53", 0)}، مطابق=${dns.getInt("matched", 0)}، ردود=${dns.getInt("responses", 0)}\\nتشخيص mDNS: UDP/5353=${dns.getInt("mdns_queries", 0)}، مطابق=${dns.getInt("mdns_matched", 0)}، ردود=${dns.getInt("mdns_responses", 0)}، آخر اسم=${dns.getString("last_mdns_query", "لم يصل استعلام mDNS")}\\nآخر استعلام DNS عادي=${dns.getString("last_query", "لم يصل استعلام")}"
        runOnUiThread {
            progressBar.visibility = View.GONE
            statusText.text = "$message\n\n$details"
            statusText.visibility = View.VISIBLE
        }
    }

    private fun startDownload(info: DownloadInfo) {
        pendingDownload = info
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), STORAGE_PERMISSION_REQUEST)
            return
        }
        enqueueDownload(info); pendingDownload = null
    }

    private fun enqueueDownload(info: DownloadInfo) {
        try {
            val fileName = android.webkit.URLUtil.guessFileName(info.url, info.contentDisposition, info.mimeType)
            val request = DownloadManager.Request(Uri.parse(info.url))
                .setMimeType(info.mimeType).setTitle(fileName).setDescription("تنزيل ملف من بوابة TDSR")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            if (!info.userAgent.isNullOrBlank()) request.addRequestHeader("User-Agent", info.userAgent)
            val cookie = CookieManager.getInstance().getCookie(info.url)
            if (!cookie.isNullOrBlank()) request.addRequestHeader("Cookie", cookie)
            (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            Toast.makeText(this, "بدأ تنزيل الملف إلى مجلد التنزيلات", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "تعذر تنزيل الملف: ${e.localizedMessage ?: ""}", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated by Android; retained for compatibility with older devices")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == STORAGE_PERMISSION_REQUEST) {
            val info = pendingDownload; pendingDownload = null
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED && info != null) enqueueDownload(info)
            else Toast.makeText(this, "يلزم السماح بالوصول للتخزين لتنزيل الملف", Toast.LENGTH_LONG).show()
        }
    }

    private fun openExternal(uri: Uri) {
        try { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
        catch (_: Exception) { Toast.makeText(this, "لا يوجد تطبيق لفتح هذا الرابط", Toast.LENGTH_SHORT).show() }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack() else {
            websiteShown = false
            showPointsScreen()
        }
    }

    override fun onResume() {
        super.onResume()
        // Revalidate/restart the local DNS service whenever the user returns to the site.
        if (websiteShown && activePoint != null) {
            activePoint?.let { startLocalDns(it) }
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(vpnReadyReceiver) } catch (_: Exception) {}
        if (isFinishing) {
            try { startService(Intent(this, LocalDnsVpnService::class.java).setAction(LocalDnsVpnService.ACTION_STOP)) } catch (_: Exception) {}
        }
        if (::webView.isInitialized) {
            webView.stopLoading(); webView.webChromeClient = null; webView.webViewClient = WebViewClient()
            (webView.parent as? android.view.ViewGroup)?.removeView(webView); webView.destroy()
        }
        filePathCallback?.onReceiveValue(null); filePathCallback = null
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}

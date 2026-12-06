package com.tedsr.app

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.drawerlayout.widget.DrawerLayout
import org.json.JSONObject
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec

class MainActivity : AppCompatActivity() {
    companion object {
        private const val PREFS = "maahadak_settings"
        private const val URL_KEY = "site_url"
        private const val ADMIN_HASH = "admin_hash"
        private const val ADMIN_SALT = "admin_salt"
        private const val LOGIN_KEY = "encrypted_login"
        private const val KEY_ALIAS = "maahadak_login_key"
        private const val ADMIN_ITERATIONS = 120000
    }

    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar
    private lateinit var drawer: DrawerLayout
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var currentUrl: String = ""
    private var pageLoaded = false

    private val filePicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = fileCallback
        fileCallback = null
        callback?.onReceiveValue(if (result.resultCode == RESULT_OK && result.data != null)
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data) else null)
    }

    private val loginBridge = LoginBridge()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!adminPasswordExists()) showAdminSetup() else openSavedSite()
    }

    private fun prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun adminPasswordExists() = !prefs().getString(ADMIN_HASH, null).isNullOrBlank()

    private fun showAdminSetup() {
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        val first = passwordField("أنشئ كلمة مرور الإدارة")
        val second = passwordField("أعد كتابة كلمة المرور")
        form.addView(first); form.addView(second)
        val dialog = AlertDialog.Builder(this).setTitle("إعداد حماية التطبيق")
            .setMessage("أنشئ كلمة مرور لحماية رابط الموقع وإعدادات الدخول.")
            .setView(form).setCancelable(false).setPositiveButton("حفظ", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val a = first.text.toString()
                if (a.length < 6) { first.error = "كلمة المرور 6 أحرف على الأقل"; return@setOnClickListener }
                if (a != second.text.toString()) { second.error = "كلمتا المرور غير متطابقتين"; return@setOnClickListener }
                saveAdminPassword(a)
                dialog.dismiss()
                showUrlEditor(firstSetup = true)
            }
        }
        dialog.show()
    }

    private fun passwordField(hintText: String) = EditText(this).apply {
        hint = hintText
        isSingleLine = true
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
    }

    private fun saveAdminPassword(password: String) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val spec = PBEKeySpec(password.toCharArray(), salt, ADMIN_ITERATIONS, 256)
        val hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        prefs().edit().putString(ADMIN_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString(ADMIN_HASH, Base64.encodeToString(hash, Base64.NO_WRAP)).apply()
        spec.clearPassword()
    }

    private fun verifyAdminPassword(password: String): Boolean {
        return try {
            val salt = Base64.decode(prefs().getString(ADMIN_SALT, "") ?: "", Base64.NO_WRAP)
            val expected = Base64.decode(prefs().getString(ADMIN_HASH, "") ?: "", Base64.NO_WRAP)
            val spec = PBEKeySpec(password.toCharArray(), salt, ADMIN_ITERATIONS, 256)
            val actual = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            spec.clearPassword()
            java.security.MessageDigest.isEqual(expected, actual)
        } catch (_: Exception) { false }
    }

    private fun requireAdmin(onAuthorized: () -> Unit) {
        val input = passwordField("كلمة مرور الإدارة")
        val dialog = AlertDialog.Builder(this).setTitle("صلاحية الإدارة").setView(input)
            .setNegativeButton("إلغاء", null).setPositiveButton("متابعة", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (verifyAdminPassword(input.text.toString())) { dialog.dismiss(); onAuthorized() }
                else input.error = "كلمة المرور غير صحيحة"
            }
        }
        dialog.show()
    }

    private fun openSavedSite() {
        currentUrl = prefs().getString(URL_KEY, "") ?: ""
        if (currentUrl.isBlank()) showUrlEditor(firstSetup = true) else showWebsite()
    }

    private fun showUrlEditor(firstSetup: Boolean = false) {
        val input = EditText(this).apply {
            hint = "http://tedsr.local/"
            setText(currentUrl)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
        val dialog = AlertDialog.Builder(this).setTitle("رابط موقع المعهد")
            .setMessage("اكتب رابط الموقع كاملاً مرة واحدة، وسيُحفظ على هذا الهاتف.")
            .setView(input).setNegativeButton(if (firstSetup) "إغلاق" else "إلغاء", null)
            .setPositiveButton("حفظ وفتح", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = input.text.toString().trim()
                val uri = Uri.parse(value)
                if ((uri.scheme != "http" && uri.scheme != "https") || uri.host.isNullOrBlank()) {
                    input.error = "أدخل رابطاً صحيحاً يبدأ بـ http:// أو https://"
                    return@setOnClickListener
                }
                currentUrl = value
                prefs().edit().putString(URL_KEY, value).apply()
                dialog.dismiss()
                showWebsite()
            }
        }
        dialog.show()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showWebsite() {
        pageLoaded = false
        drawer = DrawerLayout(this)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFFF4F6FA.toInt()) }
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setBackgroundColor(0xFF243B80.toInt())
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        toolbar.addView(TextView(this).apply {
            text = "معهدك - مدرس"
            textSize = 17f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        })
        val menuButton = android.widget.ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_menu_more)
            contentDescription = "فتح القائمة الجانبية"
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x33FFFFFF), null, null)
            imageTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
            setOnClickListener { drawer.openDrawer(Gravity.END) }
        }
        toolbar.addView(menuButton, LinearLayout.LayoutParams(dp(48), dp(48)))
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = View.GONE
        }
        webView = WebView(this).apply { layoutParams = LinearLayout.LayoutParams(-1, 0, 1f) }
        root.addView(toolbar)
        root.addView(progressBar, LinearLayout.LayoutParams(-1, dp(3)))
        root.addView(webView)
        drawer.addView(root, DrawerLayout.LayoutParams(-1, -1))
        drawer.addView(buildSideMenu(), DrawerLayout.LayoutParams(dp(290), -1, Gravity.END))
        setContentView(drawer)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = "$userAgentString MaahadakTeacher/3.0"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) safeBrowsingEnabled = true
        }
        CookieManager.getInstance().apply { setAcceptCookie(true); setAcceptThirdPartyCookies(webView, true) }
        webView.addJavascriptInterface(loginBridge, "MaahadakAndroid")
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return true
                if (uri.scheme == "http" || uri.scheme == "https") {
                    if (uri.host.equals(Uri.parse(currentUrl).host, true)) return false
                    Toast.makeText(this@MainActivity, "تم منع الانتقال إلى موقع خارجي.", Toast.LENGTH_SHORT).show()
                    return true
                }
                return true
            }
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                pageLoaded = false
                progressBar.visibility = View.VISIBLE
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                pageLoaded = true
                progressBar.visibility = View.GONE
                CookieManager.getInstance().flush()
                installLoginCaptureAndAutofill()
            }
            @Suppress("DEPRECATION")
            override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                if (errorCode != WebViewClient.ERROR_ABORTED) showWebError(description ?: "تعذر تحميل الموقع")
            }
            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: android.webkit.WebResourceError?) {
                if (request?.isForMainFrame == true) showWebError(error?.description?.toString() ?: "تعذر تحميل الموقع")
            }
            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, response: android.webkit.WebResourceResponse?) {
                if (request?.isForMainFrame == true && (response?.statusCode ?: 200) >= 400)
                    showWebError("استجاب الموقع برمز HTTP ${response?.statusCode}")
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, value: Int) {
                progressBar.progress = value
                progressBar.visibility = if (value in 1..99) View.VISIBLE else View.GONE
            }
            override fun onShowFileChooser(view: WebView?, callback: ValueCallback<Array<Uri>>?, params: FileChooserParams?): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    filePicker.launch(params?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        type = "*/*"; addCategory(Intent.CATEGORY_OPENABLE)
                    })
                    true
                } catch (_: Exception) { fileCallback?.onReceiveValue(null); fileCallback = null; false }
            }
        }
        webView.setDownloadListener(DownloadListener { url, _, _, _ ->
            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            catch (_: Exception) { Toast.makeText(this, "تعذر فتح رابط التنزيل", Toast.LENGTH_SHORT).show() }
        })
        webView.loadUrl(currentUrl)
    }

    private fun buildSideMenu(): View {
        val menu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(24), dp(18), dp(18))
            setBackgroundColor(0xFFFFFFFF.toInt())
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        menu.addView(TextView(this).apply {
            text = "معهدك - مدرس"; textSize = 22f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(0xFF243B80.toInt()); setPadding(0, 0, 0, dp(8))
        })
        menu.addView(TextView(this).apply {
            text = "بوابة المعهد التعليمية"; textSize = 12f
            setTextColor(0xFF64748B.toInt()); setPadding(0, 0, 0, dp(22))
        })
        fun item(label: String, action: () -> Unit) {
            menu.addView(Button(this).apply {
                text = label; isAllCaps = false; textSize = 15f
                gravity = Gravity.CENTER_VERTICAL or Gravity.RIGHT
                setTextColor(0xFF243B80.toInt())
                setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFFEFF3FA.toInt()))
                setOnClickListener { drawer.closeDrawer(Gravity.END); action() }
            }, LinearLayout.LayoutParams(-1, dp(50)).apply { bottomMargin = dp(9) })
        }
        item("تحديث الصفحة") { webView.reload() }
        item("رجوع") { if (webView.canGoBack()) webView.goBack() else Toast.makeText(this, "لا توجد صفحة سابقة", Toast.LENGTH_SHORT).show() }
        item("إعداد رابط الموقع") { requireAdmin { showUrlEditor() } }
        item("مسح بيانات تسجيل الدخول") {
            requireAdmin {
                AlertDialog.Builder(this).setMessage("هل تريد مسح اسم المستخدم وكلمة المرور المحفوظين؟")
                    .setNegativeButton("إلغاء", null).setPositiveButton("مسح") { _, _ ->
                        prefs().edit().remove(LOGIN_KEY).apply()
                        Toast.makeText(this, "تم مسح بيانات الدخول المحفوظة", Toast.LENGTH_SHORT).show()
                    }.show()
            }
        }
        item("إغلاق التطبيق") { finish() }
        menu.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1f))
        menu.addView(TextView(this).apply {
            text = "الإصدار 3.0"; textSize = 11f; gravity = Gravity.CENTER
            setTextColor(0xFF94A3B8.toInt())
        })
        return menu
    }

    private fun installLoginCaptureAndAutofill() {
        val capture = """
            (function(){
              if(window.__maahadakCaptureInstalled) return;
              window.__maahadakCaptureInstalled=true;
              document.addEventListener('submit',function(e){
                try {
                  var form=e.target;
                  var pass=form.querySelector('input[type="password"]');
                  if(!pass) return;
                  var inputs=Array.from(form.querySelectorAll('input'));
                  var user=inputs.find(function(x){return x!==pass && /text|email|tel|number/i.test(x.type||'text');});
                  if(user && user.value && pass.value) window.MaahadakAndroid.saveCredentials(user.value,pass.value);
                } catch(err) {}
              },true);
            })();
        """.trimIndent()
        webView.evaluateJavascript(capture, null)
        val saved = decryptLogin() ?: return
        val username = JSONObject.quote(saved.first)
        val password = JSONObject.quote(saved.second)
        val fill = """
            (function(){
              var u=$username, p=$password;
              var pass=document.querySelector('input[type="password"]');
              if(!pass || pass.value) return;
              var form=pass.form || pass.closest('form');
              if(!form) return;
              var fields=Array.from(form.querySelectorAll('input'));
              var user=fields.find(function(x){return x!==pass && /text|email|tel|number/i.test(x.type||'text');});
              if(!user) return;
              user.value=u; pass.value=p;
              user.dispatchEvent(new Event('input',{bubbles:true}));
              user.dispatchEvent(new Event('change',{bubbles:true}));
              pass.dispatchEvent(new Event('input',{bubbles:true}));
              pass.dispatchEvent(new Event('change',{bubbles:true}));
              setTimeout(function(){
                var submit=form.querySelector('button[type="submit"],input[type="submit"]');
                if(submit) submit.click(); else if(form.requestSubmit) form.requestSubmit();
              },350);
            })();
        """.trimIndent()
        webView.postDelayed({ if (pageLoaded) webView.evaluateJavascript(fill, null) }, 400)
    }

    private inner class LoginBridge {
        @JavascriptInterface
        fun saveCredentials(username: String, password: String) {
            if (username.isBlank() || password.isBlank() || username.length > 256 || password.length > 256) return
            runOnUiThread {
                if (encryptLogin(username, password)) {
                    Toast.makeText(this@MainActivity, "تم حفظ بيانات الدخول بأمان لهذا الموقع", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun getLoginKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        if (Build.VERSION.SDK_INT < 23) throw IllegalStateException("يتطلب حفظ كلمات المرور Android 6 أو أحدث")
        val generator = KeyGenerator.getInstance("AES", "AndroidKeyStore")
        val spec = android.security.keystore.KeyGenParameterSpec.Builder(
            KEY_ALIAS, android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun encryptLogin(username: String, password: String): Boolean {
        return try {
            val json = JSONObject().put("username", username).put("password", password).put("site", currentUrl).toString().toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getLoginKey())
            val packed = cipher.iv + cipher.doFinal(json)
            prefs().edit().putString(LOGIN_KEY, Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
            true
        } catch (_: Exception) {
            Toast.makeText(this, "تعذر تشفير بيانات الدخول على هذا الجهاز", Toast.LENGTH_LONG).show()
            false
        }
    }

    private fun decryptLogin(): Pair<String, String>? {
        return try {
            val packed = Base64.decode(prefs().getString(LOGIN_KEY, "") ?: "", Base64.NO_WRAP)
            if (packed.size < 29) return null
            val iv = packed.copyOfRange(0, 12)
            val encrypted = packed.copyOfRange(12, packed.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getLoginKey(), GCMParameterSpec(128, iv))
            val json = JSONObject(String(cipher.doFinal(encrypted), Charsets.UTF_8))
            if (json.optString("site") != currentUrl) return null
            Pair(json.getString("username"), json.getString("password"))
        } catch (_: Exception) { null }
    }

    private fun showWebError(message: String) {
        runOnUiThread {
            progressBar.visibility = View.GONE
            Toast.makeText(this, "$message. تأكد من اتصال الهاتف بشبكة المعهد وأن الموقع يعمل.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack()
        else if (::drawer.isInitialized && drawer.isDrawerOpen(Gravity.END)) drawer.closeDrawer(Gravity.END)
        else super.onBackPressed()
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.removeJavascriptInterface("MaahadakAndroid")
            webView.webChromeClient = null
            webView.webViewClient = WebViewClient()
            (webView.parent as? android.view.ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        fileCallback?.onReceiveValue(null)
        fileCallback = null
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}

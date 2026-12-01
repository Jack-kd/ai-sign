package com.jackkd.signapp.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.LayoutInflater
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import androidx.lifecycle.lifecycleScope
import com.jackkd.signapp.R
import com.jackkd.signapp.data.GithubConfig
import com.jackkd.signapp.data.McloudAccount
import com.jackkd.signapp.data.McloudAccountStore
import com.jackkd.signapp.data.McloudCredentials
import com.jackkd.signapp.data.UploadMcloudAccount
import com.jackkd.signapp.net.GithubApi
import com.jackkd.signapp.net.UploadService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * 中国移动云盘网页登录：内嵌 WebView 加载 yun.139.com 登录页，注入 JS hook 截获登录响应里的
 * token + 手机号，拼成 Basic base64("mobile:手机号:令牌") 整串，自动入库 + 同步云端。
 * 方案源自 TokenCatcher（已真机验证），只是把 POST 回传换成 JavascriptInterface 回调。
 */
class McloudLoginActivity : AppCompatActivity() {

    private lateinit var config: GithubConfig
    private lateinit var store: McloudAccountStore
    private lateinit var webView: WebView
    private lateinit var tvStatus: TextView
    private lateinit var btnCopy: TextView

    @Volatile private var caughtToken = ""
    @Volatile private var caughtPhone = ""
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var captured = false
    private val autoRunnable = object : Runnable {
        override fun run() {
            if (!captured) tryAutoSave()
            if (!captured) handler.postDelayed(this, 2000)
        }
    }

    // 注入页面：hook JSON.parse / fetch / XHR，抓登录响应里的 token 与手机号。
    private val hookJs = """javascript:(function(){
if(window.__mcHook)return;window.__mcHook=1;
var seen={};
function send(o){try{var s=JSON.stringify(o);if(seen[s])return;seen[s]=1;MCBridge.post(s);}catch(e){}}
function isTok(v){return typeof v==='string'&&v.length>16&&(v.indexOf('|')>0||/^Basic\s/.test(v));}
function phone(){try{var i=document.querySelectorAll('input');for(var j=0;j<i.length;j++){var v=i[j].value||'';if(/^1[3-9]\d{9}$/.test(v)){try{localStorage.setItem('__mcPhone',v);}catch(e){}return v;}}}catch(e){}
try{var s=localStorage.getItem('__mcPhone');if(s)return s;var t=localStorage.getItem('simplifyAccount');if(t&&/^1[3-9]\d{9}$/.test(t))return t;}catch(e){}return '';}
function scan(o,d){if(!o||typeof o!=='object'||d>3)return;
try{if(isTok(o.token))send({token:o.token,account:phone()});
else if(isTok(o.authToken))send({token:o.authToken,account:phone()});}catch(e){}
for(var k in o){try{if(o[k]&&typeof o[k]==='object')scan(o[k],d+1);}catch(e){}}}
var P=JSON.parse;JSON.parse=function(t,r){var o=P.call(this,t,r);try{scan(o,0);}catch(e){}return o;};
var F=window.fetch;if(F){window.fetch=function(){try{var a=arguments,b=a[1];if(b&&b.headers){var h=b.headers;
var v=(h.get?h.get('authorization'):h.authorization);if(v&&/^Basic\s/.test(v))send({authorization:v});}}catch(e){}return F.apply(this,a);};}
var X=XMLHttpRequest.prototype.setRequestHeader;
XMLHttpRequest.prototype.setRequestHeader=function(k,v){try{if(/^authorization$/i.test(k)&&/^Basic\s/.test(v))send({authorization:v});}catch(e){}return X.apply(this,arguments);};
setInterval(function(){try{var ls=localStorage.getItem('simplifyAccount');if(ls&&/^1[3-9]\d{9}$/.test(ls))send({account:ls});}catch(e){}},1500);
})()"""

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        config = GithubConfig(this)
        setTheme(themeFor(config.getColorTheme()))
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_web_login)
        title = "中国移动云盘 · 网页登录"
        store = McloudAccountStore(this)

        webView = findViewById(R.id.webView)
        tvStatus = findViewById(R.id.tvWebStatus)
        btnCopy = findViewById(R.id.btnWebCopyStatus)
        findViewById<TextView>(R.id.tvWebTitle).text = "中国移动云盘 · 网页登录"
        findViewById<TextView>(R.id.tvWebHint).text =
            "在下方网页中用手机号 + 短信验证码登录中国移动云盘（yun.139.com）。登录成功后会自动抓取令牌并保存账号；要添加下一个账号请点下方「添加下一个账号」。"

        CookieManager.getInstance().setAcceptCookie(true)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        }
        webView.addJavascriptInterface(object {
            @JavascriptInterface
            fun post(json: String) {
                try {
                    val o = org.json.JSONObject(json)
                    if (o.has("authorization")) {
                        val a = o.getString("authorization")
                        // 完整 Basic 串直接可用；自动保存交给轮询
                        caughtToken = a
                        runOnUiThread {
                            tvStatus.text = "已抓到授权头，正在自动保存…"
                            tryAutoSave()
                        }
                    } else if (o.has("token")) {
                        caughtToken = o.getString("token")
                    }
                    if (o.has("account")) caughtPhone = o.getString("account")
                } catch (e: Exception) { /* 忽略 */ }
            }
        }, "MCBridge")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                tvStatus.text = "加载中：$url"
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                webView.evaluateJavascript(hookJs, null)
                tvStatus.text = "页面已加载：$url\n登录后会自动抓取令牌…"
            }
        }
        webView.loadUrl("https://yun.139.com/w/#/")
        handler.postDelayed(autoRunnable, 2000)

        findViewById<TextView>(R.id.btnGrabCred).setOnClickListener { grabCredential(quiet = false) }
        findViewById<TextView>(R.id.btnSwitchAccount).setOnClickListener { clearLoginAndReload() }
        findViewById<TextView>(R.id.btnManualCred).setOnClickListener { showManualCredDialog() }
        btnCopy.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("mcloud_status", tvStatus.text))
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
        }
    }

    /** 切换账号：清掉云盘网页登录态（Cookie + localStorage），重新打开登录页。 */
    private fun clearLoginAndReload() {
        captured = false
        caughtToken = ""; caughtPhone = ""
        CookieManager.getInstance().removeAllCookie()
        webView.clearCache(true)
        webView.clearFormData()
        webView.evaluateJavascript("javascript:try{localStorage.clear()}catch(e){}", null)
        webView.loadUrl("https://yun.139.com/w/#/")
        tvStatus.text = "已清除网页登录态，请登录下一个云盘账号（登录后自动抓取）。"
        if (!handler.hasCallbacks(autoRunnable)) handler.postDelayed(autoRunnable, 2000)
    }

    /** 自动保存（静默）：仅当已有完整令牌时才尝试，失败不打扰。 */
    private fun tryAutoSave() {
        if (caughtToken.isBlank()) return
        grabCredential(quiet = true)
    }

    /** 手动添加凭证：粘贴 Basic 串，或「手机号:令牌」。 */
    private fun showManualCredDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_manual_auth, null)
        val et = view.findViewById<TextInputEditText>(R.id.etAuthUrl)
        et.hint = "Basic base64(mobile:手机号:令牌) 或 手机号:令牌"
        MaterialAlertDialogBuilder(this)
            .setTitle("手动添加中国移动云盘凭证")
            .setMessage("从插件「模型中转」复制云盘凭证（Basic 开头），或输入 手机号:令牌。")
            .setView(view)
            .setPositiveButton("保存", { _, _ ->
                val raw = et.text?.toString()?.trim() ?: ""
                val creds = parseManualCredential(raw)
                if (creds == null) {
                    tvStatus.text = "凭证格式不对。需要 Basic base64(mobile:手机号:令牌)，或 手机号:令牌。"
                    btnCopy.visibility = TextView.VISIBLE
                    return@setPositiveButton
                }
                captured = true
                tvStatus.text = "✓ 已手动导入云盘凭证，正在保存账号…"
                saveAccount(creds)
            })
            .setNegativeButton("取消", null).show()
    }

    /** 解析手动输入：Basic 串 → 解出手机号；"手机号:令牌" → 拼 Basic。 */
    private fun parseManualCredential(input: String): McloudCredentials? {
        if (input.isBlank()) return null
        var authHeader = input
        var mobile = ""
        if (input.startsWith("Basic ", ignoreCase = true)) {
            authHeader = input
            mobile = try {
                val dec = String(Base64.decode(input.removePrefix("Basic ").trim(), Base64.DEFAULT), Charsets.UTF_8)
                dec.split(":").getOrNull(1)?.takeIf { it.matches(Regex("1[3-9]\\d{9}")) } ?: ""
            } catch (e: Exception) { "" }
        } else {
            // "手机号:令牌" 或 "mobile:手机号:令牌"
            var rest = input
            if (rest.startsWith("mobile:", ignoreCase = true)) rest = rest.removePrefix("mobile:")
            val at = rest.indexOf(':')
            if (at <= 0) return null
            val phone = rest.substring(0, at).trim()
            val token = rest.substring(at + 1).trim()
            if (!phone.matches(Regex("1[3-9]\\d{9}")) || token.isBlank()) return null
            val b64 = Base64.encodeToString("mobile:$phone:$token".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            authHeader = "Basic $b64"
            mobile = phone
        }
        if (mobile.isBlank()) return null
        return McloudCredentials(authHeader = authHeader, mobile = mobile, nickname = "")
    }

    /** 把抓到的 token 拼成 Basic 串并保存；若直接抓到 Basic 串则用它。 */
    private fun grabCredential(quiet: Boolean) {
        var token = caughtToken
        var phone = caughtPhone
        if (token.isBlank()) {
            if (!quiet) { tvStatus.text = "还没抓到令牌。请确认已在下方网页登录云盘，登录后再试。"; btnCopy.visibility = TextView.VISIBLE }
            return
        }
        var authHeader = token
        if (!token.startsWith("Basic ", ignoreCase = true)) {
            if (phone.isBlank()) {
                // 再尝试从 Cookie 里找手机号
                val ck = CookieManager.getInstance().getCookie("https://yun.139.com/") ?: ""
                val m = Regex("(?:ORCHES-I-ACCOUNT-SIMPLIFY|phoneNumber)=(\\d{3})\\*+(\\d{4})|1[3-9]\\d{9}").find(ck)
                phone = m?.value?.takeIf { it.matches(Regex("1[3-9]\\d{9}")) } ?: ""
            }
            if (phone.isBlank()) {
                if (!quiet) { tvStatus.text = "抓到令牌但缺手机号，无法拼 Basic 串。请先在网页里登录完整手机号，再重试。（token 前 12 位：${token.take(12)}）"; btnCopy.visibility = TextView.VISIBLE }
                return
            }
            val raw = "mobile:$phone:$token"
            val b64 = Base64.encodeToString(raw.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            authHeader = "Basic $b64"
        }
        // 从 Basic 串里解手机号作为 uid
        val mobile = try {
            val dec = String(Base64.decode(authHeader.removePrefix("Basic ").trim(), Base64.DEFAULT), Charsets.UTF_8)
            dec.split(":").getOrNull(1)?.takeIf { it.matches(Regex("1[3-9]\\d{9}")) } ?: phone
        } catch (e: Exception) { phone }
        if (mobile.isBlank()) {
            if (!quiet) { tvStatus.text = "无法解析手机号，凭证未保存。请重新登录后再试。"; btnCopy.visibility = TextView.VISIBLE }
            return
        }
        captured = true
        tvStatus.text = "✓ 已自动抓取到登录令牌，正在保存账号…"
        saveAccount(McloudCredentials(authHeader = authHeader, mobile = mobile, nickname = ""))
    }

    private fun saveAccount(creds: McloudCredentials) {
        lifecycleScope.launch {
            val existing = store.findByUid(creds.mobile)
            val acc = McloudAccount(
                id = existing?.id ?: UUID.randomUUID().toString(),
                label = existing?.label ?: "",
                credentials = creds
            )
            val saved = store.addOrUpdate(acc)
            val isNew = existing == null
            tvStatus.text = "${if (isNew) "已添加" else "已更新"} ${saved.label}（${creds.mobile.take(3)}****${creds.mobile.takeLast(2)}）\n正在同步云端…"
            if (config.verified && config.token.isNotBlank()) {
                uploadToCloud()
            } else {
                tvStatus.text = "${tvStatus.text}\n凭证已保存到本地（未授权 GitHub，暂不上传）。"
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(autoRunnable)
        super.onDestroy()
    }

    private fun uploadToCloud() {
        lifecycleScope.launch {
            val err = withContext(Dispatchers.IO) {
                runCatching {
                    val list = store.load().map {
                        UploadMcloudAccount(
                            label = it.label, authorization = it.credentials.authHeader,
                            mobile = it.credentials.mobile, uid = it.credentials.mobile,
                            nickname = it.credentials.nickname
                        )
                    }
                    UploadService(
                        GithubApi(config.username, config.token),
                        config.repoOwner, config.repoName, config.workflowBranch
                    ).uploadMcloudAccounts(list)
                }.getOrNull()
            }
            tvStatus.text = if (err == null) "${tvStatus.text}\n✓ 已自动同步到云端。"
            else "${tvStatus.text}\n✗ 云端同步失败：$err"
        }
    }
}

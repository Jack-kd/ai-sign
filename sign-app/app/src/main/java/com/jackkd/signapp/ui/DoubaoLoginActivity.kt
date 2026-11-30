package com.jackkd.signapp.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.jackkd.signapp.R
import com.jackkd.signapp.data.DoubaoAccount
import com.jackkd.signapp.data.DoubaoAccountStore
import com.jackkd.signapp.data.DoubaoCredentials
import com.jackkd.signapp.data.GithubConfig
import com.jackkd.signapp.data.UploadDoubaoAccount
import com.jackkd.signapp.net.GithubApi
import com.jackkd.signapp.net.UploadService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * 豆包网页登录：内嵌 WebView 打开 doubao.com，用户登录后从 CookieManager 读取完整 Cookie，
 * 检查 8 个必需字段（与插件 parseDoubaoCookie 一致），拼成凭证自动入库 + 同步云端。
 */
class DoubaoLoginActivity : AppCompatActivity() {

    private lateinit var config: GithubConfig
    private lateinit var store: DoubaoAccountStore
    private lateinit var webView: WebView
    private lateinit var tvStatus: TextView
    private lateinit var btnCopy: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var captured = false
    private val autoRunnable = object : Runnable {
        override fun run() {
            if (!captured) tryGrab(quiet = true)
            if (!captured) handler.postDelayed(this, 2000)
        }
    }

    private val requiredCookies = listOf(
        "sessionid", "sessionid_ss", "sid_tt", "sid_guard",
        "uid_tt", "uid_tt_ss", "ttwid", "passport_csrf_token"
    )

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        config = GithubConfig(this)
        setTheme(themeFor(config.getColorTheme()))
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_web_login)
        title = "豆包 · 网页登录"
        store = DoubaoAccountStore(this)

        webView = findViewById(R.id.webView)
        tvStatus = findViewById(R.id.tvWebStatus)
        btnCopy = findViewById(R.id.btnWebCopyStatus)
        findViewById<TextView>(R.id.tvWebTitle).text = "豆包 · 网页登录"
        findViewById<TextView>(R.id.tvWebHint).text =
            "在下方网页中用手机号/扫码登录豆包（doubao.com）。登录成功后会自动抓取 Cookie 并保存账号，无需手动点击；要添加下一个账号请点下方「添加下一个账号」。"

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                tvStatus.text = "加载中：$url"
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                tvStatus.text = "页面已加载：$url\n登录后会自动抓取凭证…"
                if (!captured) tryGrab(quiet = true)
            }
        }
        webView.loadUrl("https://www.doubao.com/")
        handler.postDelayed(autoRunnable, 2000)

        findViewById<TextView>(R.id.btnGrabCred).setOnClickListener { tryGrab(quiet = false) }
        findViewById<TextView>(R.id.btnSwitchAccount).setOnClickListener {
            clearLoginAndReload()
        }
        btnCopy.setOnClickListener {
            val cm2 = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm2.setPrimaryClip(ClipData.newPlainText("doubao_status", tvStatus.text))
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
        }
    }

    /** 切换账号：清掉豆包网页登录态（Cookie + 缓存），重新打开登录页。 */
    private fun clearLoginAndReload() {
        captured = false
        val cm = CookieManager.getInstance()
        cm.removeAllCookie()
        webView.clearCache(true)
        webView.clearFormData()
        webView.loadUrl("https://www.doubao.com/")
        tvStatus.text = "已清除网页登录态，请登录下一个豆包账号（登录后自动抓取）。"
        if (!handler.hasCallbacks(autoRunnable)) handler.postDelayed(autoRunnable, 2000)
    }

    /** 从 CookieManager 读 doubao.com 的完整 Cookie，校验必需字段后保存账号。quiet=true 时不打扰。 */
    private fun tryGrab(quiet: Boolean) {
        val raw = CookieManager.getInstance().getCookie("https://www.doubao.com/") ?: ""
        if (raw.isBlank()) {
            if (!quiet) { tvStatus.text = "未读到 Cookie，请确认已在下方网页登录豆包。"; btnCopy.visibility = TextView.VISIBLE }
            return
        }
        // 按 ';' 拆成 k=v，只保留需要的（按固定顺序，与插件一致）
        val pairs = LinkedHashMap<String, String>()
        for (part in raw.split(";")) {
            val at = part.indexOf('=')
            if (at <= 0) continue
            val k = part.substring(0, at).trim()
            val v = part.substring(at + 1).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) pairs[k] = v
        }
        val missing = requiredCookies.filter { pairs[it].isNullOrBlank() }
        if (missing.isNotEmpty()) {
            if (!quiet) { tvStatus.text = "Cookie 不完整，缺字段：${missing.joinToString(", ")}\n请确认已登录豆包网页版，再重试。"; btnCopy.visibility = TextView.VISIBLE }
            return
        }
        // 固定顺序拼 Cookie 串（必需 + 可选）
        val ordered = ArrayList<String>()
        for (k in requiredCookies) ordered.add("$k=${pairs[k]}")
        for (k in listOf("d_ticket", "s_v_web_id", "odin_tt")) {
            if (!pairs[k].isNullOrBlank()) ordered.add("$k=${pairs[k]}")
        }
        val cookieHeader = ordered.joinToString("; ")
        val uid = pairs["uid_tt"]?.takeIf { it.isNotBlank() }
            ?: pairs["uid_tt_ss"]?.takeIf { it.isNotBlank() }
            ?: ("doubao_" + kotlin.math.abs(cookieHeader.hashCode()))
        captured = true
        tvStatus.text = "✓ 已自动抓取到登录 Cookie，正在保存账号…"
        saveAccount(DoubaoCredentials(cookie = cookieHeader, uid = uid, nickname = ""))
    }

    private fun saveAccount(creds: DoubaoCredentials) {
        lifecycleScope.launch {
            val existing = store.findByUid(creds.uid)
            val acc = DoubaoAccount(
                id = existing?.id ?: UUID.randomUUID().toString(),
                label = existing?.label ?: "",
                credentials = creds
            )
            val saved = store.addOrUpdate(acc)
            val isNew = existing == null
            tvStatus.text = "${if (isNew) "已添加" else "已更新"} ${saved.label}（uid=${creds.uid.take(8)}…）\n正在同步云端…"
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
                        UploadDoubaoAccount(
                            label = it.label, cookie = it.credentials.cookie,
                            uid = it.credentials.uid, nickname = it.credentials.nickname
                        )
                    }
                    UploadService(
                        GithubApi(config.username, config.token),
                        config.repoOwner, config.repoName, config.workflowBranch
                    ).uploadDoubaoAccounts(list)
                }.getOrNull()
            }
            tvStatus.text = if (err == null) "${tvStatus.text}\n✓ 已自动同步到云端。"
            else "${tvStatus.text}\n✗ 云端同步失败：$err"
        }
    }
}

package com.jackkd.signapp.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.jackkd.signapp.R
import com.jackkd.signapp.data.DoubaoAccountStore
import com.jackkd.signapp.data.GithubConfig
import com.jackkd.signapp.data.McloudAccountStore
import com.jackkd.signapp.data.parseSignLogs
import com.jackkd.signapp.net.GithubApi
import com.jackkd.signapp.net.LocalCheckinService
import com.jackkd.signapp.net.UploadService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 豆包 / 中国移动云盘 账号详情页（共用）。
 * intent extra "channel" = "doubao" 或 "mcloud"，据此选布局与凭证字段。
 */
class WebAccountDetailActivity : AppCompatActivity() {

    private var channel = "doubao"
    private var accountId = ""
    private var logsFromLocal = false
    private lateinit var tvLogs: TextView

    // 豆包字段：cookie/uid/nickname；云盘字段：authorization/mobile/nickname
    private data class Field(val key: String, val headerId: Int, val valueId: Int, val iconId: Int, val label: String)
    private lateinit var fields: List<Field>
    private val values = HashMap<String, String>()

    private fun id(name: String): Int = resources.getIdentifier(name, "id", packageName)

    override fun onCreate(savedInstanceState: Bundle?) {
        val cfg = GithubConfig(this)
        setTheme(themeFor(cfg.getColorTheme()))
        super.onCreate(savedInstanceState)
        channel = intent.getStringExtra("channel") ?: "doubao"
        accountId = intent.getStringExtra("account_id") ?: ""
        if (channel == "mcloud") setContentView(R.layout.activity_mcloud_account_detail)
        else setContentView(R.layout.activity_doubao_account_detail)
        title = if (channel == "mcloud") "中国移动云盘 · 账号详情" else "豆包 · 账号详情"

        val p = if (channel == "mcloud") "Mcloud" else "Doubao"
        fields = if (channel == "mcloud") listOf(
            Field("authorization", id("header${p}Access"), id("tv${p}AccessToken"), id("icon${p}Access"), "授权头(Basic)"),
            Field("mobile", id("header${p}Mobile"), id("tv${p}Mobile"), id("icon${p}Mobile"), "手机号"),
            Field("nickname", id("header${p}Nickname"), id("tv${p}Nickname"), id("icon${p}Nickname"), "昵称")
        ) else listOf(
            Field("cookie", id("header${p}Access"), id("tv${p}AccessToken"), id("icon${p}Access"), "Cookie"),
            Field("uid", id("header${p}UserId"), id("tv${p}UserId"), id("icon${p}UserId"), "UID"),
            Field("nickname", id("header${p}Nickname"), id("tv${p}Nickname"), id("icon${p}Nickname"), "昵称")
        )

        when (channel) {
            "mcloud" -> {
                val acc = McloudAccountStore(this).load().find { it.id == accountId }
                if (acc == null) { findViewById<TextView>(id("tv${p}DetailLabel")).text = "账号不存在"; return }
                values["authorization"] = acc.credentials.authHeader
                values["mobile"] = acc.credentials.mobile
                values["nickname"] = acc.credentials.nickname
                findViewById<TextView>(id("tv${p}DetailLabel")).text = acc.label
                setupRename(acc.label) { name ->
                    val st = McloudAccountStore(this); val a = st.load().find { it.id == accountId } ?: return@setupRename
                    st.update(a.copy(label = name))
                    val cfg2 = GithubConfig(this)
                    if (cfg2.verified && cfg2.token.isNotBlank()) lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            val list = st.load().map {
                                com.jackkd.signapp.data.UploadMcloudAccount(it.label, it.credentials.authHeader, it.credentials.mobile, it.credentials.mobile, it.credentials.nickname)
                            }
                            UploadService(GithubApi(cfg2.username, cfg2.token), cfg2.repoOwner, cfg2.repoName, cfg2.workflowBranch).uploadMcloudAccounts(list)
                        }
                    }
                }
            }
            else -> {
                val acc = DoubaoAccountStore(this).load().find { it.id == accountId }
                if (acc == null) { findViewById<TextView>(id("tv${p}DetailLabel")).text = "账号不存在"; return }
                values["cookie"] = acc.credentials.cookie
                values["uid"] = acc.credentials.uid
                values["nickname"] = acc.credentials.nickname
                findViewById<TextView>(id("tv${p}DetailLabel")).text = acc.label
                setupRename(acc.label) { name ->
                    val st = DoubaoAccountStore(this); val a = st.load().find { it.id == accountId } ?: return@setupRename
                    st.update(a.copy(label = name))
                    val cfg2 = GithubConfig(this)
                    if (cfg2.verified && cfg2.token.isNotBlank()) lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            val list = st.load().map {
                                com.jackkd.signapp.data.UploadDoubaoAccount(it.label, it.credentials.cookie, it.credentials.uid, it.credentials.nickname)
                            }
                            UploadService(GithubApi(cfg2.username, cfg2.token), cfg2.repoOwner, cfg2.repoName, cfg2.workflowBranch).uploadDoubaoAccounts(list)
                        }
                    }
                }
            }
        }

        for (f in fields) {
            findViewById<TextView>(f.valueId).text = values[f.key]?.takeIf { it.isNotBlank() } ?: "（空）"
            setupCollapse(f)
        }

        findViewById<TextView>(id("btn${p}CopyJson")).setOnClickListener {
            val jo = com.google.gson.JsonObject()
            for (f in fields) jo.addProperty(f.key, values[f.key] ?: "")
            copyToClipboard("凭证JSON", jo.toString(), "已复制 JSON 凭证")
        }
        findViewById<TextView>(id("btn${p}CopyText")).setOnClickListener {
            val txt = fields.joinToString("\n") { "${it.label}: ${values[it.key] ?: ""}" }
            copyToClipboard("凭证", txt, "已复制文本凭证")
        }

        tvLogs = findViewById(id("tv${p}Logs"))
        val btnSource = findViewById<TextView>(id("btn${p}LogsSource"))
        btnSource.setOnClickListener {
            logsFromLocal = !logsFromLocal
            renderLogs(btnSource)
        }
        renderLogs(btnSource)
    }

    private fun setupCollapse(f: Field) {
        val header = findViewById<View>(f.headerId)
        val content = findViewById<View>(f.valueId)
        val icon = findViewById<TextView>(f.iconId)
        header.setOnClickListener {
            val expanded = content.visibility == View.VISIBLE
            content.visibility = if (expanded) View.GONE else View.VISIBLE
            icon.text = if (expanded) "▸" else "▾"
        }
    }

    private fun setupRename(current: String, onSave: (String) -> Unit) {
        val p = if (channel == "mcloud") "Mcloud" else "Doubao"
        findViewById<TextView>(id("btn${p}RenameIcon")).setOnClickListener {
            val view = LayoutInflater.from(this).inflate(R.layout.dialog_rename, null)
            val input = view.findViewById<TextInputEditText>(R.id.etRenameName)
            input.setText(current); input.setSelection(current.length)
            MaterialAlertDialogBuilder(this).setView(view).setPositiveButton("保存", { _, _ ->
                val name = input.text?.toString()?.trim() ?: ""
                if (name.isBlank()) { Toast.makeText(this, "名称不能为空", Toast.LENGTH_SHORT).show(); return@setPositiveButton }
                findViewById<TextView>(id("tv${p}DetailLabel")).text = name
                onSave(name)
            }).setNegativeButton("取消", null).show()
        }
    }

    private fun renderLogs(btnSource: TextView) {
        val p = if (channel == "mcloud") "Mcloud" else "Doubao"
        val mode = findViewById<TextView>(id("tv${p}LogsMode"))
        val platform = if (channel == "mcloud") "mcloud" else "doubao"
        if (logsFromLocal) {
            btnSource.text = "💻 本地 ›"; mode.text = "local"
            val logs = LocalCheckinService.localLogs(this, platform)
            tvLogs.text = if (logs.isEmpty()) "（暂无本地签到记录）"
            else logs.take(30).joinToString("\n") { "● ${it.result} ${it.detail}" }
        } else {
            btnSource.text = "☁ 云端 ›"; mode.text = "云端"
            lifecycleScope.launch {
                val cfg = GithubConfig(this@WebAccountDetailActivity)
                val raw = if (cfg.verified && cfg.token.isNotBlank()) withContext(Dispatchers.IO) {
                    GithubApi(cfg.username, cfg.token).readRepoFile(cfg.repoOwner, cfg.repoName, cfg.logPath)
                } else null
                val logPlatform = if (channel == "mcloud") "Mcloud" else "Doubao"
                val logs = if (raw != null) parseSignLogs(raw).filter {
                    it.platform.equals(logPlatform, true) && values.values.any { v -> v.isNotBlank() && (it.account == v || it.uid == v) }
                } else emptyList()
                tvLogs.text = if (logs.isEmpty()) "（云端暂无该账号的签到记录）"
                else logs.take(30).joinToString("\n") { "● ${it.result} ${it.detail}" }
            }
        }
    }

    private fun copyToClipboard(label: String, text: String, toast: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, toast, Toast.LENGTH_SHORT).show()
    }
}

package com.jackkd.signapp.net

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * WorkBuddy/CodeBuddy 设备授权登录 + 签到 API 客户端。
 *
 * @param intl true = WorkBuddy 国际版（www.workbuddy.ai），false = 国内版/CodeBuddy（copilot.tencent.com）。
 *             两套授权端点和请求头不同，登录那一刻就得定下来；凭证里的 domain 也随之写入，
 *             云端 workbuddy_accounts.json 靠 domain 区分国内/国际（插件端同理）。
 */
class WorkBuddyApi(private val intl: Boolean = false) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()

    private val json: MediaType = "application/json; charset=utf-8".toMediaType()

    companion object {
        const val AUTH_HOST = "https://copilot.tencent.com"
        const val AUTH_HOST_INTL = "https://www.workbuddy.ai"
        const val DOMAIN_INTL = "www.workbuddy.ai"
        const val DOMAIN_CN = "www.codebuddy.cn"
        const val POLL_INTERVAL_MS = 2500L
        const val POLL_TIMEOUT_MS = 300_000L
    }

    /** 当前授权端点：国际版打 workbuddy.ai，国内版打 copilot.tencent.com。 */
    private val authHost: String get() = if (intl) AUTH_HOST_INTL else AUTH_HOST

    private fun baseHeaders(): Headers {
        val b = Headers.Builder()
            .add("Content-Type", "application/json")
            .add("Accept", "application/json")
            .add("Accept-Encoding", "identity")
        if (intl) {
            // 国际版授权端点要一整套 IDE 客户端头（与插件 PRESETS.workbuddy.oauth 一致）。
            b.add("User-Agent", "WorkBuddy/5.5.2 WorkBuddy AI/5.5.2 CLI/5.5.2")
            b.add("x-domain", DOMAIN_INTL)
            b.add("x-no-authorization", "true")
            b.add("x-no-user-id", "true")
            b.add("x-no-enterprise-id", "true")
            b.add("x-no-department-info", "true")
        } else {
            b.add("User-Agent", "CLI/2.63.2 CodeBuddy/2.63.2")
        }
        return b.build()
    }

    /** 递归查找任意 key 的字符串值（兼容 data 嵌套不同层级） */
    private fun findString(obj: JsonElement?, key: String): String {
        if (obj == null || obj.isJsonNull) return ""
        if (obj.isJsonObject) {
            val o = obj.asJsonObject
            val direct = o.get(key)
            if (direct != null && !direct.isJsonNull && direct.isJsonPrimitive) {
                return direct.asString
            }
            for ((_, v) in o.entrySet()) {
                if (v.isJsonObject || v.isJsonArray) {
                    val found = findString(v, key)
                    if (found.isNotEmpty()) return found
                }
            }
        } else if (obj.isJsonArray) {
            for (el in obj.asJsonArray) {
                val found = findString(el, key)
                if (found.isNotEmpty()) return found
            }
        }
        return ""
    }

    /**
     * 第 1 步：请求授权链接 + state。
     * 响应格式：{"code":0,"data":{"state":"...","authUrl":"..."}}
     * @return Pair(state, authUrl)
     */
    fun requestAuthState(): Pair<String, String> {
        val body = "{}".toRequestBody(json)
        val platform = if (intl) "workbuddy-ai" else "CLI"
        val req = Request.Builder()
            .url("$authHost/v2/plugin/auth/state?platform=$platform")
            .headers(baseHeaders())
            .post(body)
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: ""
            if (resp.code !in 200..299) {
                throw IOException("请求授权链接失败 HTTP ${resp.code}: ${raw.take(200)}")
            }
            if (raw.isBlank()) throw IOException("响应为空（HTTP ${resp.code}）")
            val parsed = try { JsonParser.parseString(raw) } catch (e: Exception) { throw IOException("响应不是合法 JSON: ${raw.take(200)}") }
            val state = findString(parsed, "state")
            val authUrl = findString(parsed, "authUrl")
            if (state.isBlank() || authUrl.isBlank()) {
                throw IOException("授权响应缺少 state 或 authUrl。原始响应：${raw.take(300)}")
            }
            return state to authUrl
        }
    }

    /**
     * 第 3 步：用 state 轮询换取凭证。
     * 注意：源码 a2/b.x() 用 GET 请求 auth/token（不是 POST）。
     * @return null 表示授权未完成（继续轮询）；否则返回完整凭证 JSON
     */
    fun pollToken(state: String): JsonObject? {
        val url = "$authHost/v2/plugin/auth/token?state=" + java.net.URLEncoder.encode(state, "UTF-8")
        // GET 请求，无 body（对齐源码 a2/b.x()：y(str, null, map, "GET")）
        val req = Request.Builder()
            .url(url)
            .headers(baseHeaders())
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code !in 200..299) {
                throw IOException("轮询失败 HTTP ${resp.code}")
            }
            val raw = resp.body?.string() ?: "{}"
            val obj = JsonParser.parseString(raw).asJsonObject
            val code = obj.get("code")?.asLong ?: -1L
            if (code == 11217L) return null
            if (code != 0L) {
                val msg = obj.get("msg")?.asString ?: "登录未完成(code=$code)"
                throw IOException(msg)
            }
            val data = obj.get("data")
            return if (data != null && data.isJsonObject) data.asJsonObject else null
        }
    }

    fun refreshToken(accessToken: String, refreshToken: String, enterpriseId: String = ""): JsonObject {
        val headers = baseHeaders().newBuilder()
            .add("Authorization", "Bearer $accessToken")
            .add("X-Refresh-Token", refreshToken)
            .add("X-Auth-Refresh-Source", "workbuddy")
            .apply { if (enterpriseId.isNotBlank()) add("X-Enterprise-Id", enterpriseId) }
            .build()
        val req = Request.Builder()
            .url("$authHost/v2/plugin/auth/token/refresh")
            .headers(headers)
            .post("{}".toRequestBody(json))
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code !in 200..299) throw IOException("刷新凭证失败 HTTP ${resp.code}")
            return JsonParser.parseString(resp.body?.string() ?: "{}").asJsonObject
        }
    }

    fun dailyCheckin(domain: String, accessToken: String, uid: String, enterpriseId: String = ""): Pair<Int, JsonObject?> {
        val host = if (domain.contains(".workbuddy.ai") || domain.equals("workbuddy.ai")) "https://www.workbuddy.ai" else "https://www.codebuddy.cn"
        val headers = baseHeaders().newBuilder()
            .add("Authorization", "Bearer $accessToken")
            .add("X-Product", "SaaS")
            .apply { if (uid.isNotBlank()) add("X-User-Id", uid) }
            .apply { if (enterpriseId.isNotBlank()) add("X-Enterprise-Id", enterpriseId) }
            .apply { if (domain.isNotBlank()) add("X-Domain", domain) }
            .build()
        val req = Request.Builder()
            .url("$host/v2/billing/meter/daily-checkin")
            .headers(headers)
            .post("{}".toRequestBody(json))
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string()
            val obj = try { JsonParser.parseString(raw ?: "{}").asJsonObject } catch (e: Exception) { null }
            return resp.code to obj
        }
    }

    /** 递归查找任意 key 的数组值（对齐脚本 _deep_find_list，兼容 data 嵌套不同层级） */
    private fun findList(obj: JsonElement?, key: String): List<JsonElement> {
        if (obj == null || obj.isJsonNull) return emptyList()
        if (obj.isJsonObject) {
            val o = obj.asJsonObject
            val direct = o.get(key)
            if (direct != null && direct.isJsonArray) return direct.asJsonArray.toList()
            for ((_, v) in o.entrySet()) {
                if (v.isJsonObject || v.isJsonArray) {
                    val found = findList(v, key)
                    if (found.isNotEmpty()) return found
                }
            }
        } else if (obj.isJsonArray) {
            for (el in obj.asJsonArray) {
                val found = findList(el, key)
                if (found.isNotEmpty()) return found
            }
        }
        return emptyList()
    }

    /**
     * 查询 WorkBuddy/CodeBuddy 账号当前周期剩余额度（对齐脚本 _wb_quota：get-user-resource）。
     * @return 周期剩余合计（CycleCapacityRemain 求和）；失败返回 null
     */
    fun queryQuota(domain: String, accessToken: String, uid: String, enterpriseId: String = ""): Long? {
        if (accessToken.isBlank()) return null
        return try {
            val host = if (domain.contains(".workbuddy.ai") || domain.equals("workbuddy.ai")) "https://www.workbuddy.ai" else "https://www.codebuddy.cn"
            val nowMs = System.currentTimeMillis()
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            val body = JsonObject().apply {
                addProperty("PageNumber", 1)
                addProperty("PageSize", 100)
                addProperty("ProductCode", "p_tcaca")
                add("Status", com.google.gson.JsonArray().apply { add(0); add(3) })
                addProperty("PackageEndTimeRangeBegin", fmt.format(java.util.Date(nowMs)))
                addProperty("PackageEndTimeRangeEnd", fmt.format(java.util.Date(nowMs + 3185136000000L)))
            }.toString()
            val headers = baseHeaders().newBuilder()
                .add("Authorization", "Bearer $accessToken")
                .add("X-Requested-With", "XMLHttpRequest")
                .add("Origin", host)
                .add("Referer", "$host/")
                .add("X-Product", "SaaS")
                .apply { if (uid.isNotBlank()) add("X-User-Id", uid) }
                .apply { if (enterpriseId.isNotBlank()) { add("X-Enterprise-Id", enterpriseId); add("X-Tenant-Id", enterpriseId) } }
                .apply { if (domain.isNotBlank()) add("X-Domain", domain) }
                .build()
            val req = Request.Builder()
                .url("$host/v2/billing/meter/get-user-resource")
                .headers(headers)
                .post(body.toRequestBody(json))
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code !in 200..299) return null
                val root = JsonParser.parseString(resp.body?.string() ?: "{}")
                val accounts = findList(root, "Accounts")
                if (accounts.isEmpty()) return null
                var remain = 0L
                for (a in accounts) {
                    if (!a.isJsonObject) continue
                    val r = a.asJsonObject.get("CycleCapacityRemain")
                    if (r != null && r.isJsonPrimitive) remain += r.asJsonPrimitive.asLong
                }
                remain
            }
        } catch (e: Exception) {
            null
        }
    }
}

package com.jackkd.signapp.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 中国移动云盘（灵犀 / MClaw）私有协议网关 —— 把 OpenAI /chat/completions 请求
 * 翻译成云盘 chat/v2/add 对话，并把私有 SSE 回成 OpenAI chunk。
 *
 * 对齐 dsh-account-models 插件 runMcloudChat（真机验证）：
 *  - 凭证 = Basic base64(mobile:手机号:令牌)，无 access_token 字段
 *  - 模型是账号级配置：每轮先 POST /chat/config 切换（带账号级串行锁），模型不在对话体里
 *  - 对话体无 messages 数组：messages 压成 dialogueInput.dialogue 纯文本，system 走 dialogueInput.prompt
 *  - SSE 正文在 data.flowResult.outContent（全量/增量不定，需归一化取增量）
 *
 * 凭证只进内存，绝不写日志。
 */
object McloudGateway {
    private const val BASE = "https://ai.yun.139.com"
    private const val USER_BASE = "https://user-njs.yun.139.com"
    private const val CHANNEL = "101"
    private const val CLIENT_INFO = "||9|7.18.1|shell|shellVs|visitorId||android 13||||||"
    private const val H5_VERSION = "2.4.2"

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    /** 每个凭证一把串行锁：切模型 + 发对话不能并发（模型是账号级全局状态）。 */
    private val locks = ConcurrentHashMap<String, Any>()
    private fun lockOf(key: String): Any = locks.computeIfAbsent(key) { Any() }

    private val jsonType = "application/json".toMediaType()

    private fun headers(auth: String, apiVersion: String, sse: Boolean): Map<String, String> {
        val h = mutableMapOf(
            "content-type" to "application/json",
            "x-yun-api-version" to apiVersion,
            "x-yun-app-channel" to CHANNEL,
            "x-yun-tid" to UUID.randomUUID().toString(),
            "x-yun-client-info" to CLIENT_INFO,
            "authorization" to auth
        )
        if (sse) h["accept"] = "text/event-stream"
        return h
    }

    private fun post(url: String, auth: String, version: String, body: String, sse: Boolean): okhttp3.Response {
        val rb = Request.Builder().url(url)
        headers(auth, version, sse).forEach { (k, v) -> rb.header(k, v) }
        // 请求体永远是 JSON —— sse 只决定 accept 头（要 SSE 流），不能改 body 的 Content-Type，
        // 否则上游返回 415 Unsupported Media Type（真实凭证实测 [3A]200 / [3B]415）。
        return client.newCall(rb.post(body.toRequestBody(jsonType)).build()).execute()
    }

    /** userId = POST /user/getUser → data.userDomainId */
    private fun fetchUserId(auth: String): String {
        post("$USER_BASE/user/getUser", auth, "v2", "{}", false).use { resp ->
            if (!resp.isSuccessful) return ""
            val txt = resp.body?.string() ?: return ""
            return runCatching { JSONObject(txt).optJSONObject("data")?.optString("userDomainId", "") ?: "" }
                .getOrDefault("")
        }
    }

    /** 切换账号级模型（模型不在对话体里）。失败不致命：上游沿用它当前模型。 */
    private fun switchModel(auth: String, userId: String, model: String, thinking: Boolean) {
        val body = JSONObject()
            .put("userId", userId).put("sourceChannel", CHANNEL).put("modelType", model)
            .put("modelThinkingStatus", thinking).toString()
        post("$BASE/api/outer/assistant/chat/config", auth, "v2", body, false).use { /* 忽略响应 */ }
    }

    private fun localIso(): String {
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.getDefault())
        f.timeZone = TimeZone.getDefault()
        return f.format(Date())
    }

    /** messages → dialogue 纯文本 + system prompt（对齐 mcloudMessagesToDialogue）。 */
    private fun messagesToDialogue(src: JSONObject, strongPrompt: String): Pair<String, String> {
        val msgs = src.optJSONArray("messages")
        val history = mutableListOf<Pair<String, String>>()
        if (msgs != null) for (i in 0 until msgs.length()) {
            val m = msgs.optJSONObject(i) ?: continue
            val role = m.optString("role", "user")
            if (role == "system" || role == "developer") continue
            if (role == "tool") {
                val t = ToolBridge.toolResultAsText(m).trim()
                if (t.isNotEmpty()) history.add("用户" to t)
                continue
            }
            val text = when (val c = m.opt("content")) {
                is String -> c.trim()
                is org.json.JSONArray -> {
                    val sb = StringBuilder()
                    for (j in 0 until c.length()) {
                        val b2 = c.optJSONObject(j) ?: continue
                        if (b2.optString("type") == "text") sb.append(b2.optString("text", ""))
                    }
                    sb.toString().trim()
                }
                else -> ""
            }
            if (text.isEmpty()) continue
            if (ToolBridge.isRuntimeContext(text)) continue
            history.add((if (role == "assistant") "助手" else "用户") to text)
        }
        // 云盘扛不住超长历史：只保留最近 6 条，每条截断，避免触发内容检索分支。
        val recent = history.takeLast(6).map { it.first to it.second.take(1500) }
        val lines = mutableListOf<String>()
        if (recent.size > 1) {
            for (h in recent.take(recent.size - 1)) lines.add("${h.first}：${h.second}")
            lines.add("")
        }
        if (recent.isNotEmpty()) lines.add(recent.last().second)
        var sys = src.optString("system", "").takeIf { it.length < 500 }?.trim() ?: ""
        if (strongPrompt.isNotEmpty()) sys = (if (sys.isEmpty()) "" else sys + "\n\n") + strongPrompt
        return lines.joinToString("\n").take(8000) to sys
    }

    private fun err(msg: String, wantStream: Boolean): String =
        if (wantStream) TraeGateway.errorFrame(msg, "upstream_error")
        else JSONObject().put("error", JSONObject().put("message", msg).put("type", "api_error")).toString()

    private fun chunkFrame(id: String, model: String, text: String, finish: Boolean): String {
        val delta = JSONObject().put("role", "assistant")
        if (text.isNotEmpty()) delta.put("content", text)
        val choice = JSONObject().put("index", 0).put("delta", delta)
            .put("finish_reason", if (finish) "stop" else JSONObject.NULL)
        return "data: " + JSONObject()
            .put("id", id).put("object", "chat.completion.chunk")
            .put("created", System.currentTimeMillis() / 1000).put("model", model)
            .put("choices", org.json.JSONArray().put(choice)).toString() + "\n\n"
    }

    /**
     * 一轮云盘对话。accounts 为 McloudAccount 列表，authOf/labelOf/mobileOf/completeOf 取值。
     * 成功把 OpenAI chunk 帧送进 recvChunk 并返回 true；失败送错误帧返回 false。
     */
    suspend fun chatStream(
        body: String,
        accounts: List<Any>,
        authOf: (Any) -> String,
        uidOf: (Any) -> String,
        labelOf: (Any) -> String,
        completeOf: (Any) -> Boolean,
        preferUid: String?,
        accountOrder: List<String>,
        wantStream: Boolean,
        recvChunk: (String) -> Unit,
        onAttempt: ((String) -> Unit)? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        val src = try { JSONObject(body) } catch (e: Exception) {
            recvChunk(err("请求体不是合法 JSON", wantStream)); return@withContext false
        }
        var model = src.optString("model", "").removePrefix("mcloud/").trim()
        if (model.isEmpty()) model = "auto"
        val thinking = src.optString("reasoning_effort", "medium") != "off"
        val hasTools = ToolBridge.hasTools(src)
        val strongPrompt = if (hasTools) ToolBridge.strongToolPrompt(src) else ""
        var candidates = accounts.filter { completeOf(it) && authOf(it).isNotBlank() }
        val orderIdx = accountOrder.withIndex().associate { (i, u) -> u to i }
        candidates = if (orderIdx.isEmpty()) {
            candidates.sortedBy { if (uidOf(it) == preferUid) 0 else 1 }
        } else {
            candidates.sortedWith { a, b ->
                val pa = if (uidOf(a) == preferUid) -2 else orderIdx[uidOf(a)] ?: (orderIdx.size + 100)
                val pb = if (uidOf(b) == preferUid) -2 else orderIdx[uidOf(b)] ?: (orderIdx.size + 100)
                pa.compareTo(pb)
            }
        }
        if (candidates.isEmpty()) {
            recvChunk(err("没有可用的中国移动云盘账号，请先在应用里登录", wantStream)); return@withContext false
        }
        val (dialogue, prompt) = messagesToDialogue(src, strongPrompt)
        val id = "chatcmpl-" + UUID.randomUUID().toString().take(12)

        for (acc in candidates.take(3)) {
            val auth = authOf(acc)
            onAttempt?.invoke(labelOf(acc))
            val frames = StringBuilder()
            val textAcc = StringBuilder()
            var ok = false
            synchronized(lockOf(auth)) {
                try {
                    val userId = fetchUserId(auth)
                    if (userId.isBlank()) throw IllegalStateException("云盘令牌已过期或换取 userId 失败，请重新抓取 Basic 凭据")
                    try { switchModel(auth, userId, model, thinking) } catch (_: Exception) { /* 不致命 */ }
                    val reqBody = JSONObject()
                        .put("userId", userId).put("sessionId", "").put("applicationType", "chat")
                        .put("applicationId", "").put("sourceChannel", CHANNEL)
                        .put("dialogueInput", JSONObject()
                            .put("dialogue", dialogue).put("prompt", prompt).put("inputTime", localIso())
                            .put("enableModelThinking", thinking)
                            .put("enableAllNetworkSearch", false).put("enableKnowledgeAndNetworkSearch", false)
                            .put("enableRegenerate", false)
                            .put("versionInfo", JSONObject().put("h5Version", H5_VERSION))
                            .put("extInfo", "{}").put("sortInfo", JSONObject()))
                        .toString()
                    post("$BASE/api/outer/assistant/chat/v2/add", auth, "v1", reqBody, true).use { resp ->
                        if (!resp.isSuccessful) throw IllegalStateException("云盘上游 HTTP ${resp.code}")
                        val reader = resp.body?.byteStream()?.bufferedReader() ?: throw IllegalStateException("上游无响应体")
                        var prev = ""
                        reader.useLines { lines ->
                            for (line in lines) {
                                val t = line.trim()
                                if (t.isEmpty() || t.startsWith("event:") || t.startsWith("id:") || t.startsWith(":")) continue
                                val data = if (t.startsWith("data:")) t.removePrefix("data:").trim() else t
                                if (data == "[DONE]") break
                                if (!data.startsWith("{")) continue
                                val o = try { JSONObject(data) } catch (_: Exception) { continue }
                                if (o.optBoolean("success", true) == false) throw IllegalStateException(o.optString("message", "上游错误"))
                                val d = o.optJSONObject("data") ?: continue
                                val fr = d.optJSONObject("flowResult") ?: JSONObject()
                                var out = fr.optString("outContent", "")
                                if (out.isEmpty()) out = d.optString("content", d.optString("text", ""))
                                val delta = when {
                                    out.isEmpty() -> ""
                                    out.startsWith(prev) -> out.removePrefix(prev)
                                    else -> out
                                }
                                prev = out
                                if (delta.isNotEmpty()) {
                                    if (hasTools) textAcc.append(delta)
                                    else frames.append(chunkFrame(id, model, delta, false))
                                }
                                if (fr.optString("finishReason") == "stop" || d.optString("finishReason") == "stop") break
                            }
                        }
                    }
                    ok = true
                    if (hasTools && textAcc.isNotBlank()) {
                        val calls = ToolBridge.parseToolCalls(textAcc.toString())
                        if (calls.isNotEmpty()) {
                            frames.setLength(0)
                            calls.forEachIndexed { idx, c -> frames.append(ToolBridge.toolCallChunk(id, model, idx, c)) }
                            frames.append(ToolBridge.finishToolCallsChunk(id, model))
                        } else {
                            frames.append(chunkFrame(id, model, textAcc.toString(), false))
                        }
                    }
                    Unit
                } catch (e: Exception) {
                    android.util.Log.w("McloudGateway", "转发异常: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
            if (ok) {
                if (wantStream) {
                    recvChunk(frames.toString())
                    recvChunk("data: [DONE]\n\n")
                } else {
                    val chunkList = frames.toString().split("\n\n").filter { it.startsWith("data: ") && it.contains("\"choices\"") }
                    val agg = TraeGateway.aggregateChunks(chunkList, model)
                    if (agg != null) { recvChunk(agg.toString()); return@withContext true }
                }
                return@withContext true
            }
        }
        recvChunk(err("云盘所有账号都失败了，请检查账号状态或重新抓取凭据", wantStream))
        return@withContext false
    }
}

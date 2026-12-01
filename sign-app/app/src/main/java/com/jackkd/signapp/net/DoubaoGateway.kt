package com.jackkd.signapp.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 豆包（Doubao）私有 /chat/completion 协议网关 —— 把 OpenAI /chat/completions
 * 请求翻译成豆包网页版私有协议，并把多事件 SSE 回成 OpenAI chunk。
 *
 * 对齐 dsh-account-models 插件 runDoubaoChat（2026-11-28 真实 Cookie 实测通）：
 *  - 凭证 = 完整浏览器 Cookie（8 个必需字段），无 access_token
 *  - 设备号从 sessionid SHA-256 确定性派生（与云端签到脚本 _seeded_digits 逐位一致）
 *  - 请求体 40+ 字段照搬 doubao2api build_body；对话无独立接口，走 /chat/completion?query
 *  - SSE 是多事件名（STREAM_MSG_NOTIFY / CHUNK_DELTA / STREAM_CHUNK / SSE_REPLY_END …），正文在 content_block
 *  - 不需要 a_bogus 签名（那是签到领积分那套风控，对话链路仅 Cookie 鉴权）
 *
 * 凭证只进内存，绝不写日志。
 */
object DoubaoGateway {
    private const val PC_VERSION = "2.38.8"
    private const val CHROMIUM = "147.0.7727.149"
    private const val RUNTIME = "3.41.2"
    private const val AID = "582478"
    private const val BOT_ID = "7338286299411103781"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/$CHROMIUM Safari/537.36 SamanthaDoubao/$PC_VERSION"
    private const val BASE = "https://www.doubao.com"

    private val requiredCookies = listOf(
        "sessionid", "sessionid_ss", "sid_tt", "sid_guard",
        "uid_tt", "uid_tt_ss", "ttwid", "passport_csrf_token"
    )
    private val optionalCookies = listOf("d_ticket", "s_v_web_id", "odin_tt")

    /** 友好名 ↔ model_item_key（对齐插件 DOUBAO_FRIENDLY）。 */
    private val modelKeys = mapOf(
        "auto" to "9", "doubao-2.1-lite" to "seed-lite-7b", "doubao-fast" to "0",
        "doubao-expert" to "3", "doubao-2.1-pro" to "5",
        "deepseek-v4-flash" to "person-deepseek-v4-1-flash-261017",
        "glm-5.4" to "person-glm-5-4", "qwen4-max" to "person-qwen4-max",
        "kimi-k3.1-pro" to "person-kimi-k3-1-pro-261111",
        "kimi-k3.1-pro-fast" to "person-kimi-k3-1-pro-highspeed-261111",
        "kimi-k3" to "person-kimi-k3-261111", "glm-5.3" to "person-glm-5-3-261111",
        "glm-5.3-flash" to "person-glm-5-3-flash-261111",
        "deepseek-v4-pro" to "person-deepseek-v4-pro-ga-260813",
        "qwen3.8-max" to "person-qwen3-8-max", "qwen3.8-flash" to "person-qwen3-8-flash",
        "mimo-v2.6-pro" to "person-mimo-v2-6-pro", "mimo-v2.6-flash" to "person-mimo-v2-6-flash",
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS).build()
    private val jsonType = "application/json".toMediaType()

    private data class ParsedCookie(val cookieHeader: String, val deviceId: String, val webId: String, val uid: String)

    /** SHA-256(`salt:seed` + 4 字节大端 counter) 逐字节 %10 取 count 位（与云端签到脚本一致）。 */
    private fun seededDigits(salt: String, seed: String, count: Int): String {
        val md = MessageDigest.getInstance("SHA-256")
        val prefix = "$salt:$seed".toByteArray(Charsets.UTF_8)
        val out = StringBuilder()
        var counter = 0
        while (out.length < count) {
            md.update(prefix)
            md.update(byteArrayOf(
                ((counter ushr 24) and 0xff).toByte(), ((counter ushr 16) and 0xff).toByte(),
                ((counter ushr 8) and 0xff).toByte(), (counter and 0xff).toByte()
            ))
            for (b in md.digest()) {
                out.append((b.toInt() and 0xff) % 10)
                if (out.length >= count) break
            }
            counter++
        }
        return out.toString()
    }

    private fun parseCookie(raw: String): ParsedCookie? {
        val pairs = LinkedHashMap<String, String>()
        for (part in raw.split(";")) {
            val at = part.indexOf('=')
            if (at <= 0) continue
            val k = part.substring(0, at).trim(); val v = part.substring(at + 1).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) pairs[k] = v
        }
        if (requiredCookies.any { pairs[it].isNullOrBlank() }) return null
        val ordered = ArrayList<String>()
        for (k in requiredCookies) ordered.add("$k=${pairs[k]}")
        for (k in optionalCookies) if (!pairs[k].isNullOrBlank()) ordered.add("$k=${pairs[k]}")
        val seed = pairs["sessionid"] ?: pairs["sid_tt"] ?: "doubao"
        return ParsedCookie(
            ordered.joinToString("; "), seededDigits("dbdev", seed, 19),
            seededDigits("dbweb", seed, 19),
            pairs["uid_tt"] ?: pairs["uid_tt_ss"] ?: pairs["sessionid"] ?: ""
        )
    }

    private fun buildQuery(pc: ParsedCookie): String {
        val pairs = listOf(
            "aid" to AID, "real_aid" to AID, "channel" to "win",
            "chromium_version" to CHROMIUM, "client_platform" to "pc_client",
            "device_id" to pc.deviceId, "device_platform" to "web", "doubao_device_platform" to "desktop",
            "doubao_pc_version" to PC_VERSION, "fp" to "verify_${pc.deviceId}",
            "language" to "zh", "pc_version" to PC_VERSION, "pkg_type" to "release_version",
            "region" to "CN", "runtime" to "web", "runtime_version" to RUNTIME,
            "samantha_web" to "1", "sys_region" to "CN", "tea_uuid" to pc.deviceId,
            "tz_name" to "Asia/Shanghai", "use-olympus-account" to "1", "version_code" to "20800",
            "web_id" to pc.webId, "web_platform" to "desktop", "web_tab_id" to UUID.randomUUID().toString()
        )
        return pairs.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
    }

    private fun messagesToPrompt(src: JSONObject, strongPrompt: String): String {
        val msgs = src.optJSONArray("messages") ?: return strongPrompt
        val systemParts = ArrayList<String>()
        if (strongPrompt.isNotEmpty()) systemParts.add(strongPrompt)
        val dialogue = ArrayList<Pair<String, String>>()
        for (i in 0 until msgs.length()) {
            val m = msgs.optJSONObject(i) ?: continue
            val role = m.optString("role", "user")
            if (role == "tool") {
                val t = ToolBridge.toolResultAsText(m).trim()
                if (t.isNotEmpty()) dialogue.add("用户" to t)
                continue
            }
            if (role == "system" || role == "developer") continue
            val text = when (val c = m.opt("content")) {
                is String -> c.trim()
                is JSONArray -> {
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
            dialogue.add((if (role == "assistant") "助手" else "用户") to text)
        }
        // 当前问题 = 最后一条「非工具结果」的用户消息
        var lastUser = -1
        for (i in dialogue.indices.reversed()) {
            if (dialogue[i].first != "用户") continue
            if (ToolBridge.isToolResultText(dialogue[i].second)) continue
            lastUser = i; break
        }
        if (dialogue.isEmpty() || lastUser < 0) {
            val only = dialogue.lastOrNull()?.second ?: ""
            return systemParts.joinToString("\n") + if (only.isEmpty()) "" else "\n用户：${only.take(2000)}"
        }
        val lines = ArrayList<String>()
        if (systemParts.isNotEmpty()) lines.add("系统：${systemParts.joinToString("\n")}")
        val recent = dialogue.take(lastUser).takeLast(4)
        for (h in recent) lines.add("${h.first}：${h.second.take(800)}")
        lines.add("用户：${dialogue[lastUser].second}")
        return lines.joinToString("\n")
    }

    private fun specOf(model: String): Triple<String, Boolean, String> {
        val key = modelKeys[model] ?: modelKeys.entries.firstOrNull { it.value == model }?.key ?: model
        val work = key != "0" && key != "3"
        return Triple(key, work, if (work) "3" else "1")
    }

    private fun buildBody(text: String, spec: Triple<String, Boolean, String>, deviceId: String, effort: String): String {
        val (key, work, modeId) = spec
        val nowMs = System.currentTimeMillis()
        val messageId = UUID.randomUUID().toString()
        val block = JSONObject()
            .put("block_type", 10000)
            .put("content", JSONObject()
                .put("text_block", JSONObject().put("text", text).put("icon_url", "").put("icon_url_dark", "").put("summary", ""))
                .put("pc_event_block", ""))
            .put("block_id", UUID.randomUUID().toString()).put("parent_id", "")
            .put("meta_info", JSONArray()).put("append_fields", JSONArray())
        val deepThink = if (work) 10001 else 0
        val taskParam = JSONObject()
            .put("runtime_type", 2).put("sandbox_auth_type", 1).put("device_name", "")
            .put("folder_name", "").put("local_app_id", AID).put("local_device_id", deviceId).put("workspace", "")
        val initExt = JSONObject()
            .put("model_item_key", key).put("reasoning_effort", effort).put("mode_id", modeId)
            .put("agent_task_param", taskParam.toString())
        val option = JSONObject()
            .put("create_time_ms", nowMs).put("answer_with_suggest", false)
            .put("agent_mode", if (work) 1 else 2).put("need_deep_think", deepThink)
            .put("unique_key", UUID.randomUUID().toString()).put("start_seq", 0)
            .put("need_create_conversation", true)
            .put("conversation_init_option", JSONObject().put("need_ack_conversation", true))
            .put("sse_recv_event_options", JSONObject().put("support_chunk_delta", true))
            .put("support_lazy_fetch_stream", true).put("is_old_user", true).put("message_storage_type", 0)
            .put("conversation_mode", if (work) 2 else 1).put("conversation_init_ext", initExt)
            .put("model_config", JSONObject().put("model_item_key", key)
                .put("model_extra_params", JSONObject()
                    .put("memory_profile", if (work) "300k_230" else "")
                    .put("total_window_size", if (work) "300000" else ""))
                .put("reasoning_effort", effort.toIntOrNull() ?: 0))
            .put("aggregate_params", JSONObject()
                .put("mention_skill_list", "[]").put("mention_plugin_list", "[]").put("mention_ext", "[{}]")
                .put("conversation_mode", if (work) "2" else "1").put("mode_id", modeId)
                .put("model_item_key", key).put("agent_mode", if (work) "1" else "2")
                .put("reasoning_effort", effort).put("provider_id", ""))
        if (work) {
            val clientOpt = JSONObject().put("enable_sandbox", false).put("os", "Windows")
                .put("shared_folder_path", JSONArray())
                .put("agent_workspace", JSONObject().put("agent_workspace", "").put("local_skill_paths", JSONArray()))
                .put("client_env_id", UUID.randomUUID().toString())
                .put("sandbox_id", "sandbox-${UUID.randomUUID()}").put("sandbox_auth_type", 1)
            val gt = JSONObject().put("action", 0)
                .put("thread_local_message_id", JSONArray().put(messageId)).put("client_option", clientOpt)
                .put("runtime_type", 2).put("agent_task_param", taskParam)
                .put("agent_task_param_change", JSONObject().put("runtime_changed", false)
                    .put("device_changed", false).put("sandbox_auth_type_changed", false))
                .put("need_modify_conversation", false)
                .put("task_input_json", JSONObject().put("agents_md", JSONObject().put("files", JSONArray()).put("state", 2))
                    .put("schema_version", 1).put("home_dir", "").put("project_context", JSONObject())
                    .put("localConnectors", JSONArray()).toString())
            option.put("general_task_param", gt)
            option.put("ext", JSONObject().put("general_task_param", gt.toString())
                .put("use_deep_think", deepThink.toString()).put("agent_mode", if (work) "1" else "2")
                .put("is_finish", "1").put("conversation_init_option", "{\"need_ack_conversation\":true}")
                .put("commerce_credit_config_enable", "0"))
        }
        val body = JSONObject()
            .put("client_meta", JSONObject()
                .put("local_conversation_id", "local_" + nowMs * 1000).put("conversation_id", "")
                .put("bot_id", BOT_ID).put("last_section_id", "").put("last_message_index", JSONObject.NULL)
                .put("local_permissions", JSONArray()
                    .put(JSONObject().put("permission_name", "ACCESS_COARSE_LOCATION").put("status", 1))
                    .put(JSONObject().put("permission_name", "ACCESS_FINE_LOCATION").put("status", 1))
                    .put(JSONObject().put("permission_name", "ACCESS_BACKGROUND_LOCATION").put("status", 1))))
            .put("messages", JSONArray().put(JSONObject()
                .put("local_message_id", messageId).put("content_block", JSONArray().put(block)).put("message_status", 0)))
            .put("option", option).put("user_context", JSONArray())
        if (!option.has("ext")) body.put("ext", JSONObject().put("use_deep_think", deepThink.toString()).put("is_finish", "1"))
        return body.toString()
    }

    private fun err(msg: String, wantStream: Boolean): String =
        if (wantStream) TraeGateway.errorFrame(msg, "upstream_error")
        else JSONObject().put("error", JSONObject().put("message", msg).put("type", "api_error")).toString()

    private fun chunkFrame(id: String, model: String, text: String, finish: Boolean): String {
        val delta = JSONObject().put("role", "assistant")
        if (text.isNotEmpty()) delta.put("content", text)
        val choice = JSONObject().put("index", 0).put("delta", delta)
            .put("finish_reason", if (finish) "stop" else JSONObject.NULL)
        return "data: " + JSONObject().put("id", id).put("object", "chat.completion.chunk")
            .put("created", System.currentTimeMillis() / 1000).put("model", model)
            .put("choices", JSONArray().put(choice)).toString() + "\n\n"
    }

    private fun textFromBlocks(blocks: JSONArray?): List<String> {
        val out = ArrayList<String>()
        if (blocks == null) return out
        for (i in 0 until blocks.length()) {
            val b = blocks.optJSONObject(i) ?: continue
            val t = b.optJSONObject("text_block")?.optString("text", "")
                ?.takeIf { it.isNotEmpty() }
                ?: b.optJSONObject("content")?.optJSONObject("text_block")?.optString("text", "")?.takeIf { it.isNotEmpty() }
                ?: b.optString("text", "")
            if (t.isNotEmpty()) out.add(t)
        }
        return out
    }

    private fun emitEvent(event: String, data: JSONObject, model: String, id: String, frames: StringBuilder,
                          hasTools: Boolean, textAcc: StringBuilder): Boolean {
        var stopped = false
        // 工具模式：文本先累积到 textAcc，结束后统一解析工具标记，避免 JSON 被切成多块。
        fun emitText(piece: String) {
            if (piece.isEmpty()) return
            if (hasTools) textAcc.append(piece)
            else frames.append(chunkFrame(id, model, piece, false))
        }
        when (event) {
            "SSE_HEARTBEAT", "STREAM_TIMEOUT_CONTROL", "SSE_ACK" -> { /* 忽略 */ }
            "STREAM_MSG_NOTIFY" -> {
                val c = data.optJSONObject("content") ?: JSONObject()
                for (piece in textFromBlocks(c.optJSONArray("content_block"))) emitText(piece)
            }
            "CHUNK_DELTA" -> {
                val t = data.optString("text", "")
                emitText(t)
            }
            "STREAM_CHUNK" -> {
                val ops = data.optJSONArray("patch_op") ?: JSONArray()
                for (i in 0 until ops.length()) {
                    val op = ops.optJSONObject(i) ?: continue
                    val target = op.optInt("patch_object", -1)
                    val value = op.optJSONObject("patch_value") ?: JSONObject()
                    if (target == 1) {
                        for (piece in textFromBlocks(value.optJSONArray("content_block"))) emitText(piece)
                    } else if (target == 50) {
                        val ext = value.optJSONObject("ext") ?: JSONObject()
                        if (ext.optString("is_finish") == "1" || ext.optInt("is_finish") == 1) stopped = true
                    }
                }
            }
            "SSE_REPLY_END" -> { if (data.optInt("end_type") == 3) stopped = true }
            "STREAM_ERROR", "gateway-error" -> {
                val code = data.optInt("error_code", data.optInt("code", 0))
                val msg = data.optString("error_msg", data.optString("message", "豆包流错误"))
                throw IllegalStateException("豆包流错误 $code: $msg")
            }
        }
        return stopped
    }

    /** 一轮豆包对话。authOf 返回完整 Cookie 串。 */
    suspend fun chatStream(
        body: String, accounts: List<Any>, authOf: (Any) -> String, uidOf: (Any) -> String,
        labelOf: (Any) -> String, completeOf: (Any) -> Boolean, preferUid: String?,
        accountOrder: List<String>, wantStream: Boolean, recvChunk: (String) -> Unit,
        onAttempt: ((String) -> Unit)? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        val src = try { JSONObject(body) } catch (e: Exception) {
            recvChunk(err("请求体不是合法 JSON", wantStream)); return@withContext false
        }
        var model = src.optString("model", "").removePrefix("doubao/").trim().ifEmpty { "auto" }
        val hasTools = ToolBridge.hasTools(src)
        val strongPrompt = if (hasTools) ToolBridge.strongToolPrompt(src) else ""
        // 工具模式强制极速（关闭深度思考），避免长 prompt 导致 >1min 无响应。
        val effort = if (hasTools) "0" else src.optString("reasoning_effort", "3").ifEmpty { "3" }
        val prompt = messagesToPrompt(src, strongPrompt)
        if (prompt.isEmpty()) { recvChunk(err("没有可发送的消息", wantStream)); return@withContext false }
        var candidates = accounts.filter { completeOf(it) && authOf(it).isNotBlank() }
        val orderIdx = accountOrder.withIndex().associate { (i, u) -> u to i }
        candidates = if (orderIdx.isEmpty()) candidates.sortedBy { if (uidOf(it) == preferUid) 0 else 1 }
        else candidates.sortedWith { a, b ->
            val pa = if (uidOf(a) == preferUid) -2 else orderIdx[uidOf(a)] ?: (orderIdx.size + 100)
            val pb = if (uidOf(b) == preferUid) -2 else orderIdx[uidOf(b)] ?: (orderIdx.size + 100)
            pa.compareTo(pb)
        }
        if (candidates.isEmpty()) { recvChunk(err("没有可用的豆包账号，请先在应用里登录", wantStream)); return@withContext false }
        var spec = specOf(model)
        // 工具模式强制普通对话模式（work=false）：work 模式触发豆包 agent 沙箱，实测 >1min 无响应。
        if (hasTools) spec = Triple(spec.first, false, "1")
        val id = "chatcmpl-" + UUID.randomUUID().toString().take(12)

        for (acc in candidates.take(3)) {
            onAttempt?.invoke(labelOf(acc))
            val pc = parseCookie(authOf(acc))
            if (pc == null) continue
            val frames = StringBuilder()
            val textAcc = StringBuilder()
            var ok = false
            try {
                val reqBody = buildBody(prompt, spec, pc.deviceId, effort)
                val rb = Request.Builder().url("$BASE/chat/completion?${buildQuery(pc)}")
                mapOf(
                    "content-type" to "application/json", "agw-js-conv" to "str", "user-agent" to UA,
                    "accept" to "*/*", "accept-encoding" to "identity", "accept-language" to "zh-CN,zh;q=0.9",
                    "origin" to BASE, "referer" to "$BASE/", "cookie" to pc.cookieHeader, "priority" to "u=1, i"
                ).forEach { (k, v) -> rb.header(k, v) }
                client.newCall(rb.post(reqBody.toRequestBody(jsonType)).build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("豆包上游 HTTP ${resp.code}")
                    val reader = resp.body?.byteStream()?.bufferedReader() ?: throw IllegalStateException("上游无响应体")
                    var event = ""; var dataBuf = StringBuilder()
                    reader.useLines { lines ->
                        for (raw in lines) {
                            val line = raw.removeSuffix("\r")
                            if (line.isEmpty()) {
                                if (event.isNotEmpty()) {
                                    val o = try { JSONObject(dataBuf.toString()) } catch (_: Exception) { JSONObject() }
                                    if (emitEvent(event, o, model, id, frames, hasTools, textAcc)) break
                                }
                                event = ""; dataBuf.setLength(0)
                                continue
                            }
                            if (line.startsWith(":")) continue
                            if (line.startsWith("event:")) event = line.removePrefix("event:").trim()
                            else if (line.startsWith("data:")) {
                                val piece = line.removePrefix("data:").removePrefix(" ")
                                if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                                dataBuf.append(piece)
                            }
                        }
                    }
                    if (event.isNotEmpty()) {
                        val o = try { JSONObject(dataBuf.toString()) } catch (_: Exception) { JSONObject() }
                        emitEvent(event, o, model, id, frames, hasTools, textAcc)
                    }
                }
                ok = frames.isNotEmpty() || true
                if (hasTools && textAcc.isNotBlank()) {
                    val calls = ToolBridge.parseToolCalls(textAcc.toString())
                    if (calls.isNotEmpty()) {
                        frames.setLength(0)
                        calls.forEachIndexed { idx, c -> frames.append(ToolBridge.toolCallChunk(id, model, idx, c)) }
                        frames.append(ToolBridge.finishToolCallsChunk(id, model))
                    } else {
                        // 没解析出工具调用：把原文正常吐回去，别丢内容
                        frames.append(chunkFrame(id, model, textAcc.toString(), false))
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("DoubaoGateway", "转发异常: ${e.javaClass.simpleName}: ${e.message}")
            }
            if (ok) {
                if (wantStream) {
                    recvChunk(frames.toString()); recvChunk("data: [DONE]\n\n")
                } else {
                    val chunkList = frames.toString().split("\n\n").filter { it.startsWith("data: ") && it.contains("\"choices\"") }
                    val agg = TraeGateway.aggregateChunks(chunkList, model)
                    if (agg != null) { recvChunk(agg.toString()); return@withContext true }
                }
                return@withContext true
            }
        }
        recvChunk(err("豆包所有账号都失败了，请检查账号状态或重新抓取 Cookie", wantStream))
        return@withContext false
    }
}

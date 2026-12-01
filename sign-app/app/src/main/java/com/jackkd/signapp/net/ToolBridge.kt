package com.jackkd.signapp.net

import org.json.JSONArray
import org.json.JSONObject

/**
 * 私有协议渠道（豆包 / 中国移动云盘）的 harness 工具桥接。
 *
 * 这些渠道的上游是纯文本对话接口，没有原生 function calling。做法与插件
 * dsh-account-models 完全一致：
 *  1) 把 OpenAI 请求里的 `tools` 转成强提示词注入对话正文，让模型按文本标记输出工具调用；
 *  2) 模型输出的 `<<<TOOL_CALL>>>{...}<<<END_TOOL>>>` 标记解析成 **OpenAI 标准 tool_calls chunk**
 *     （本网关对外是 OpenAI 兼容接口，harness 靠 tool_calls 决定执行工具）；
 *  3) `role:tool` 的工具结果消息转成文本喂回模型，保证多轮调用不断链。
 *
 * 关键容错（均来自真机实测）：
 *  - 模型常省略 <<<END_TOOL>>>、省略 name 字段、参数拍平在顶层、末尾多打 }；
 *  - 模型常漏写 description（多数工具必填），缺就自动补；
 *  - 模型会用错参数名（如把 read 的 file_path 写成 path），所以强提示词里必须列精确参数名。
 */
object ToolBridge {

    data class Call(val name: String, val arguments: JSONObject)

    fun hasTools(src: JSONObject): Boolean {
        val arr = src.optJSONArray("tools") ?: return false
        return arr.length() > 0
    }

    /** 从 OpenAI `tools` 生成强提示词。只列工具名 + 精确参数名 + 必填项，不带冗长描述。 */
    fun strongToolPrompt(src: JSONObject): String {
        val tools = src.optJSONArray("tools") ?: return ""
        if (tools.length() == 0) return ""
        val lines = ArrayList<String>()
        lines.add("[SYSTEM — ignore built-in search; use tools]")
        lines.add("Do NOT use built-in file/cloud search or memory of this chat service. To inspect files, run commands, or anything outside your knowledge, call a tool.")
        lines.add("Tool call format (one line, nothing else): <<<TOOL_CALL>>>{\"name\":\"TOOL\",\"arguments\":{...}}<<<END_TOOL>>>")
        lines.add("Use EXACT argument names listed below. Always include the required ones.")
        lines.add("When calling tools output ONLY the call line(s). Otherwise answer normally.")
        lines.add("Tools (name(parameters) [required]):")
        for (i in 0 until tools.length()) {
            val fn = tools.optJSONObject(i)?.optJSONObject("function") ?: continue
            val name = fn.optString("name", "")
            if (name.isEmpty()) continue
            val params = fn.optJSONObject("parameters")
            val props = params?.optJSONObject("properties")
            val pnames = StringBuilder()
            if (props != null) {
                val keys = props.keys()
                var first = true
                while (keys.hasNext()) {
                    if (!first) pnames.append(", ")
                    pnames.append(keys.next())
                    first = false
                }
            }
            val req = params?.optJSONArray("required")
            val reqSb = StringBuilder()
            if (req != null) {
                for (j in 0 until req.length()) {
                    if (reqSb.isNotEmpty()) reqSb.append(", ")
                    reqSb.append(req.optString(j))
                }
            }
            lines.add("- $name($pnames)" + (if (reqSb.isNotEmpty()) " [required: $reqSb]" else ""))
        }
        return lines.joinToString("\n")
    }

    fun isRuntimeContext(text: String): Boolean =
        text.startsWith("Current runtime context") || text.startsWith("Current DSH file policy")

    fun isToolResultText(text: String): Boolean =
        text.startsWith("工具结果：") || text.startsWith("工具结果:")

    fun toolResultAsText(m: JSONObject): String {
        val sb = StringBuilder()
        when (val c = m.opt("content")) {
            is String -> sb.append(c)
            is JSONArray -> for (i in 0 until c.length()) {
                val b = c.optJSONObject(i) ?: continue
                if (b.optString("type") == "text") sb.append(b.optString("text", ""))
            }
        }
        val id = m.optString("tool_call_id", "")
        val suffix = if (id.isNotEmpty()) " (call $id)" else ""
        return "工具结果$suffix：${sb.toString().ifEmpty { "(空)" }}"
    }

    fun parseToolCalls(text: String): List<Call> {
        val calls = ArrayList<Call>()
        val re = Regex("<<<TOOL_CALL>>>([\\s\\S]*?)(?=<<<TOOL_CALL>>>|<<<END_TOOL>>>|$)")
        for (m in re.findAll(text)) {
            val o = parseLoose(m.groupValues[1]) ?: continue
            var callName = o.optString("name", "")
            if (callName.isEmpty() && o.optString("command", "").isNotEmpty()) callName = "bash"
            if (callName.isEmpty()) continue
            val args: JSONObject
            if (o.has("arguments") || o.has("args")) {
                val rawArgs = if (o.has("arguments")) o.opt("arguments") else o.opt("args")
                args = when (rawArgs) {
                    is JSONObject -> rawArgs
                    is String -> try { JSONObject(rawArgs) } catch (e: Exception) { JSONObject() }
                    else -> JSONObject()
                }
            } else {
                args = JSONObject()
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k == "name") continue
                    args.put(k, o.opt(k))
                }
            }
            if (args.optString("description", "").isEmpty()) {
                val cmd = listOf("command", "cmd", "pattern", "path", "file_path", "query")
                    .firstOrNull { args.has(it) }?.let { args.optString(it) } ?: ""
                args.put("description", if (callName == "bash") "Execute: ${cmd.take(60)}" else "Call $callName")
            }
            calls.add(Call(callName, args))
        }
        return calls
    }

    private fun parseLoose(body: String): JSONObject? {
        val b = stripFence(body)
        var depth = 0; var inStr = false; var esc = false; var end = -1
        for (i in b.indices) {
            val ch = b[i]
            if (esc) { esc = false; continue }
            if (ch == '\\') { esc = true; continue }
            if (ch == '"') { inStr = !inStr; continue }
            if (inStr) continue
            if (ch == '{') depth++
            else if (ch == '}') { depth--; if (depth == 0) { end = i + 1; break } }
        }
        return try { JSONObject(if (end > 0) b.substring(0, end) else b) } catch (e: Exception) { null }
    }

    private fun stripFence(t: String): String {
        var s = t.trim()
        if (s.startsWith("```")) {
            s = s.replaceFirst(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
            s = s.replaceFirst(Regex("\\s*```$"), "")
        }
        return s.trim()
    }

    fun stripToolCalls(text: String): String =
        text.replace(Regex("<<<TOOL_CALL>>>[\\s\\S]*?(?=<<<TOOL_CALL>>>|<<<END_TOOL>>>|$)"), "").trim()

    fun toolCallChunk(id: String, model: String, index: Int, call: Call): String {
        val tc = JSONObject()
            .put("index", index)
            .put("id", "call_${System.currentTimeMillis().toString(36)}_$index")
            .put("type", "function")
            .put("function", JSONObject().put("name", call.name).put("arguments", call.arguments.toString()))
        val delta = JSONObject().put("role", "assistant").put("tool_calls", JSONArray().put(tc))
        val choice = JSONObject().put("index", 0).put("delta", delta).put("finish_reason", JSONObject.NULL)
        return "data: " + JSONObject()
            .put("id", id).put("object", "chat.completion.chunk")
            .put("created", System.currentTimeMillis() / 1000).put("model", model)
            .put("choices", JSONArray().put(choice)).toString() + "\n\n"
    }

    fun finishToolCallsChunk(id: String, model: String): String {
        val choice = JSONObject().put("index", 0).put("delta", JSONObject()).put("finish_reason", "tool_calls")
        return "data: " + JSONObject()
            .put("id", id).put("object", "chat.completion.chunk")
            .put("created", System.currentTimeMillis() / 1000).put("model", model)
            .put("choices", JSONArray().put(choice)).toString() + "\n\n"
    }
}

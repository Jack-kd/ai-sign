package com.jackkd.signapp.net

import android.util.Log
import kotlinx.coroutines.runBlocking
import com.jackkd.signapp.data.AccountStore
import com.jackkd.signapp.data.CallLogStore
import com.jackkd.signapp.data.GatewayCallLog
import com.jackkd.signapp.data.GatewayStore
import com.jackkd.signapp.data.LoomyAccount
import com.jackkd.signapp.data.LoomyAccountStore
import com.jackkd.signapp.data.QoderCnAccount
import com.jackkd.signapp.data.QoderCnAccountStore
import com.jackkd.signapp.data.WorkBuddyAccount
import com.jackkd.signapp.data.WorkBuddyAccountStore
import com.jackkd.signapp.data.WorkBuddyIntlAccount
import com.jackkd.signapp.data.WorkBuddyIntlAccountStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import com.jackkd.signapp.data.LobsteraiAccount
import com.jackkd.signapp.data.LobsteraiAccountStore

/**
 * 本地 OpenAI 兼容网关 HTTP 服务器。
 *
 * 在 0.0.0.0:8787 上监听 /v1/chat/completions、/v1/models、/v1/self、/healthz，
 * 把 OpenAI 格式请求转给 [TraeGateway] 打到 Trae 上游，SSE 流逐块回写。
 *
 * 设计要点（照抄 traework2api LocalFakeServer 的坑位经验）：
 *  - 端口 8787：不占用常用端口，也不超过 65535
 *  - Semaphore(32) 限制并发连接：单连接异常绝不抛垮服务器主循环
 *  - 请求体上限 8MB：防止 Content-Length: 2147483647 触发 2GB 分配 OOM
 *    （OOM 是 Error 不是 Exception，catch(e: Exception) 抓不到，必须提前拦）
 *  - 请求头单行上限 8KB：防恶意超长 header
 *  - 同时支持 Content-Length 与 chunked 两种 body 读取（Chatbox 发 chunked）
 *
 * ⚠️ 流式响应的正确姿势：HTTP 头只写一次（sseStart），每帧写一个 chunk
 *    （sseFrame），最后写 0\r\n\r\n（sseEnd）——绝不能每帧发一个完整响应，
 *    那样第一帧就把响应终了，后面全是乱码。
 */
class LocalApiServer(
    private val store: GatewayStore,
    private val accountStore: AccountStore,
    private val loomyStore: LoomyAccountStore? = null,
    private val workBuddyStore: WorkBuddyAccountStore? = null,
    private val basePort: Int = 8787,
    private val qoderCnStore: QoderCnAccountStore? = null,
    private val lobsteraiStore: LobsteraiAccountStore? = null,
    private val doubaoStore: com.jackkd.signapp.data.DoubaoAccountStore? = null,
    private val mcloudStore: com.jackkd.signapp.data.McloudAccountStore? = null,
    /** Qoder 中国版签名用的 WASM 字节（null = 本端口不是 qodercn，或资源读取失败） */
    private val qoderCnWasm: ByteArray? = null,
    /** WorkBuddy 国际版账号存储（8794 端口用；独立渠道） */
    private val workBuddyIntlStore: com.jackkd.signapp.data.WorkBuddyIntlAccountStore? = null,
) {
    private val tag = "LocalApiServer"

    /** 调用记录存储（null = 未注入，跳过记录；记录失败绝不影响转发） */
    var callLogStore: CallLogStore? = null
    /** 起始端口：被占则自动 +1 重试（basePort → basePort+1 → …），上限 +9（连试 10 个） */
    private val portBase: Int = basePort

    /** 端口即渠道：本实例的默认渠道 key（无前缀模型走这里） */
    private val defaultChannelKey: String = when (basePort) {
        8788 -> "loomy"
        8789 -> "buddy"
        8790 -> "qodercn"
        8791 -> "lobsterai"
        8792 -> "doubao"
        8793 -> "mcloud"
        8794 -> "buddyintl"
        else -> "trae"
    }
    private val portMax: Int = basePort + 9
    private var currentPort = portBase
    private val MAX_BODY_BYTES = 8L * 1024 * 1024
    private val MAX_HEADER_LINE = 8 * 1024

    private val acceptPool = Executors.newFixedThreadPool(4)
    private val ioPool = Executors.newCachedThreadPool()
    private val semaphore = Semaphore(32, true)
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null

    /** 当前运行状态（供 UI 轮询显示） */
    val isRunning: Boolean get() = running.get()

    /** 监听端口（供 UI 展示）；启动失败时为起始端口 */
    val port: Int get() = currentPort

    fun start(): Boolean {
        if (running.get()) return true
        // 端口占用就自动 +1 重试（连试到 PORT_MAX），被占不改端口要求不成立
        for (p in portBase..portMax) {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(java.net.InetSocketAddress(InetAddress.getByName("0.0.0.0"), p), 50)
                serverSocket = ss
                currentPort = p
                running.set(true)
                acceptPool.execute { acceptLoop(ss) }
                Log.i(tag, "网关已启动 :$p")
                return true
            } catch (e: Exception) {
                Log.w(tag, "端口 $p 被占，尝试下一端口：${e.message}")
            }
        }
        Log.e(tag, "网关启动失败：$portBase~$portMax 全部被占")
        return false
    }

    fun stop() {
        if (!running.get()) return
        running.set(false)
        try { serverSocket?.close() } catch (e: Exception) {}
        serverSocket = null
        Log.i(tag, "网关已停止")
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get() && !ss.isClosed) {
            try {
                val sock = ss.accept()
                if (!semaphore.tryAcquire()) {
                    // 并发已满：直接拒接，别拖累正在处理的连接
                    try { sock.close() } catch (e: Exception) {}
                    continue
                }
                ioPool.execute { handle(sock) }
            } catch (e: SocketException) {
                if (!running.get()) break
                Log.w(tag, "accept 异常: ${e.message}")
            } catch (e: Exception) {
                if (!running.get()) break
                Log.w(tag, "accept 循环异常: ${e.message}")
            }
        }
    }

    private fun handle(sock: Socket) {
        try {
            sock.tcpNoDelay = true
            sock.soTimeout = 1000 * 60 * 5 // 单连接 5 分钟超时（覆盖长 SSE 流）
            val input = sock.getInputStream()
            val out = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
            val w = W(out)

            // 读请求行 + 请求头（逐字节，不预读：BufferedReader 会预读字节进自己的缓冲，
            // 把 body 开头吃掉；且按字节读才能正确处理带中文的 Content-Length 字节数）
            var requestLine = ""
            val headers = HashMap<String, String>()
            while (true) {
                val line = readHeaderLine(input) ?: break
                if (line.isEmpty()) break
                if (requestLine.isEmpty()) requestLine = line
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
            }
            if (requestLine.isEmpty()) return

            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1]
            val fullPath = if (path.contains("?")) path.substringBefore("?") else path

            // CORS 预检
            if (method == "OPTIONS") {
                w.corsPreflight()
                return
            }

            // 读请求体：只有显式标了 Transfer-Encoding: chunked 才走 chunked 解析，
            // 其余一律按 Content-Length 读；无 Content-Length（GET 拉模型等）不读 body。
            // ⚠️ 千万别把「没有 Content-Length」当成 chunked——那样 GET /v1/models
            // 会在读 chunk 尺寸行时阻塞到客户端超时，表现为「获取模型获取不上」。
            val cl = headers["content-length"]?.toLongOrNull() ?: -1L
            val isChunked = headers["transfer-encoding"]?.contains("chunked", true) == true
            if (!isChunked && cl > MAX_BODY_BYTES) {
                w.json(413, JSONObject().put("error", JSONObject().put("message", "request body too large").put("type", "invalid_request_error")))
                return
            }
            val body = if (isChunked) readChunkedBody(input) else readBody(input, cl)

            // 访问日志：客户端路径五花八门（实测有客户端不带 /v1），
            // 出问题靠它一眼看出对方请求了哪条路径、我们答了什么，不用靠猜。
            Log.i(tag, "→ $method $fullPath auth=${headers["authorization"] != null} cl=$cl chunked=$isChunked")
            when (fullPath) {
                // /models 别名：Chatbox 等客户端拉模型不带 /v1（参考项目处理过）
                "/v1/models", "/models" -> onModels(w, headers)
                "/v1/self" -> onSelf(w, headers)
                // /chat/completions 别名：部分客户端不带 /v1
                "/v1/chat/completions", "/chat/completions" -> onChat(w, headers, body)
                "/healthz" -> w.json(200, JSONObject().put("status", "ok"))
                else -> {
                    Log.w(tag, "← 404 未知端点: $method $fullPath")
                    w.json(404, JSONObject()
                        .put("error", JSONObject().put("message", "not found: $fullPath").put("type", "invalid_request_error")))
                }
            }
        } catch (e: SocketException) {
            // 客户端断开（SSE 中途取消）：正常，不报错
        } catch (e: Exception) {
            Log.w(tag, "连接处理异常: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try { sock.close() } catch (e: Exception) {}
            semaphore.release()
        }
    }

    // ---------- 路由 ----------

    // ---------- 调用记录 ----------

    /** 单次转发调用的统计埋点（包装 recvChunk 读 usage；onAttempt 记最终账号） */
    private inner class CallRecorder(var channel: String, val model: String) {
        val startedAt = System.currentTimeMillis()
        var ttftMs = 0L
        var inputTokens = 0
        var outputTokens = 0
        var lastAccount: String = ""
        var error: String = ""

        /** 包一层 recvChunk：第一个真实 chunk 记 ttft，usage 帧提取 token 数 */
        fun wrap(recvChunk: (String) -> Unit): (String) -> Unit = { frame ->
            val now = System.currentTimeMillis()
            if (ttftMs == 0L && frame.contains("\"choices\"")) ttftMs = now - startedAt
            // usage 帧：{"usage":{"prompt_tokens":N,"completion_tokens":N}}（OpenAI 规范）
            // 帧形态有三种，都要兜住：
            //  1) 单帧透传："data: {json}\n\n"（OpenAiChannelGateway）
            //  2) 缓冲拼串："data: {json}\n\ndata: {json}\n\n..."（TraeGateway 首次提交时
            //     frames.toString() 把多帧直接拼成一串，整个 JSONObject 解析必失败）
            //  3) 非流式聚合 JSON："{...}"（aggregateChunks 产物，无 data: 前缀）
            // 处理：按空行拆帧，逐段剥 data: 前缀再解析
            if (frame.contains("\"usage\"")) {
                for (seg in frame.split("\n\n")) {
                    if (seg.isBlank() || !seg.contains("\"usage\"")) continue
                    try {
                        var payload = seg.trim()
                        if (payload.startsWith("data:")) payload = payload.removePrefix("data:").trim()
                        if (payload.isBlank()) continue
                        val obj = JSONObject(payload)
                        val usage = obj.optJSONObject("usage")
                        if (usage != null) {
                            if (usage.has("prompt_tokens")) inputTokens = usage.optInt("prompt_tokens", 0)
                            if (usage.has("completion_tokens")) outputTokens = usage.optInt("completion_tokens", 0)
                            if (usage.has("input_tokens")) inputTokens = usage.optInt("input_tokens", inputTokens)
                            if (usage.has("output_tokens")) outputTokens = usage.optInt("output_tokens", outputTokens)
                        }
                    } catch (e: Exception) {}
                }
            }
            recvChunk(frame)
        }

        /** 写一条记录；记录失败绝不影响转发 */
        fun finish(ok: Boolean, errorMsg: String = "") {
            val store = callLogStore ?: return
            try {
                if (errorMsg.isNotEmpty()) error = errorMsg.take(120)
                store.add(GatewayCallLog(
                    time = startedAt,
                    channel = channel,
                    model = model,
                    account = lastAccount,
                    ok = ok,
                    error = error,
                    totalMs = System.currentTimeMillis() - startedAt,
                    inputTokens = inputTokens,
                    outputTokens = outputTokens,
                    ttftMs = ttftMs
                ))
            } catch (e: Exception) {
                Log.w(tag, "调用记录写入失败（忽略）: ${e.message}")
            }
        }
    }

    private fun onChat(w: W, headers: Map<String, String>, body: String) {
        if (!authOk(headers)) {
            w.json(401, JSONObject().put("error", JSONObject().put("message", "invalid api key").put("type", "invalid_request_error")))
            return
        }
        if (body.isBlank()) {
            w.json(400, JSONObject().put("error", JSONObject().put("message", "empty request body").put("type", "invalid_request_error")))
            return
        }

        val wantStream = try { JSONObject(body).optBoolean("stream", true) } catch (e: Exception) { true }

        // 调用记录（backend 注入时才记；记录失败绝不影响转发）
        val model = try { JSONObject(body).optString("model", "").trim() } catch (e: Exception) { "" }
        val recorder = CallRecorder(defaultChannelKey, model)

        try {
            // 路由：优先按 model 前缀（loomy/xxx → Loomy）；无前缀 → 当前端口默认渠道
            // （8787=trae / 8788=loomy / 8789=buddy），端口即渠道，互不串
            val channel = ChannelConfigs.byModel(model)
            if (channel != null) {
                handleChannelChat(w, channel, body, wantStream, model, recorder)
                return
            }
            val fallback = ChannelConfigs.byPrefix(defaultChannelKey)
            if (fallback != null) {
                handleChannelChat(w, fallback, body, wantStream, model, recorder)
                return
            }

            val accounts = accountStore.load()
            val ok = TraeGateway.chatStream(
                body = body,
                accounts = accounts,
                preferUid = store.preferUid,
                accountOrder = store.accountOrder("trae"),
                renewToken = { updated ->
                    // 续期成功落盘：找同 uid 的账号更新凭证
                    accountStore.addOrUpdate(updated)
                    Log.i(tag, "账号 token 已续期并落盘: ${updated.label}")
                    Unit
                },
                wantStream = wantStream,
                recvChunk = recorder.wrap { frame ->
                    if (wantStream) w.sseFrame(frame)
                    else w.json(200, frame)
                },
                onAttempt = { recorder.lastAccount = it }
            )
            // chatStream 失败时已通过 recvChunk 发出带 [DONE] 的错误帧或错误 JSON，
            // 这里只需收尾通道（sseEnd 写 0\r\n\r\n）。
            if (wantStream) {
                w.sseEnd()
            } else if (!ok) {
                Log.w(tag, "非流式转发失败（错误已通过响应体返回）")
            }
            recorder.finish(ok)
        } catch (e: Exception) {
            Log.w(tag, "转发异常: ${e.message}")
            if (wantStream) {
                w.sseFrame(TraeGateway.errorFrame("本地转发异常: ${e.message}", "local_error"))
                w.sseEnd()
            } else {
                w.json(500, JSONObject().put("error", JSONObject().put("message", "gateway error: ${e.message}").put("type", "server_error")))
            }
            recorder.finish(false, e.message ?: "local_error")
        }
    }

    /**
     * 渠道对话路由（Loomy / WorkBuddy 国内版）：从对应 Store 取账号转发。
     */
    private fun handleChannelChat(
        w: W,
        cfg: OpenAiChannelConfig,
        body: String,
        wantStream: Boolean,
        model: String,
        recorder: CallRecorder? = null,
    ) {
        recorder?.channel = cfg.prefix   // 前缀路由（8787 端口发 loomy/xxx）时按实际渠道记账
        val loomy = loomyStore?.load().orEmpty()
        val buddy = workBuddyStore?.load().orEmpty()
        val buddyIntl = workBuddyIntlStore?.load().orEmpty()
        when (cfg.prefix) {
            "loomy" -> {
                if (loomy.isEmpty()) {
                    failChannel(w, "没有可用的 Loomy 账号，请先在应用里登录", wantStream)
                    recorder?.finish(false, "没有可用的 Loomy 账号")
                    return
                }
                val ok = OpenAiChannelGateway.chatStream(
                    cfg = cfg, body = body, accounts = loomy,
                    tokenOf = { (it as LoomyAccount).credentials.accessToken },
                    uidOf = { (it as LoomyAccount).credentials.userId },
                    labelOf = { (it as LoomyAccount).label },
                    completeOf = { (it as LoomyAccount).credentials.isComplete() },
                    preferUid = store.preferUid,
                    accountOrder = store.accountOrder("loomy"),
                    wantStream = wantStream,
                    recvChunk = recorder?.wrap { frame ->
                        if (wantStream) w.sseFrame(frame) else w.json(200, frame)
                    } ?: { frame -> if (wantStream) w.sseFrame(frame) else w.json(200, frame) },
                    onAttempt = { recorder?.lastAccount = it }
                )
                finishChannel(w, wantStream, ok)
                recorder?.finish(ok)
            }
            "buddy" -> {
                if (buddy.isEmpty()) {
                    failChannel(w, "没有可用的 WorkBuddy 账号，请先在应用里登录", wantStream)
                    recorder?.finish(false, "没有可用的 WorkBuddy 账号")
                    return
                }
                val ok = OpenAiChannelGateway.chatStream(
                    cfg = cfg, body = body, accounts = buddy,
                    tokenOf = { (it as WorkBuddyAccount).credentials.accessToken },
                    uidOf = { (it as WorkBuddyAccount).credentials.uid },
                    labelOf = { (it as WorkBuddyAccount).label },
                    completeOf = { (it as WorkBuddyAccount).credentials.isComplete() },
                    preferUid = store.preferUid,
                    accountOrder = store.accountOrder("buddy"),
                    wantStream = wantStream,
                    recvChunk = recorder?.wrap { frame ->
                        if (wantStream) w.sseFrame(frame) else w.json(200, frame)
                    } ?: { frame -> if (wantStream) w.sseFrame(frame) else w.json(200, frame) },
                    onAttempt = { recorder?.lastAccount = it }
                )
                finishChannel(w, wantStream, ok)
                recorder?.finish(ok)
            }
            "buddyintl" -> {
                if (buddyIntl.isEmpty()) {
                    failChannel(w, "没有可用的 WorkBuddy 国际版账号，请先在应用里登录", wantStream)
                    recorder?.finish(false, "没有可用的 WorkBuddy 国际版账号")
                    return
                }
                val ok = OpenAiChannelGateway.chatStream(
                    cfg = cfg, body = body, accounts = buddyIntl,
                    tokenOf = { (it as WorkBuddyIntlAccount).credentials.accessToken },
                    uidOf = { (it as WorkBuddyIntlAccount).credentials.uid },
                    labelOf = { (it as WorkBuddyIntlAccount).label },
                    completeOf = { (it as WorkBuddyIntlAccount).credentials.isComplete() },
                    preferUid = store.preferUid,
                    accountOrder = store.accountOrder("buddyintl"),
                    wantStream = wantStream,
                    recvChunk = recorder?.wrap { frame ->
                        if (wantStream) w.sseFrame(frame) else w.json(200, frame)
                    } ?: { frame -> if (wantStream) w.sseFrame(frame) else w.json(200, frame) },
                    onAttempt = { recorder?.lastAccount = it }
                )
                finishChannel(w, wantStream, ok)
                recorder?.finish(ok)
            }
            "qodercn" -> {
                handleQoderCnChat(w, body, wantStream, recorder)
            }
            "doubao" -> {
                handleDoubaoChat(w, body, wantStream, recorder)
            }
            "mcloud" -> {
                handleMcloudChat(w, body, wantStream, recorder)
            }
            "lobsterai" -> {
                // LobsterAI 即使请求 stream:false 也强制回 SSE，
                // 但通用 chatStream 本来就把上游 stream 置 true 并聚合，
                // 所以这里和 Loomy/Buddy 走同一条路，不需要特殊分支。
                val lobsters = lobsteraiStore?.load().orEmpty()
                if (lobsters.isEmpty()) {
                    failChannel(w, "没有可用的 LobsterAI 账号，请先在应用里登录", wantStream)
                    recorder?.finish(false, "没有可用的 LobsterAI 账号")
                    return
                }
                val ok = OpenAiChannelGateway.chatStream(
                    cfg = cfg, body = body, accounts = lobsters,
                    tokenOf = { (it as LobsteraiAccount).credentials.accessToken },
                    uidOf = { (it as LobsteraiAccount).credentials.uid },
                    labelOf = { (it as LobsteraiAccount).label },
                    completeOf = { (it as LobsteraiAccount).credentials.isComplete() },
                    preferUid = store.preferUid,
                    accountOrder = store.accountOrder("lobsterai"),
                    wantStream = wantStream,
                    recvChunk = recorder?.wrap { frame ->
                        if (wantStream) w.sseFrame(frame) else w.json(200, frame)
                    } ?: { frame -> if (wantStream) w.sseFrame(frame) else w.json(200, frame) },
                    onAttempt = { recorder?.lastAccount = it }
                )
                finishChannel(w, wantStream, ok)
                recorder?.finish(ok)
            }
            else -> {
                // 未知前缀（理论不可达：byModel 已过滤）
                failChannel(w, "未知渠道：$model", wantStream)
                recorder?.finish(false, "未知渠道：$model")
            }
        }
    }

    /**
     * Qoder 中国版对话转发。
     *
     * 与 Loomy / Buddy 的「近透传」不同：这个渠道每条请求都要现算签名
     * （WASM 加密 + Bearer COSY），且签名一次性、每次重试必须重签。
     * 细节全在 [QoderCnGateway]，这里只负责账号取值和输出写回。
     */
    private fun handleQoderCnChat(
        w: W,
        body: String,
        wantStream: Boolean,
        recorder: CallRecorder?,
    ) {
        val store2 = qoderCnStore
        if (store2 == null) {
            failChannel(w, "Qoder 中国版账号存储未初始化", wantStream)
            recorder?.finish(false, "账号存储未初始化")
            return
        }
        val wasm = qoderCnWasm
        if (wasm == null || wasm.isEmpty()) {
            failChannel(w, "Qoder 中国版签名模块缺失（assets/qoder-auth-wasm.wasm）", wantStream)
            recorder?.finish(false, "签名模块缺失")
            return
        }
        val accounts = store2.load()
        if (accounts.isEmpty()) {
            failChannel(w, "没有可用的 Qoder 中国版账号，请先在应用里登录", wantStream)
            recorder?.finish(false, "没有可用的 Qoder 中国版账号")
            return
        }

        // 签名器按请求新建：WASM 实例内部有可变状态，跨请求复用会串号。
        // 解析结果（WasmModule）是静态缓存的，所以新建成本只有实例化，约几十毫秒。
        val gateway = QoderCnGateway(wasm)
        val sink: (String) -> Unit = recorder?.wrap { frame ->
            if (wantStream) w.sseFrame(frame) else w.json(200, frame)
        } ?: { frame -> if (wantStream) w.sseFrame(frame) else w.json(200, frame) }

        // ⚠️ QoderCnGateway 是 Java 类：Kotlin 调 Java 方法**不能用具名参数**，只能按位置传。
        // 参数顺序：body, accounts, acc, preferUid, accountOrder, wantStream, sink, onAttempt
        val ok = gateway.chatStream(
            body,
            accounts,
            QODERCN_ACCESSORS,
            store.preferUid,
            store.accountOrder(GatewayStore.CH_QODERCN),
            wantStream,
            { chunk -> sink(chunk) },
            { label -> recorder?.lastAccount = label }
        )
        finishChannel(w, wantStream, ok)
        if (ok) {
            recorder?.finish(true)
        } else {
            // 失败时网关已把错误写进 sink；记录里补一句便于排查
            recorder?.finish(false, if (recorder.error.isEmpty()) "qodercn 转发失败" else recorder.error)
        }
    }

    /** 豆包私有协议转发（账号列表 → DoubaoGateway）。 */
    private fun handleDoubaoChat(w: W, body: String, wantStream: Boolean, recorder: CallRecorder?) {
        val accounts = doubaoStore?.load().orEmpty()
        if (accounts.isEmpty()) {
            failChannel(w, "没有可用的豆包账号，请先在应用里登录", wantStream)
            recorder?.finish(false, "没有可用的豆包账号"); return
        }
        val sink: (String) -> Unit = recorder?.wrap { frame ->
            if (wantStream) w.sseFrame(frame) else w.json(200, frame)
        } ?: { frame -> if (wantStream) w.sseFrame(frame) else w.json(200, frame) }
        val ok = runBlocking {
            DoubaoGateway.chatStream(
                body = body, accounts = accounts,
                authOf = { (it as com.jackkd.signapp.data.DoubaoAccount).credentials.cookie },
                uidOf = { (it as com.jackkd.signapp.data.DoubaoAccount).credentials.uid },
                labelOf = { (it as com.jackkd.signapp.data.DoubaoAccount).label },
                completeOf = { (it as com.jackkd.signapp.data.DoubaoAccount).credentials.isComplete() },
                preferUid = store.preferUid, accountOrder = store.accountOrder(GatewayStore.CH_DOUBAO),
                wantStream = wantStream, recvChunk = sink,
                onAttempt = { label -> recorder?.lastAccount = label }
            )
        }
        finishChannel(w, wantStream, ok)
        recorder?.finish(ok, if (ok) "" else (recorder.error.ifEmpty { "doubao 转发失败" }))
    }

    /** 中国移动云盘私有协议转发（账号列表 → McloudGateway）。 */
    private fun handleMcloudChat(w: W, body: String, wantStream: Boolean, recorder: CallRecorder?) {
        val accounts = mcloudStore?.load().orEmpty()
        if (accounts.isEmpty()) {
            failChannel(w, "没有可用的中国移动云盘账号，请先在应用里登录", wantStream)
            recorder?.finish(false, "没有可用的中国移动云盘账号"); return
        }
        val sink: (String) -> Unit = recorder?.wrap { frame ->
            if (wantStream) w.sseFrame(frame) else w.json(200, frame)
        } ?: { frame -> if (wantStream) w.sseFrame(frame) else w.json(200, frame) }
        val ok = runBlocking {
            McloudGateway.chatStream(
                body = body, accounts = accounts,
                authOf = { (it as com.jackkd.signapp.data.McloudAccount).credentials.authHeader },
                uidOf = { (it as com.jackkd.signapp.data.McloudAccount).credentials.mobile },
                labelOf = { (it as com.jackkd.signapp.data.McloudAccount).label },
                completeOf = { (it as com.jackkd.signapp.data.McloudAccount).credentials.isComplete() },
                preferUid = store.preferUid, accountOrder = store.accountOrder(GatewayStore.CH_MCLOUD),
                wantStream = wantStream, recvChunk = sink,
                onAttempt = { label -> recorder?.lastAccount = label }
            )
        }
        finishChannel(w, wantStream, ok)
        recorder?.finish(ok, if (ok) "" else (recorder.error.ifEmpty { "mcloud 转发失败" }))
    }

    /** QoderCnAccount → 网关需要的四个字段（避免网关依赖具体账号类型） */
    private val QODERCN_ACCESSORS = object : QoderCnGateway.AccountAccessors {
        override fun token(account: Any?): String =
            (account as? QoderCnAccount)?.credentials?.token().orEmpty()

        override fun uid(account: Any?): String =
            (account as? QoderCnAccount)?.credentials?.uid.orEmpty()

        override fun machineId(account: Any?): String =
            (account as? QoderCnAccount)?.credentials?.machineId.orEmpty()

        override fun label(account: Any?): String =
            (account as? QoderCnAccount)?.label.orEmpty()

        override fun complete(account: Any?): Boolean =
            (account as? QoderCnAccount)?.credentials?.isComplete() == true
    }

    private fun failChannel(w: W, msg: String, wantStream: Boolean) {
        if (wantStream) {
            w.sseFrame(TraeGateway.errorFrame(msg, "no_account"))
            w.sseEnd()
        } else {
            w.json(400, JSONObject().put("error", JSONObject().put("message", msg).put("type", "invalid_request_error")))
        }
    }

    private fun finishChannel(w: W, wantStream: Boolean, ok: Boolean) {
        if (wantStream) {
            w.sseEnd()
        } else if (!ok) {
            Log.w(tag, "非流式渠道转发失败（错误已通过响应体返回）")
        }
    }

    private fun onModels(w: W, headers: Map<String, String>) {
        // ⚠️ 免鉴权（对齐参考项目）：/v1/models 只返回模型清单、无敏感数据，
        // 免鉴权才能被各类客户端在「配置 API 时自动拉取模型」这步正常使用。
        val models = currentModels()
        w.json(200, JSONObject().put("object", "list").put("data", models))
    }

    // ---------- 动态模型表 ----------

    /** 内存中的模型表；null = 还没拉过/缓存里没有（回退默认模型） */
    @Volatile
    private var modelsDynamic: JSONArray? = null

    /** 模型表新鲜度：超过该时长就静默刷新一次（避免每次 /v1/models 都打上游） */
    private var modelsFetchedAt = 0L
    private val MODELS_TTL_MS = 30 * 60 * 1000L

    /**
     * 当前生效的模型表：**按端口渠道隔离** —— 开哪个渠道的网关，就能搜到哪个渠道的模型，
     * 且各渠道都优先用**上游实时拉取**的模型表（保证最新），失败才回退缓存/静态表。
     *  - 8787（trae）：Trae 动态模型（无前缀）
     *  - 8788（loomy）：Loomy 动态模型（loomy/ 前缀），失败回退 Loomy 静态表
     *  - 8789（buddy）：Buddy 动态模型（buddy/ 前缀），失败回退 Buddy 静态表
     */
    private fun currentModels(): JSONArray {
        val now = System.currentTimeMillis()
        // 冷启动：先吃本渠道磁盘缓存（进程重启后客户端立即有清单）。
        if (modelsDynamic == null) {
            store.cachedModels(defaultChannelKey)?.let { raw ->
                try {
                    val arr = JSONArray(raw)
                    if (arr.length() > 0) {
                        modelsDynamic = arr
                        modelsFetchedAt = 0L
                    }
                } catch (e: Exception) {}
            }
        }
        // 从没拉过 → 同步拉一次（Harness 首次扫描就要拿到完整表，不能先给空/旧表）；
        // 只是过期 → 后台异步刷（不阻塞响应，先回当前表让对话不卡）。
        val neverFetched = modelsDynamic == null
        // 跨天也视同「需要刷新」，且同步拉一次：保证新的一天打开就是最新表
        val newDay = store.shouldRefreshModelsToday(defaultChannelKey)
        if (neverFetched || newDay || now - modelsFetchedAt > MODELS_TTL_MS) {
            if (neverFetched || newDay) refreshModelsBlocking() else refreshModels()
        }
        // 动态表拿到就用；没有则按渠道回退：
        // Loomy/Buddy 回退静态表（保证客户端始终有模型可搜），Trae 回退默认单模型
        return modelsDynamic ?: when (defaultChannelKey) {
            GatewayStore.CH_LOOMY -> ChannelConfigs.LOOMY.toModelsArray()
            GatewayStore.CH_BUDDY -> ChannelConfigs.BUDDY.toModelsArray()
            GatewayStore.CH_BUDDY_INTL -> ChannelConfigs.BUDDY_INTL.toModelsArray()
            // Qoder 中国版没有公开的模型清单接口（模型 key 是私有命名，固定 11 个），
            // 直接用静态表 —— 也是唯一能保证「8790 上只出现本渠道模型」的做法
            GatewayStore.CH_QODERCN -> fetchQoderCnModelsFromAccount()
            GatewayStore.CH_LOBSTERAI -> ChannelConfigs.LOBSTERAI.toModelsArray()
            GatewayStore.CH_DOUBAO -> ChannelConfigs.DOUBAO.toModelsArray()
            GatewayStore.CH_MCLOUD -> ChannelConfigs.MCLOUD.toModelsArray()
            else -> defaultTraeModels()
        }
    }

    private fun defaultTraeModels(): JSONArray = JSONArray().apply {
        put(JSONObject().put("id", TraeGateway.DEFAULT_MODEL).put("object", "model").put("owned_by", "trae").put("created", 0))
    }

    private fun todayKey(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())

    /** 服务启动时预拉一次模型表（客户端访问前缓存已就绪）；失败静默 */
    fun warmUpModels() = refreshModels()

    /**
     * 供 UI 读取当前渠道的模型表（不含上游请求）。
     * 返回的是网关内部真实生效的表——和客户端 /v1/models 看到的完全一致。
     */
    fun peekModels(): JSONArray = currentModels()

    /**
     * UI 手动刷新：同步打上游拿最新模型表。
     * 拿不到非空表时保持原样（不把已有列表刷成空）。
     */
    fun refreshModelsNow(): JSONArray {
        refreshModelsBlocking()
        return currentModels()
    }

    /**
     * 跨天自动刷新：今天还没刷过就刷一次。
     * 规则是「每天过了 12 点，再打开就自动刷新」，所以判断依据是日历日期而非间隔。
     */
    fun refreshModelsIfNewDay() {
        if (!store.shouldRefreshModelsToday(defaultChannelKey)) return
        ioPool.execute { refreshModelsBlocking() }
    }

    /**
     * 同步拉取模型表（首次 /v1/models 用）。
     * 冷启动时客户端（如 Harness）扫模型，异步刷新会先返回空表或旧缓存，
     * 导致「只扫到 2 个模型」这类问题 —— 这里最多等 8 秒拿真实结果。
     */
    private fun refreshModelsBlocking() {
        if (modelsRefreshing) return
        modelsRefreshing = true
        try {
            val arr = when (defaultChannelKey) {
                GatewayStore.CH_LOOMY -> fetchLoomyModelsFromAccount()
                GatewayStore.CH_BUDDY -> fetchBuddyModelsFromAccount()
                GatewayStore.CH_BUDDY_INTL -> fetchBuddyIntlModelsFromAccount()
                GatewayStore.CH_QODERCN -> fetchQoderCnModelsFromAccount()
                GatewayStore.CH_LOBSTERAI -> fetchLobsteraiModelsFromAccount()
                GatewayStore.CH_DOUBAO -> ChannelConfigs.DOUBAO.toModelsArray()
                GatewayStore.CH_MCLOUD -> ChannelConfigs.MCLOUD.toModelsArray()
                else -> fetchTraeModelsFromAccount()
            }
            if (arr.length() > 0) {
                modelsDynamic = arr
                modelsFetchedAt = System.currentTimeMillis()
                store.cacheModels(defaultChannelKey, arr.toString())
                store.saveModelsRefreshDay(defaultChannelKey, todayKey())
                Log.i(tag, "[$defaultChannelKey] 模型表已同步刷新: ${arr.length()} 个")
            } else {
                Log.w(tag, "[$defaultChannelKey] 同步刷新拿到空表，回退静态表")
            }
        } catch (e: Exception) {
            Log.w(tag, "[$defaultChannelKey] 同步刷新失败: ${e.message}")
        } finally {
            modelsRefreshing = false
        }
    }

    /** 按本渠道用第一个可用账号拉上游真实模型表；失败/无账号时保留现状（下次再试） */
    private fun refreshModels() {
        if (modelsRefreshing) return
        modelsRefreshing = true
        ioPool.execute {
            try {
                val arr = when (defaultChannelKey) {
                    GatewayStore.CH_LOOMY -> fetchLoomyModelsFromAccount()
                    GatewayStore.CH_BUDDY -> fetchBuddyModelsFromAccount()
                    GatewayStore.CH_BUDDY_INTL -> fetchBuddyIntlModelsFromAccount()
                    // Qoder 中国版已找到 WASM 签名模型目录端点，动态拉取（跨天刷新）
                    GatewayStore.CH_QODERCN -> fetchQoderCnModelsFromAccount()
                    GatewayStore.CH_LOBSTERAI -> fetchLobsteraiModelsFromAccount()
                    GatewayStore.CH_DOUBAO -> ChannelConfigs.DOUBAO.toModelsArray()
                    GatewayStore.CH_MCLOUD -> ChannelConfigs.MCLOUD.toModelsArray()
                    else -> fetchTraeModelsFromAccount()
                }
                if (arr.length() > 0) {
                    modelsDynamic = arr
                    modelsFetchedAt = System.currentTimeMillis()
                    store.cacheModels(defaultChannelKey, arr.toString())
                    store.saveModelsRefreshDay(defaultChannelKey, todayKey())
                    Log.i(tag, "[$defaultChannelKey] 模型表已刷新: ${arr.length()} 个")
                }
            } catch (e: Exception) {
                Log.w(tag, "[$defaultChannelKey] 模型刷新失败: ${e.message}")
            } finally {
                modelsRefreshing = false
            }
        }
    }

    private fun fetchTraeModelsFromAccount(): JSONArray {
        val accs = accountStore.load().filter { it.credentials.isComplete() }
        val acc = accs.firstOrNull() ?: return JSONArray()
        val token = acc.credentials.accessToken
        if (token.isBlank()) return JSONArray()
        return TraeGateway.fetchModels(token, acc.credentials.uid)
    }

    /**
     * Loomy 上游模型：**依次试所有可用账号**（对齐其它渠道的换号重试），
     * 第一个能拉到非空表就用它。单个账号 token 过期不会让整个渠道没有模型。
     * 另外把静态兜底表里「上游没报但确实存在」的模型补回去，防止上游少返回导致列表缩水。
     */
    private fun fetchLoomyModelsFromAccount(): JSONArray {
        val store2 = loomyStore ?: return JSONArray()
        val accs = store2.load().filter { it.credentials.isComplete() }
        if (accs.isEmpty()) return JSONArray()
        for (acc in accs) {
            val arr = OpenAiChannelGateway.fetchLoomyModels(acc.credentials.token())
            if (arr.length() > 0) return mergeWithStaticModels(arr, ChannelConfigs.LOOMY.toModelsArray())
            Log.w(tag, "[loomy] 账号 ${acc.label} 未拉到模型，换下一个")
        }
        return JSONArray()
    }

    private fun fetchBuddyModelsFromAccount(): JSONArray {
        val store2 = workBuddyStore ?: return JSONArray()
        val accs = store2.load().filter { it.credentials.isComplete() }
        if (accs.isEmpty()) return JSONArray()
        for (acc in accs) {
            val arr = OpenAiChannelGateway.fetchBuddyModels(acc.credentials.accessToken, acc.credentials.uid)
            if (arr.length() > 0) return mergeWithStaticModels(arr, ChannelConfigs.BUDDY.toModelsArray())
            Log.w(tag, "[buddy] 账号 ${acc.label} 未拉到模型，换下一个")
        }
        return JSONArray()
    }

    /** WorkBuddy 国际版上游模型表（/v3/config，国际站头），失败回退静态表 */
    private fun fetchBuddyIntlModelsFromAccount(): JSONArray {
        val store2 = workBuddyIntlStore ?: return JSONArray()
        val accs = store2.load().filter { it.credentials.isComplete() }
        if (accs.isEmpty()) return JSONArray()
        for (acc in accs) {
            val arr = OpenAiChannelGateway.fetchBuddyModels(
                acc.credentials.accessToken, acc.credentials.uid, ChannelConfigs.BUDDY_INTL
            )
            if (arr.length() > 0) return mergeWithStaticModels(arr, ChannelConfigs.BUDDY_INTL.toModelsArray())
            Log.w(tag, "[buddyintl] 账号 ${acc.label} 未拉到模型，换下一个")
        }
        return JSONArray()
    }

    /**
     * LobsterAI 上游模型：依次试所有账号。
     * 这个渠道的倍率/上下文/识图都是**上游真实字段**，
     * 所以不跟静态表合并（静态表只是上游挂了时的兜底）。
     */
    private fun fetchLobsteraiModelsFromAccount(): JSONArray {
        val store2 = lobsteraiStore ?: return JSONArray()
        val accs = store2.load().filter { it.credentials.isComplete() }
        if (accs.isEmpty()) return JSONArray()
        val api = LobsteraiApi()
        for (acc in accs) {
            val arr = api.fetchModels(
                acc.credentials.accessToken,
                acc.credentials.keyfrom,
                acc.credentials.uuid
            )
            if (arr.length() > 0) return arr
            Log.w(tag, "[lobsterai] 账号 ${acc.label} 未拉到模型（${LobsteraiApi.lastError}），换下一个")
        }
        return JSONArray()
    }

    /**
     * Qoder 中国版模型目录：用 WASM 签名的 GET /algo/api/v2/model/list?Encode=1 动态拉取。
     * 依次试所有可用账号，第一个拉到非空表就用它；上游少返回的模型用静态表补回。
     * 失败返回空数组，由调用方回退静态表。
     */
    private fun fetchQoderCnModelsFromAccount(): org.json.JSONArray {
        val store2 = qoderCnStore ?: return org.json.JSONArray()
        val wasm = qoderCnWasm
        if (wasm == null || wasm.isEmpty()) return org.json.JSONArray()
        val accs = store2.load().filter { it.credentials.isComplete() }
        if (accs.isEmpty()) return org.json.JSONArray()
        val gateway = QoderCnGateway(wasm)
        for (acc in accs) {
            try {
                val arr = gateway.fetchModels(
                    acc.credentials.uid,
                    acc.credentials.accessToken,
                    acc.credentials.machineId,
                )
                if (arr.size() > 0) {
                    // Gson JsonArray → org.json JSONArray：逐条搬运，避免 toString 二次解析丢失字段类型
                    val ja = org.json.JSONArray()
                    for (i in 0 until arr.size()) ja.put(org.json.JSONObject(arr[i].toString()))
                    return mergeWithStaticModels(ja, ChannelConfigs.QODERCN.toModelsArray())
                }
                Log.w(tag, "[qodercn] 账号 ${acc.label} 未拉到模型，换下一个")
            } catch (e: Exception) {
                Log.w(tag, "[qodercn] 账号 ${acc.label} 拉模型失败: ${e.message}")
            }
        }
        return org.json.JSONArray()
    }

    /**
     * 上游实时表 + 静态兜底表合并：以上游为准（顺序、名称都用上游的），
     * 静态表里上游没提到的模型补到末尾 —— 宁可多给客户端几个，
     * 也不要让上游少返回一条就把可用模型弄丢。
     */
    private fun mergeWithStaticModels(live: JSONArray, fallback: JSONArray): JSONArray {
        val have = HashSet<String>()
        for (i in 0 until live.length()) {
            live.optJSONObject(i)?.optString("id", "")?.let { if (it.isNotBlank()) have.add(it) }
        }
        val out = JSONArray()
        for (i in 0 until live.length()) live.optJSONObject(i)?.let { out.put(it) }
        for (i in 0 until fallback.length()) {
            val m = fallback.optJSONObject(i) ?: continue
            if (!have.contains(m.optString("id", ""))) out.put(m)
        }
        return out
    }

    @Volatile
    private var modelsRefreshing = false

    private fun onSelf(w: W, headers: Map<String, String>) {
        if (!authOk(headers)) {
            w.json(401, JSONObject().put("error", JSONObject().put("message", "invalid api key").put("type", "invalid_request_error")))
            return
        }
        val accounts = accountStore.load().filter { it.credentials.isComplete() }
        w.json(200, JSONObject().put("status", "ok").put("accounts", accounts.size))
    }

    // ---------- 读请求 ----------

    /**
     * 鉴权：**只认本端口所属渠道的那把 key**（各渠道 key 互相独立）。
     * 8787 的 key 拿去打 8788 会 401，反之亦然——一把泄露不影响其它渠道。
     */
    private fun authOk(headers: Map<String, String>): Boolean {
        val auth = headers["authorization"] ?: return false
        val token = auth.removePrefix("Bearer ").removePrefix("bearer ").trim()
        return store.isKeyValid(token, defaultChannelKey)
    }

    /** 逐字节读一行（\n 结尾，去 \r）；不预读、不缓冲（对齐参考项目）。
     *  超长行按连接结束处理（截断的头比断连更难诊断）。 */
    private fun readHeaderLine(input: java.io.InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().removeSuffix("\r")
            if (sb.length > MAX_HEADER_LINE) return null // 超长 header 直接放弃
            sb.append(c.toChar())
        }
    }

    /**
     * 按 Content-Length（**字节**数）精确读满 body。
     * ⚠️ 必须按字节读：Content-Length 是字节数，含中文的请求字节数 > 字符数，
     * 按字符读会永远读不满 → 阻塞到客户端超时（表现就是「对话一直转圈」）。
     * 且不能走 BufferedReader：它会预读字节进自己的缓冲，导致 body 缺一段。
     * 无 Content-Length（GET 等）返回空串。
     */
    private fun readBody(input: java.io.InputStream, contentLength: Long): String {
        if (contentLength <= 0) return ""
        if (contentLength > MAX_BODY_BYTES) return ""
        val bytes = ByteArray(contentLength.toInt())
        var off = 0
        while (off < bytes.size) {
            val n = input.read(bytes, off, bytes.size - off)
            if (n < 0) break
            off += n
        }
        return String(bytes, 0, off, Charsets.UTF_8)
    }

    /** chunked 请求体解析（Chatbox 等客户端 POST 用 chunked）；逐字节读，对齐参考项目 */
    private fun readChunkedBody(input: java.io.InputStream): String {
        val buf = java.io.ByteArrayOutputStream()
        var total = 0
        fun readLine(): String? {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return if (sb.isEmpty()) null else sb.toString()
                if (c == '\n'.code) return sb.toString().removeSuffix("\r")
                if (sb.length > MAX_HEADER_LINE) return null
                sb.append(c.toChar())
            }
        }
        while (true) {
            val sizeLine = readLine() ?: break
            val sizeHex = sizeLine.trim().substringBefore(';')
            val size = try { sizeHex.toLong(16) } catch (e: Exception) { break }
            if (size <= 0L) break
            // 大小上限必须在分配前卡（size 直接来自报文，超大值会 OOM）
            if (size > MAX_BODY_BYTES || total + size > MAX_BODY_BYTES) break
            total += size.toInt()
            val chunk = ByteArray(size.toInt())
            var off = 0
            while (off < chunk.size) {
                val n = input.read(chunk, off, chunk.size - off)
                if (n < 0) break
                off += n
            }
            buf.write(chunk, 0, off)
            readLine() // 吃 chunk 后的 CRLF
            if (off < chunk.size) break // 连接提前断开
        }
        return String(buf.toByteArray(), Charsets.UTF_8)
    }

    // ---------- 响应写入 ----------

    /**
     * 连接级响应 writer。
     *  - json()：一次性响应，Content-Length 型（普通 JSON 终态）
     *  - sseStart/sseFrame/sseEnd：流式响应，chunked 型（一个连接只写一次头）
     */
    private inner class W(private val out: BufferedOutputStream) {
        private var sseStarted = false

        fun json(code: Int, body: String) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            val head = buildString {
                append("HTTP/1.1 $code ${reason(code)}\r\n")
                append("Content-Type: application/json; charset=utf-8\r\n")
                append("Content-Length: ${bytes.size}\r\n")
                // CORS：每个响应都带全套（对齐参考项目 writeRaw）。
                // WebView 系客户端拉模型前会发 OPTIONS 预检，缺头跨站拦截。
                append("Access-Control-Allow-Origin: *\r\n")
                append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
                append("Access-Control-Allow-Headers: Authorization, Content-Type\r\n")
                append("Access-Control-Max-Age: 86400\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }
            out.write(head.toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.flush()
        }

        fun json(code: Int, body: JSONObject) = json(code, body.toString())

        fun corsPreflight() {
            val head = ("HTTP/1.1 204 No Content\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Authorization, Content-Type\r\n" +
                "Access-Control-Max-Age: 86400\r\n" +
                "Content-Length: 0\r\n\r\n")
            out.write(head.toByteArray(Charsets.UTF_8))
            out.flush()
        }

        fun sseStart() {
            if (sseStarted) return
            sseStarted = true
            // 流式响应头 CORS 必须带全（对齐参考项目 streamingChat 注释）：
            // 缺 Access-Control-Allow-Headers 时 WebView 系客户端流式响应会被判跨站拦截，
            // 现象正是「能拉到模型、却发不出对话（一直转圈）」。
            val head = ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/event-stream; charset=utf-8\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                "Access-Control-Allow-Headers: Authorization, Content-Type\r\n" +
                "Access-Control-Max-Age: 86400\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Connection: keep-alive\r\n\r\n")
            out.write(head.toByteArray(Charsets.UTF_8))
            out.flush()
        }

        fun sseFrame(data: String) {
            sseStart()
            if (data.isEmpty()) return
            val bytes = data.toByteArray(Charsets.UTF_8)
            out.write("${bytes.size.toString(16)}\r\n".toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.write("\r\n".toByteArray(Charsets.UTF_8))
            out.flush()
        }

        fun sseEnd() {
            sseStart()
            out.write("0\r\n\r\n".toByteArray(Charsets.UTF_8))
            out.flush()
        }
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"
        401 -> "Unauthorized"; 404 -> "Not Found"; 413 -> "Payload Too Large"
        500 -> "Internal Server Error"; else -> "OK"
    }
}

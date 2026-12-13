package com.jackkd.signapp.net

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.jackkd.signapp.data.ScheduleTime
import com.jackkd.signapp.data.TraeAccount
import com.jackkd.signapp.data.UploadAccount
import com.jackkd.signapp.data.UploadWorkBuddyAccount
import com.jackkd.signapp.data.UploadWorkBuddyIntlAccount
import com.jackkd.signapp.data.UploadQoderCnAccount
import com.jackkd.signapp.data.UploadLoomyAccount
import com.jackkd.signapp.data.LoomyScheduleTime
import com.jackkd.signapp.data.UploadLobsteraiAccount
import com.jackkd.signapp.data.LobsteraiScheduleTime
import com.jackkd.signapp.data.UploadDoubaoAccount
import com.jackkd.signapp.data.DoubaoScheduleTime
import com.jackkd.signapp.data.UploadMcloudAccount

/**
 * 负责把多账号凭证 + 签到时间同步到 GitHub 仓库。
 * 同时支持 TRAE 与 WorkBuddy/CodeBuddy 两套独立账号与签到时间。
 */
class UploadService(
    private val api: GithubApi,
    private val owner: String,
    private val repo: String,
    private val branch: String
) {
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()

    /** 上传前对 TRAE token 加密（仅开启加密时；默认关闭=明文，兼容旧版） */
    private fun enc(u: UploadAccount): UploadAccount =
        if (CredentialCrypto.isEnabled()) u.copy(
            accessToken = CredentialCrypto.encrypt(u.accessToken),
            refreshToken = CredentialCrypto.encrypt(u.refreshToken)
        ) else u

    /** 上传前对 WorkBuddy token 加密（仅开启加密时） */
    private fun encWb(u: UploadWorkBuddyAccount): UploadWorkBuddyAccount =
        if (CredentialCrypto.isEnabled()) u.copy(
            accessToken = CredentialCrypto.encrypt(u.accessToken),
            refreshToken = CredentialCrypto.encrypt(u.refreshToken)
        ) else u

    /** 上传前对 WorkBuddy 国际版 token 加密（仅开启加密时） */
    private fun encWbIntl(u: UploadWorkBuddyIntlAccount): UploadWorkBuddyIntlAccount =
        if (CredentialCrypto.isEnabled()) u.copy(
            accessToken = CredentialCrypto.encrypt(u.accessToken),
            refreshToken = CredentialCrypto.encrypt(u.refreshToken)
        ) else u

    /** 上传前对 Qoder 中国版 token 加密（仅开启加密时） */
    private fun encQc(u: UploadQoderCnAccount): UploadQoderCnAccount =
        if (CredentialCrypto.isEnabled()) u.copy(
            accessToken = CredentialCrypto.encrypt(u.accessToken),
            securityOauthToken = CredentialCrypto.encrypt(u.securityOauthToken),
            refreshToken = CredentialCrypto.encrypt(u.refreshToken)
        ) else u

    /**
     * 把本次要上传的账号列表与云端已有列表**按 uid 合并**后再上传。
     *
     * 为什么必须合并：以前这里是把整份列表直接写上去，也就是「软件里有几个
     * 账号，云端就只剩几个」。插件那边登录的账号一旦被推到云端，软件下次
     * 登录/同步就会把它抹掉 —— 两边的账号数量因此长期对不上（云端 2 个、
     * 软件 1 个就是这么来的）。
     *
     * 合并规则：同 uid 的用本地覆盖（本地是最新的凭证），云端独有的原样保留。
     * 删除账号走 `merge = false`，那种场景要的正是「精确覆盖」。
     *
     * @param uidKeys 该渠道用哪个字段当 uid（snake_case，按优先级）
     */
    private fun mergeWithCloud(cloudPath: String, localJson: String, uidKeys: List<String>): String {
        val localArr = try {
            JsonParser.parseString(localJson).asJsonArray
        } catch (e: Exception) {
            return localJson
        }
        if (localArr.size() == 0) return localJson
        val cloudRaw = try {
            api.readRepoFile(owner, repo, cloudPath)
        } catch (e: Exception) {
            null
        }
        if (cloudRaw.isNullOrBlank()) return localJson
        val cloudArr = try {
            JsonParser.parseString(cloudRaw).asJsonArray
        } catch (e: Exception) {
            return localJson
        }

        fun uidOf(o: JsonObject): String {
            for (k in uidKeys) {
                val v = o.get(k) ?: continue
                if (v.isJsonNull || !v.isJsonPrimitive) continue
                val text = v.asString.trim()
                if (text.isNotEmpty()) return text
            }
            return ""
        }

        val merged = mutableListOf<JsonObject>()
        val indexByUid = mutableMapOf<String, Int>()
        for (el in cloudArr) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val u = uidOf(o)
            if (u.isNotEmpty() && indexByUid.containsKey(u)) continue
            if (u.isNotEmpty()) indexByUid[u] = merged.size
            merged.add(o)
        }
        for (el in localArr) {
            if (!el.isJsonObject) continue
            val o = el.asJsonObject
            val u = uidOf(o)
            val at = if (u.isNotEmpty()) indexByUid[u] else null
            if (at != null) {
                merged[at] = o
            } else {
                if (u.isNotEmpty()) indexByUid[u] = merged.size
                merged.add(o)
            }
        }
        val out = JsonArray()
        for (o in merged) out.add(o)
        return gson.toJson(out)
    }

    companion object {
        // TRAE
        const val SCRIPT_FILE = "scripts/trae_checkin_multi.py"
        const val ACCOUNTS_FILE = "scripts/trae_accounts.json"
        const val WORKFLOW_FILE = ".github/workflows/trae-checkin.yml"

        // WorkBuddy/CodeBuddy
        const val WB_ACCOUNTS_FILE = "scripts/workbuddy_accounts.json"
        const val WB_SCRIPT_FILE = "scripts/workbuddy_checkin_multi.py"
        const val WB_WORKFLOW_FILE = ".github/workflows/workbuddy-checkin.yml"

        // WorkBuddy 国际版（独立凭证文件，仅账号同步，无签到脚本/workflow）
        const val WB_INTL_ACCOUNTS_FILE = "scripts/workbuddy-intl-accounts.json"

        // Qoder 中国版
        const val QC_ACCOUNTS_FILE = "scripts/qodercn_accounts.json"
        const val QC_SCRIPT_FILE = "scripts/qodercn_checkin_multi.py"
        const val QC_WORKFLOW_FILE = ".github/workflows/qodercn-checkin.yml"

        // Loomy
        const val LOOMY_ACCOUNTS_FILE = "scripts/loomy_accounts.json"
        const val LOOMY_SCRIPT_FILE = "scripts/loomy_checkin_multi.py"
        const val LOOMY_WORKFLOW_FILE = ".github/workflows/loomy-checkin.yml"

        // LobsterAI（有道）
        const val LOBSTER_ACCOUNTS_FILE = "scripts/lobsterai_accounts.json"
        const val LOBSTER_SCRIPT_FILE = "scripts/lobsterai_checkin_multi.py"
        const val LOBSTER_WORKFLOW_FILE = ".github/workflows/lobsterai-checkin.yml"

        // 豆包（字节）
        const val DOUBAO_ACCOUNTS_FILE = "scripts/doubao_accounts.json"
        const val DOUBAO_WORKFLOW_FILE = ".github/workflows/doubao-checkin.yml"

        // 中国移动云盘（只做账号同步，无签到 workflow）
        const val MCLOUD_ACCOUNTS_FILE = "scripts/mcloud_accounts.json"

        // 微信 ClawBot 推送：云端开关状态（只含 enabled，SPT 走 GitHub Secret，绝不写入仓库文件）
        const val WXPUSHER_CONFIG_FILE = "scripts/wxpusher_config.json"
    }

    fun uploadAll(accounts: List<TraeAccount>, schedule: ScheduleTime?): String? {
        return try {
            val files = mutableMapOf<String, String>()
            val uploadList = accounts.map {
                UploadAccount(
                    label = it.label, accessToken = it.credentials.accessToken,
                    refreshToken = it.credentials.refreshToken, uid = it.credentials.uid,
                    deviceId = it.credentials.deviceId, nickname = it.credentials.nickname,
                    machineId = it.credentials.machineId
                )
            }
            files[ACCOUNTS_FILE] = gson.toJson(uploadList.map { enc(it) })
            val scriptExists = api.readRepoFile(owner, repo, SCRIPT_FILE) != null
            if (!scriptExists) files[SCRIPT_FILE] = SIGN_SCRIPT
            if (schedule != null) files[WORKFLOW_FILE] = buildWorkflow(schedule)
            api.updateMultipleFiles(owner, repo, branch, files, "同步 TRAE 签到账号与时间")
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "上传异常"
        }
    }

    fun updateSchedule(schedule: ScheduleTime): Boolean {
        return api.createOrUpdateFile(owner, repo, WORKFLOW_FILE, buildWorkflow(schedule), "更新自动签到时间")
    }

    fun uploadAccounts(accounts: List<UploadAccount>, merge: Boolean = true): String? {
        return try {
            val files = mutableMapOf<String, String>()
            files[ACCOUNTS_FILE] = if (merge) mergeWithCloud(ACCOUNTS_FILE, gson.toJson(accounts.map { enc(it) }), listOf("uid", "user_id")) else gson.toJson(accounts.map { enc(it) })
            // 确保签到脚本与工作流存在（缺失时自动补上，避免新仓库签到失败）
            val scriptExists = api.readRepoFile(owner, repo, SCRIPT_FILE) != null
            if (!scriptExists) files[SCRIPT_FILE] = SIGN_SCRIPT
            val wfExists = api.readRepoFile(owner, repo, WORKFLOW_FILE) != null
            if (!wfExists) files[WORKFLOW_FILE] = buildWorkflow(ScheduleTime(0, 0))
            api.updateMultipleFiles(owner, repo, branch, files, "更新 TRAE 签到账号列表")
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "上传异常"
        }
    }

    /**
     * 上传 WorkBuddy 账号列表，并确保签到脚本存在（缺失时自动补上）。
     * @return null 表示成功；否则返回错误信息字符串。
     */
    fun uploadWorkBuddyAccounts(accounts: List<UploadWorkBuddyAccount>, merge: Boolean = true): String? {
        return try {
            val files = mutableMapOf<String, String>()
            files[WB_ACCOUNTS_FILE] = if (merge) mergeWithCloud(WB_ACCOUNTS_FILE, gson.toJson(accounts.map { encWb(it) }), listOf("user_id", "uid")) else gson.toJson(accounts.map { encWb(it) })
            // 确保脚本存在，否则自动创建（避免工作流运行时报找不到文件）
            val scriptExists = api.readRepoFile(owner, repo, WB_SCRIPT_FILE) != null
            if (!scriptExists) files[WB_SCRIPT_FILE] = WB_SIGN_SCRIPT
            // 确保工作流存在（缺失时补上，避免新仓库签到失败）
            val wfExists = api.readRepoFile(owner, repo, WB_WORKFLOW_FILE) != null
            if (!wfExists) files[WB_WORKFLOW_FILE] = buildWorkBuddyWorkflow(ScheduleTime(0, 0))
            api.updateMultipleFiles(owner, repo, branch, files, "更新 WorkBuddy 签到账号列表")
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "上传异常"
        }
    }

    fun uploadWorkBuddyAll(accounts: List<UploadWorkBuddyAccount>, schedule: ScheduleTime?): String? {
        return try {
            val files = mutableMapOf<String, String>()
            files[WB_ACCOUNTS_FILE] = gson.toJson(accounts.map { encWb(it) })
            val scriptExists = api.readRepoFile(owner, repo, WB_SCRIPT_FILE) != null
            if (!scriptExists) files[WB_SCRIPT_FILE] = WB_SIGN_SCRIPT
            if (schedule != null) files[WB_WORKFLOW_FILE] = buildWorkBuddyWorkflow(schedule)
            api.updateMultipleFiles(owner, repo, branch, files, "同步 WorkBuddy 签到账号与时间")
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "上传异常"
        }
    }

    /**
     * 上传 WorkBuddy 国际版账号到独立文件 scripts/workbuddy-intl-accounts.json。
     * 只同步凭证，不写签到脚本/workflow（国际版无签到接口，且不能让国内版脚本
     * 用 CN 端点刷新国际版 token）。
     * @param merge=true 先与云端合并（防覆盖其它端账号）；false 用于删除流程精确覆盖。
     */
    fun uploadWorkBuddyIntlAccounts(accounts: List<UploadWorkBuddyIntlAccount>, merge: Boolean = true): String? {
        return try {
            val text = gson.toJson(accounts.map { encWbIntl(it) })
            val content = if (merge) mergeWithCloud(WB_INTL_ACCOUNTS_FILE, text, listOf("user_id", "uid")) else text
            api.updateMultipleFiles(owner, repo, branch, mapOf(WB_INTL_ACCOUNTS_FILE to content), "同步 WorkBuddy 国际版账号")
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "上传异常"
        }
    }

    /**
     * 更新 WorkBuddy 签到时间，并确保脚本存在（缺失时自动补上）。
     */
    fun updateWorkBuddySchedule(schedule: ScheduleTime): Boolean {
        return try {
            val scriptExists = api.readRepoFile(owner, repo, WB_SCRIPT_FILE) != null
            if (!scriptExists) {
                // 脚本不存在，先上传脚本 + 工作流
                val files = mutableMapOf<String, String>()
                files[WB_SCRIPT_FILE] = WB_SIGN_SCRIPT
                files[WB_WORKFLOW_FILE] = buildWorkBuddyWorkflow(schedule)
                val err = api.updateMultipleFiles(owner, repo, branch, files, "更新 WorkBuddy 时间并补脚本")
                return err == null
            }
            // 脚本已存在，只更新工作流
            api.createOrUpdateFile(owner, repo, WB_WORKFLOW_FILE, buildWorkBuddyWorkflow(schedule), "更新 WorkBuddy 自动签到时间")
        } catch (e: Exception) {
            e.printStackTrace(); false
        }
    }

    /**
     * 同步微信 ClawBot 推送配置到云端（scripts/wxpusher_config.json，含开关与 SPT）。
     * SPT 随仓库文件同步：换设备登录后 App 自动拉回显示，无需配置 GitHub Secret。
     */
    fun syncWxpusherConfig(enabled: Boolean, spt: String): Boolean {
        return try {
            val obj = com.google.gson.JsonObject().apply {
                addProperty("enabled", enabled)
                addProperty("spt", spt)
            }
            val content = gson.toJson(obj) + "\n"
            api.createOrUpdateFile(owner, repo, WXPUSHER_CONFIG_FILE, content, "更新签到信息推送配置")
        } catch (e: Exception) {
            e.printStackTrace(); false
        }
    }

    /**
     * 上传 Qoder 中国版账号列表，并确保签到脚本/工作流存在（缺失时自动补上）。
     * @return null 表示成功；否则返回错误信息字符串。
     */
    fun uploadQoderCnAccounts(accounts: List<UploadQoderCnAccount>, merge: Boolean = true): String? {
        return try {
            val files = mutableMapOf<String, String>()
            files[QC_ACCOUNTS_FILE] = if (merge) mergeWithCloud(QC_ACCOUNTS_FILE, gson.toJson(accounts.map { encQc(it) }), listOf("uid", "user_id")) else gson.toJson(accounts.map { encQc(it) })
            val scriptExists = api.readRepoFile(owner, repo, QC_SCRIPT_FILE) != null
            if (!scriptExists) files[QC_SCRIPT_FILE] = QC_SIGN_SCRIPT
            val wfExists = api.readRepoFile(owner, repo, QC_WORKFLOW_FILE) != null
            if (!wfExists) files[QC_WORKFLOW_FILE] = buildQoderCnWorkflow(ScheduleTime(11, 0))
            api.updateMultipleFiles(owner, repo, branch, files, "更新 Qoder 中国版签到账号列表")
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "上传异常"
        }
    }

    fun uploadQoderCnAll(accounts: List<UploadQoderCnAccount>, schedule: ScheduleTime?): String? {
        return try {
            val files = mutableMapOf<String, String>()
            files[QC_ACCOUNTS_FILE] = gson.toJson(accounts.map { encQc(it) })
            val scriptExists = api.readRepoFile(owner, repo, QC_SCRIPT_FILE) != null
            if (!scriptExists) files[QC_SCRIPT_FILE] = QC_SIGN_SCRIPT
            if (schedule != null) files[QC_WORKFLOW_FILE] = buildQoderCnWorkflow(schedule)
            api.updateMultipleFiles(owner, repo, branch, files, "同步 Qoder 中国版签到账号与时间")
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "上传异常"
        }
    }

    /**
     * 更新 Qoder 中国版签到时间，并确保脚本存在（缺失时自动补上）。
     */
    fun updateQoderCnSchedule(schedule: ScheduleTime): Boolean {
        return try {
            val scriptExists = api.readRepoFile(owner, repo, QC_SCRIPT_FILE) != null
            if (!scriptExists) {
                val files = mutableMapOf<String, String>()
                files[QC_SCRIPT_FILE] = QC_SIGN_SCRIPT
                files[QC_WORKFLOW_FILE] = buildQoderCnWorkflow(schedule)
                val err = api.updateMultipleFiles(owner, repo, branch, files, "更新 Qoder 中国版时间并补脚本")
                return err == null
            }
            api.createOrUpdateFile(owner, repo, QC_WORKFLOW_FILE, buildQoderCnWorkflow(schedule), "更新 Qoder 中国版自动签到时间")
        } catch (e: Exception) {
            e.printStackTrace(); false
        }
    }

    fun fetchQoderCnSchedule(): ScheduleTime? {
        return try {
            val yml = api.readRepoFile(owner, repo, QC_WORKFLOW_FILE) ?: return null
            val m = Regex("cron\\s*:\\s*['\"]?([0-9]+)\\s+([0-9]+)\\s+\\*\\s+\\*\\s+\\*").find(yml)
            if (m == null) return null
            val minute = m.groupValues[1].toIntOrNull() ?: return null
            val utcHour = m.groupValues[2].toIntOrNull() ?: return null
            val localHour = (utcHour + 8) % 24
            if (minute !in 0..59 || localHour !in 0..23) return null
            ScheduleTime(localHour, minute)
        } catch (e: Exception) { null }
    }

    /**
     * 手动触发 Qoder 中国版签到工作流（立即签到）。
     * @return null 表示成功；否则返回错误信息字符串。
     */
    fun triggerQoderCnNow(): String? {
        return try {
            api.triggerWorkflow(owner, repo, QC_WORKFLOW_FILE, branch)
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "触发异常"
        }
    }

    /**
     * 上传 Loomy 账号凭证到 scripts/loomy_accounts.json。
     *
     * ⚠️ 必须**明文**上传（不加密）：云端 loomy_checkin_multi.py 靠明文读取，无解密逻辑。
     * 与 QoderCn 不同，本渠道**不内嵌脚本** —— 云端 loomy_checkin_multi.py 已在仓库里，
     * 只在 workflow 缺失时补 workflow（脚本缺失跳过，避免覆盖云端已有的正确脚本）。
     *
     * @return null 表示成功；否则返回错误信息字符串
     */
    fun uploadLoomyAccounts(accounts: List<UploadLoomyAccount>, merge: Boolean = true): String? {
        return try {
            val files = mutableMapOf<String, String>()
            files[LOOMY_ACCOUNTS_FILE] = if (merge) mergeWithCloud(LOOMY_ACCOUNTS_FILE, gson.toJson(accounts), listOf("user_id", "uid")) else gson.toJson(accounts)
            // 凭证必须明文，绝不能走加密（见类注释 encQc 的反面）
            val wfExists = api.readRepoFile(owner, repo, LOOMY_WORKFLOW_FILE) != null
            if (!wfExists) files[LOOMY_WORKFLOW_FILE] = buildLoomyWorkflow(LoomyScheduleTime(11, 0))
            api.updateMultipleFiles(owner, repo, branch, files, "更新 Loomy 签到账号列表")
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "上传异常"
        }
    }

    fun uploadLoomyAll(accounts: List<UploadLoomyAccount>): String? {
        return try {
            val files = mutableMapOf<String, String>()
            files[LOOMY_ACCOUNTS_FILE] = gson.toJson(accounts)
            files[LOOMY_WORKFLOW_FILE] = buildLoomyWorkflow(LoomyScheduleTime(11, 0))
            api.updateMultipleFiles(owner, repo, branch, files, "同步 Loomy 签到账号")
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "上传异常"
        }
    }

    /** 更新 Loomy 签到时间（脚本缺失时**不**补 —— 云端已有脚本，避免覆盖）。 */
    fun updateLoomySchedule(schedule: ScheduleTime): Boolean {
        return try {
            api.createOrUpdateFile(owner, repo, LOOMY_WORKFLOW_FILE, buildLoomyWorkflow(LoomyScheduleTime(schedule.hour, schedule.minute)), "更新 Loomy 自动签到时间")
        } catch (e: Exception) {
            e.printStackTrace(); false
        }
    }

    fun fetchLoomySchedule(): ScheduleTime? {
        return try {
            val yml = api.readRepoFile(owner, repo, LOOMY_WORKFLOW_FILE) ?: return null
            val m = Regex("cron\\s*:\\s*['\"]?([0-9]+)\\s+([0-9]+)\\s+\\*\\s+\\*\\s+\\*").find(yml)
            if (m == null) return null
            val minute = m.groupValues[1].toIntOrNull() ?: return null
            val utcHour = m.groupValues[2].toIntOrNull() ?: return null
            val localHour = (utcHour + 8) % 24
            if (minute !in 0..59 || localHour !in 0..23) return null
            ScheduleTime(localHour, minute)
        } catch (e: Exception) { null }
    }

    /** 手动触发 Loomy 签到工作流（立即签到）。@return null 表示成功；否则返回错误信息。 */
    fun triggerLoomyNow(): String? {
        return try {
            api.triggerWorkflow(owner, repo, LOOMY_WORKFLOW_FILE, branch)
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "触发异常"
        }
    }

    /**
     * 上传 LobsterAI 账号凭证到 scripts/lobsterai_accounts.json。
     *
     * ⚠️ 必须**明文**上传（不加密）：云端 lobsterai_checkin_multi.py 直接读明文，
     * 没有解密逻辑。和 Loomy 一样，本渠道**不内嵌脚本** —— 云端脚本已在仓库里，
     * 只在 workflow 缺失时补 workflow，脚本缺失跳过以免覆盖云端版本。
     */
    fun uploadLobsteraiAccounts(accounts: List<UploadLobsteraiAccount>, merge: Boolean = true): String? {
        return try {
            val files = mutableMapOf<String, String>()
            files[LOBSTER_ACCOUNTS_FILE] = if (merge) mergeWithCloud(LOBSTER_ACCOUNTS_FILE, gson.toJson(accounts), listOf("user_id", "uid")) else gson.toJson(accounts)
            val wfExists = api.readRepoFile(owner, repo, LOBSTER_WORKFLOW_FILE) != null
            if (!wfExists) files[LOBSTER_WORKFLOW_FILE] = buildLobsteraiWorkflow(LobsteraiScheduleTime(11, 0))
            api.updateMultipleFiles(owner, repo, branch, files, "更新 LobsterAI 签到账号列表")
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "上传异常"
        }
    }

    fun uploadLobsteraiAll(accounts: List<UploadLobsteraiAccount>): String? {
        return try {
            val files = mutableMapOf<String, String>()
            files[LOBSTER_ACCOUNTS_FILE] = gson.toJson(accounts)
            files[LOBSTER_WORKFLOW_FILE] = buildLobsteraiWorkflow(LobsteraiScheduleTime(11, 0))
            api.updateMultipleFiles(owner, repo, branch, files, "同步 LobsterAI 签到账号")
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "上传异常"
        }
    }

    /** 更新 LobsterAI 签到时间（脚本缺失时**不**补 —— 云端已有脚本，避免覆盖）。 */
    fun updateLobsteraiSchedule(schedule: ScheduleTime): Boolean {
        return try {
            api.createOrUpdateFile(owner, repo, LOBSTER_WORKFLOW_FILE, buildLobsteraiWorkflow(LobsteraiScheduleTime(schedule.hour, schedule.minute)), "更新 LobsterAI 自动签到时间")
        } catch (e: Exception) {
            e.printStackTrace(); false
        }
    }

    fun fetchLobsteraiSchedule(): ScheduleTime? {
        return try {
            val yml = api.readRepoFile(owner, repo, LOBSTER_WORKFLOW_FILE) ?: return null
            val m = Regex("cron\\s*:\\s*['\"]?([0-9]+)\\s+([0-9]+)\\s+\\*\\s+\\*\\s+\\*").find(yml)
            if (m == null) return null
            val minute = m.groupValues[1].toIntOrNull() ?: return null
            val utcHour = m.groupValues[2].toIntOrNull() ?: return null
            val localHour = (utcHour + 8) % 24
            if (minute !in 0..59 || localHour !in 0..23) return null
            ScheduleTime(localHour, minute)
        } catch (e: Exception) { null }
    }

    /** 手动触发 LobsterAI 签到工作流（立即签到）。@return null 表示成功；否则返回错误信息。 */
    fun triggerLobsteraiNow(): String? {
        return try {
            api.triggerWorkflow(owner, repo, LOBSTER_WORKFLOW_FILE, branch)
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "触发异常"
        }
    }

    // ===== 豆包（字节） =====
    /** 上传豆包账号（明文 cookie，merge 按 uid）。签到脚本/SDK 已在云端，不内嵌覆盖。 */
    fun uploadDoubaoAccounts(accounts: List<UploadDoubaoAccount>, merge: Boolean = true): String? {
        return try {
            val files = mutableMapOf<String, String>()
            files[DOUBAO_ACCOUNTS_FILE] = if (merge)
                mergeWithCloud(DOUBAO_ACCOUNTS_FILE, gson.toJson(accounts), listOf("uid", "user_id"))
            else gson.toJson(accounts)
            val wfExists = api.readRepoFile(owner, repo, DOUBAO_WORKFLOW_FILE) != null
            if (!wfExists) files[DOUBAO_WORKFLOW_FILE] = buildDoubaoWorkflow(DoubaoScheduleTime(9, 0))
            api.updateMultipleFiles(owner, repo, branch, files, "更新 豆包 签到账号列表")
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "上传异常"
        }
    }

    fun uploadDoubaoAll(accounts: List<UploadDoubaoAccount>): String? {
        return try {
            val files = mutableMapOf<String, String>()
            files[DOUBAO_ACCOUNTS_FILE] = gson.toJson(accounts)
            files[DOUBAO_WORKFLOW_FILE] = buildDoubaoWorkflow(DoubaoScheduleTime(9, 0))
            api.updateMultipleFiles(owner, repo, branch, files, "同步 豆包 签到账号")
        } catch (e: Exception) { e.printStackTrace(); e.message ?: "上传异常" }
    }

    fun updateDoubaoSchedule(schedule: ScheduleTime): Boolean {
        return try {
            api.createOrUpdateFile(owner, repo, DOUBAO_WORKFLOW_FILE,
                buildDoubaoWorkflow(DoubaoScheduleTime(schedule.hour, schedule.minute)), "更新 豆包 自动签到时间")
        } catch (e: Exception) { e.printStackTrace(); false }
    }

    fun fetchDoubaoSchedule(): ScheduleTime? {
        return try {
            val yml = api.readRepoFile(owner, repo, DOUBAO_WORKFLOW_FILE) ?: return null
            val m = Regex("cron\\s*:\\s*['\"]?([0-9]+)\\s+([0-9]+)\\s+\\*\\s+\\*\\s+\\*").find(yml) ?: return null
            val minute = m.groupValues[1].toIntOrNull() ?: return null
            val utcHour = m.groupValues[2].toIntOrNull() ?: return null
            val localHour = (utcHour + 8) % 24
            if (minute !in 0..59 || localHour !in 0..23) null else ScheduleTime(localHour, minute)
        } catch (e: Exception) { null }
    }

    fun triggerDoubaoNow(): String? {
        return try { api.triggerWorkflow(owner, repo, DOUBAO_WORKFLOW_FILE, branch) }
        catch (e: Exception) { e.printStackTrace(); e.message ?: "触发异常" }
    }

    private fun buildDoubaoWorkflow(schedule: DoubaoScheduleTime): String {
        val cron = schedule.toUtcCron()
        return """
name: 豆包 自动签到

on:
  schedule:
    - cron: '${cron}'
  workflow_dispatch: {}

permissions:
  contents: write

jobs:
  checkin:
    runs-on: ubuntu-latest
    steps:
      - name: Checkout
        uses: actions/checkout@v4

      - name: Setup Python
        uses: actions/setup-python@v5
        with:
          python-version: '3.12'

      - name: 执行 豆包 多账号签到
        run: cd scripts && python doubao_checkin_multi.py
        env:
          GITHUB_TOKEN: ${'$'}{{ secrets.GITHUB_TOKEN }}
""".trimIndent()
    }

    // ===== 中国移动云盘（只同步账号，无签到 workflow） =====
    /** 上传云盘账号（明文 Basic 整串，merge 按 mobile/uid）。不建签到 workflow。 */
    fun uploadMcloudAccounts(accounts: List<UploadMcloudAccount>, merge: Boolean = true): String? {
        return try {
            val files = mutableMapOf<String, String>()
            files[MCLOUD_ACCOUNTS_FILE] = if (merge)
                mergeWithCloud(MCLOUD_ACCOUNTS_FILE, gson.toJson(accounts), listOf("mobile", "uid"))
            else gson.toJson(accounts)
            api.updateMultipleFiles(owner, repo, branch, files, "更新 中国移动云盘 账号列表")
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "上传异常"
        }
    }

    fun uploadMcloudAll(accounts: List<UploadMcloudAccount>): String? {
        return try {
            api.updateMultipleFiles(owner, repo, branch,
                mapOf(MCLOUD_ACCOUNTS_FILE to gson.toJson(accounts)), "同步 中国移动云盘 账号")
        } catch (e: Exception) { e.printStackTrace(); e.message ?: "上传异常" }
    }

    private fun buildLobsteraiWorkflow(schedule: LobsteraiScheduleTime): String {
        val cron = schedule.toUtcCron()
        return """
name: LobsterAI 自动签到

on:
  schedule:
    - cron: '${cron}'
  workflow_dispatch: {}

permissions:
  contents: write

jobs:
  checkin:
    runs-on: ubuntu-latest
    steps:
      - name: Checkout
        uses: actions/checkout@v4

      - name: Setup Python
        uses: actions/setup-python@v5
        with:
          python-version: '3.12'

      - name: 执行 LobsterAI 多账号签到
        run: cd scripts && python lobsterai_checkin_multi.py
        env:
          GITHUB_TOKEN: ${'$'}{{ secrets.GITHUB_TOKEN }}
""".trimIndent()
    }

    private fun buildLoomyWorkflow(schedule: LoomyScheduleTime): String {
        val cron = schedule.toUtcCron()
        return """
name: Loomy 自动签到

on:
  schedule:
    - cron: '${cron}'
  workflow_dispatch: {}

permissions:
  contents: write

jobs:
  checkin:
    runs-on: ubuntu-latest
    steps:
      - name: Checkout
        uses: actions/checkout@v4

      - name: Setup Python
        uses: actions/setup-python@v5
        with:
          python-version: '3.12'

      - name: 执行 Loomy 多账号签到
        run: cd scripts && python loomy_checkin_multi.py
        env:
          GITHUB_TOKEN: ${'$'}{{ secrets.GITHUB_TOKEN }}
""".trimIndent()
    }

    fun fetchWorkBuddySchedule(): ScheduleTime? {
        return try {
            val yml = api.readRepoFile(owner, repo, WB_WORKFLOW_FILE) ?: return null
            val m = Regex("cron\\s*:\\s*['\"]?([0-9]+)\\s+([0-9]+)\\s+\\*\\s+\\*\\s+\\*").find(yml)
            if (m == null) return null
            val minute = m.groupValues[1].toIntOrNull() ?: return null
            val utcHour = m.groupValues[2].toIntOrNull() ?: return null
            val localHour = (utcHour + 8) % 24
            if (minute !in 0..59 || localHour !in 0..23) return null
            ScheduleTime(localHour, minute)
        } catch (e: Exception) { null }
    }

    fun fetchSchedule(): ScheduleTime? {
        return try {
            val yml = api.readRepoFile(owner, repo, WORKFLOW_FILE) ?: return null
            val m = Regex("cron\\s*:\\s*['\"]?([0-9]+)\\s+([0-9]+)\\s+\\*\\s+\\*\\s+\\*").find(yml)
            if (m == null) return null
            val minute = m.groupValues[1].toIntOrNull() ?: return null
            val utcHour = m.groupValues[2].toIntOrNull() ?: return null
            val localHour = (utcHour + 8) % 24
            if (minute !in 0..59 || localHour !in 0..23) return null
            ScheduleTime(localHour, minute)
        } catch (e: Exception) { null }
    }

    /**
     * 手动触发 TRAE 签到工作流（立即签到）。
     * @return null 表示成功；否则返回错误信息字符串。
     */
    fun triggerTraeNow(): String? {
        return try {
            api.triggerWorkflow(owner, repo, WORKFLOW_FILE, branch)
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "触发异常"
        }
    }

    /**
     * 手动触发 WorkBuddy 签到工作流（立即签到）。
     * @return null 表示成功；否则返回错误信息字符串。
     */
    fun triggerWorkBuddyNow(): String? {
        return try {
            api.triggerWorkflow(owner, repo, WB_WORKFLOW_FILE, branch)
        } catch (e: Exception) {
            e.printStackTrace(); e.message ?: "触发异常"
        }
    }

    private fun buildWorkflow(schedule: ScheduleTime): String {
        val cron = schedule.toUtcCron()
        return """
name: TRAE 自动签到

on:
  schedule:
    - cron: '${cron}'
  workflow_dispatch: {}

permissions:
  contents: write

jobs:
  checkin:
    runs-on: ubuntu-latest
    steps:
      - name: Checkout
        uses: actions/checkout@v4

      - name: Setup Python
        uses: actions/setup-python@v5
        with:
          python-version: '3.12'

      - name: 执行多账号签到
        run: cd scripts && python trae_checkin_multi.py
        env:
          GITHUB_TOKEN: ${'$'}{{ secrets.GITHUB_TOKEN }}
""".trimIndent()
    }

    private fun buildWorkBuddyWorkflow(schedule: ScheduleTime): String {
        val cron = schedule.toUtcCron()
        return """
name: WorkBuddy 自动签到

on:
  schedule:
    - cron: '${cron}'
  workflow_dispatch: {}

permissions:
  contents: write

jobs:
  checkin:
    runs-on: ubuntu-latest
    steps:
      - name: Checkout
        uses: actions/checkout@v4

      - name: Setup Python
        uses: actions/setup-python@v5
        with:
          python-version: '3.12'

      - name: 执行 WorkBuddy 多账号签到
        run: cd scripts && python workbuddy_checkin_multi.py
        env:
          GITHUB_TOKEN: ${'$'}{{ secrets.GITHUB_TOKEN }}
""".trimIndent()
    }

    val SIGN_SCRIPT: String = """
#!/usr/bin/env python3
# -*- coding: utf-8 -*-
# TRAE 多账号每日签到。读取 trae_accounts.json，逐个账号执行签到，并把结果回写为 sign_logs.json。
import base64
import hashlib
import json
import os
import random
import struct
import sys
import time
import urllib.error
import urllib.request
import uuid

CHECKIN_HOST = "https://api.trae.cn"
AUTH_HOST = "https://api.trae.com.cn"
CLIENT_ID = "en1oxy7wnw8j9n"
CLIENT_SECRET = "-"
DEVICE_BRAND = "83DG"
DEVICE_TYPE = "windows"
OS_VERSION = "Windows 11 Pro"
IDE_VERSION = "0.1.43"
UG_MARKET_CLIENT = "VSCode 1.107.1"
UG_APP_VERSION = "0.1.45"
UG_USER_AGENT = "VSCode 1.107.1 (TRAE SOLO CN)"
ACCOUNTS_FILE = "trae_accounts.json"
LOG_FILE = "sign_logs.json"
REMOTE_LOG_FILE = "scripts/sign_logs.json"
REMOTE_ACCOUNTS_FILE = "scripts/trae_accounts.json"
MAX_LOGS = 500
TIMEOUT = 60

ALREADY_KEYWORDS = ("已签到", "已经签到", "明日再来", "今日已完成",
                    "已领取", "already", "checked")


def _post(url, body, headers):
    data = body.encode("utf-8")
    req = urllib.request.Request(url, data=data, headers=headers, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=TIMEOUT) as resp:
            raw = resp.read().decode("utf-8", "replace")
            return resp.status, _parse(raw), raw
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        return e.code, _parse(raw), raw
    except urllib.error.URLError as e:
        return 0, None, str(e.reason)


def _parse(raw):
    try:
        return json.loads(raw)
    except Exception:
        return None


def _first(obj, *keys):
    if not isinstance(obj, dict):
        return None
    for k in keys:
        if obj.get(k) is not None:
            return obj.get(k)
    return None


def _deep_find(obj, *keys, _depth=0):
    # 递归查找任意 key 的值并转成字符串（对齐原软件 LV1/l 的嵌套解析，兼容 data 不同层级）
    if _depth > 10 or obj is None:
        return ""
    if isinstance(obj, dict):
        for k in keys:
            v = obj.get(k)
            if v is not None and not isinstance(v, (dict, list)):
                return str(v)
        for v in obj.values():
            r = _deep_find(v, *keys, _depth=_depth + 1)
            if r != "":
                return r
    elif isinstance(obj, list):
        for v in obj:
            r = _deep_find(v, *keys, _depth=_depth + 1)
            if r != "":
                return r
    return ""


def fetch_credit_remain(access_token, uid, device_id):
    # 对齐原软件 Ld2/t.b()：调 pay/ide_user_ent_usage，返回 (可用剩余, 总量) 或 None。
    # 官方 App 的"积分"即此可用额度：剩余 = total_amount - consumed_amount。
    try:
        code, obj, raw = _post(CHECKIN_HOST + "/trae/api/v2/pay/ide_user_ent_usage", "{}", _checkin_headers(access_token, uid, device_id))
        if code not in (200, 201) or obj is None:
            return None
        summary = obj.get("usage_summary") or {}
        total = summary.get("total_amount")
        consumed = summary.get("consumed_amount")
        if not isinstance(total, (int, float)) or not isinstance(consumed, (int, float)):
            return None
        return (int(total - consumed), int(total))
    except Exception:
        return None


def _credits_suffix(before, after):
    # 把签到前后"可用额度"拼成日志后缀：before/after 为 (剩余, 总量) 或 None
    def fmt(q):
        if not q:
            return None
        remain, total = q
        return "%d/%d" % (remain, total)

    b = fmt(before)
    a = fmt(after)
    if b is None and a is None:
        return ""
    if b is None:
        return "（积分 剩余 " + a + "）"
    if a is None:
        return "（积分 剩余 " + b + "）"
    try:
        d = after[0] - before[0]
    except Exception:
        d = 0
    if d > 0:
        return "（积分 " + b + " → " + a + " +" + str(d) + "）"
    if d < 0:
        return "（积分 " + b + " → " + a + " " + str(d) + "）"
    return "（积分 剩余 " + a + "）"


def _is_auth_error_msg(msg):
    # TRAE 服务端对无效/过期 token 的典型提示（code 1001 + 认证类文案 = 凭证失效，不是"已签到"）
    return any(k in msg for k in ("authenticate", "unauthorized", "invalid token", "not able"))


def _is_auth_error(obj):
    # 判断响应是否为"凭证失效"：code 1001 且 checked_in 不为 true 且文案含认证失败特征
    if not isinstance(obj, dict):
        return False
    if _first(obj, "code") != 1001:
        return False
    data = obj.get("data") or obj.get("result") or obj.get("Result") or obj
    if isinstance(data, dict) and (data.get("checked_in") is True or data.get("checkedIn") is True):
        return False
    return _is_auth_error_msg(str(_first(obj, "message", "msg") or "").lower())


def _is_checked_in(obj):
    if not isinstance(obj, dict):
        return False
    data = obj.get("data") or obj.get("result") or obj.get("Result") or obj
    if isinstance(data, dict):
        for k in ("checked_in", "checkedIn"):
            if isinstance(data.get(k), bool) and data.get(k) is True:
                return True
    msg = str(_first(obj, "message", "msg", "data") or "").lower()
    if _first(obj, "code") == 1001:
        # code 1001 也可能是"凭证失效"（认证失败），不能算已签到
        return not _is_auth_error_msg(msg)
    return any(k.lower() in msg for k in ALREADY_KEYWORDS)


def _is_success(obj):
    if not isinstance(obj, dict):
        return False
    code = _first(obj, "code")
    success = _first(obj, "success")
    status = _first(obj, "status")
    if code in (0, 200):
        return True
    if isinstance(success, bool) and success is True:
        return True
    if isinstance(status, str) and status.lower() == "success":
        return True
    return False


def _generate_device_id():
    # 对齐原软件 d2/x.e()：15 位随机纯数字，范围 100000000000000 ~ 999999999999999
    return str(100000000000000 + random.randrange(0, 900000000000000))


def _is_valid_device_id(value):
    # 对齐原软件 d2/x.a()：14~20 位纯数字
    if not value:
        return False
    if not (14 <= len(value) <= 20):
        return False
    return value.isdigit()


def exchange_token(refresh_token):
    body = json.dumps({
        "ClientID": CLIENT_ID, "RefreshToken": refresh_token,
        "ClientSecret": CLIENT_SECRET, "UserID": "",
    })
    headers = {"Content-Type": "application/json", "Accept": "application/json",
                "User-Agent": "Trae/" + IDE_VERSION}
    code, obj, raw = _post(AUTH_HOST + "/cloudide/api/v3/trae/oauth/ExchangeToken", body, headers)
    if obj is None:
        raise SystemExit("[错误] ExchangeToken 响应无法解析: " + raw[:200])
    result = obj.get("Result") or obj.get("result") or obj
    token = (result.get("Token") or "").strip()
    if not token:
        raise SystemExit("[错误] refreshToken 可能已失效，需重新登录获取")
    new_refresh = (result.get("RefreshToken") or "").strip() or refresh_token
    return token, new_refresh


def _decrypt_token(token):
    # AES-256-GCM 解密云端凭证（App 用 SIGN_KEY 加密上传）；无 v1: 前缀视为明文（兼容旧数据）
    try:
        if not token or not str(token).startswith("v1:"):
            return token
        key = os.environ.get("SIGN_KEY", "")
        if not key:
            raise SystemExit("[错误] 未配置 SIGN_KEY 加密密钥（请在 GitHub Actions Secrets 配置），无法解密凭证")
        import base64 as _b64
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        raw = _b64.b64decode(str(token)[3:])
        if len(raw) < 28:
            return token
        iv = raw[:12]
        data = raw[12:]  # 密文 + GCM tag
        return AESGCM(_b64.b64decode(key)).decrypt(iv, data, None).decode("utf-8")
    except SystemExit:
        raise
    except Exception:
        return token


def _encrypt_token(token):
    # 回写凭证时用 SIGN_KEY 加密（与 App 端一致：v1:base64(iv+ciphertext_with_tag)）
    try:
        if not token:
            return token
        key = os.environ.get("SIGN_KEY", "")
        if not key:
            return token
        import base64 as _b64
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        iv = os.urandom(12)
        ct = AESGCM(_b64.b64decode(key)).encrypt(iv, token.encode("utf-8"), None)
        return "v1:" + _b64.b64encode(iv + ct).decode("ascii")
    except Exception:
        return token


def fetch_screen_name(access_token):
    # 对齐原软件 LC1/b.u() 的 GetUserInfo：获取真实用户名（ScreenName）
    # 返回用户名；失败返回空字符串
    try:
        body = json.dumps({"ReqSource": "IDE", "IDEVersion": IDE_VERSION})
        headers = {
            "Content-Type": "application/json", "Accept": "application/json",
            "User-Agent": "Trae/" + IDE_VERSION,
            "X-Cloudide-Token": access_token,
        }
        code, obj, raw = _post(AUTH_HOST + "/cloudide/api/v3/trae/GetUserInfo", body, headers)
        if obj is None:
            return ""
        result = obj.get("Result") or obj.get("result") or obj
        name = str(result.get("ScreenName") or result.get("screenName") or "").strip()
        # 简单清理：去掉 %XX 形式的 URL 编码
        if "%" in name:
            try:
                from urllib.parse import unquote
                name = unquote(name)
            except Exception:
                pass
        return name
    except Exception:
        return ""


def seeded_stream(uid, salt, nbytes):
    prefix = ("%s:%s" % (salt, uid)).encode("utf-8")
    out = b""
    counter = 0
    while len(out) < nbytes:
        out += hashlib.sha256(prefix + struct.pack(">I", counter)).digest()
        counter += 1
    return out[:nbytes]


def device_id_for(uid):
    if not uid:
        return ""
    return "".join(str(b % 10) for b in seeded_stream(uid, "devid", 16)[:15])


def market_user_id_for(uid):
    if not uid:
        return ""
    raw = bytearray(seeded_stream(uid, "market", 16))
    raw[6] = (raw[6] & 0x0F) | 0x40
    raw[8] = (raw[8] & 0x3F) | 0x80
    h = raw.hex()
    return "%s-%s-%s-%s-%s" % (h[0:8], h[8:12], h[12:16], h[16:20], h[20:32])


def session_id_for(uid):
    if not uid:
        return ""
    return seeded_stream(uid, "sess", 32).hex()


def _checkin_headers(access_token, uid, device_id):
    # 逐条对齐 TraeUpstream.ug()：VSCode 伪装 + 三个由 uid 派生的 ID
    return {
        "Authorization": "Cloud-IDE-JWT " + access_token,
        "Accept": "*/*",
        "Content-Type": "application/json",
        "User-Agent": UG_USER_AGENT,
        "X-Market-Client-Id": UG_MARKET_CLIENT,
        "X-Market-User-Id": market_user_id_for(uid),
        "X-Device-Id": device_id or device_id_for(uid),
        "Vscode-Sessionid": session_id_for(uid),
        "X-Lgw-Req-Sdk-Type": "3",
        "Package-Type": "stable_cn",
        "X-Lscbd-Aid": "787976",
        "X-Lscbd-Platform": "windows",
        "App-Version": UG_APP_VERSION,
        "X-Tt-Trace-Id": "00-" + uuid.uuid4().hex[:16] + "-01",
        "X-Request-Id": str(uuid.uuid4()),
        "Sec-Fetch-Dest": "empty",
        "Sec-Fetch-Mode": "no-cors",
        "Sec-Fetch-Site": "none",
        "X-User-Region": "CN",
    }


def checkin_status(access_token, uid, device_id):
    _, obj, _ = _post(CHECKIN_HOST + "/trae/api/v2/ug/checkin_credits/status", "{}", _checkin_headers(access_token, uid, device_id))
    return obj


def checkin_claim(access_token, uid, device_id):
    return _post(CHECKIN_HOST + "/trae/api/v2/ug/checkin_credits/claim", "{}", _checkin_headers(access_token, uid, device_id))


def _attempt_checkin(access_token, uid, device_id):
    # 返回 (status, desc, credits_before)：status 为 success / already / auth_fail / fail
    # credits_before 为签到前 status 响应里的积分（可能为空字符串）
    status_obj = checkin_status(access_token, uid, device_id)
    credits_before = _deep_find(status_obj, "credits")
    if _is_auth_error(status_obj):
        # 凭证失效（token 过期）：交由 sign_one 换新 token 重试，不要误判为已签到
        return "auth_fail", "凭证已失效", credits_before
    if _is_checked_in(status_obj):
        return "already", "今日已签到", credits_before

    code, obj, raw = checkin_claim(access_token, uid, device_id)
    if _first(obj, "code") == 9074:
        time.sleep(8)
        code, obj, raw = checkin_claim(access_token, uid, device_id)

    if _is_success(obj):
        return "success", "签到成功", credits_before
    if _is_auth_error(obj):
        return "auth_fail", "凭证已失效", credits_before
    if _is_checked_in(obj):
        return "already", "今日已签到", credits_before
    return "fail", "失败(HTTP " + str(code) + "): " + raw[:200], credits_before


def sign_one(acc):
    # 返回 (状态, 描述)：status 为 success / already / fail
    # 描述会附带积分变化（签到前/后 status 响应里的 credits 字段）
    label = acc.get("label", "账号")
    access_token = _decrypt_token((acc.get("accessToken") or "").strip())
    refresh_token = _decrypt_token((acc.get("refreshToken") or "").strip())
    uid = (acc.get("uid") or "").strip()
    device_id = (acc.get("deviceId") or "").strip()

    if not access_token and not refresh_token:
        return "fail", label + ": 缺少 access/refresh token"

    # 对齐原软件 d2/C0482C.g()：deviceId 需 14~20 位纯数字，否则重新生成 15 位并回写
    if not _is_valid_device_id(device_id):
        device_id = _generate_device_id()
        acc["deviceId"] = device_id

    try:
        # accessToken 缺失：先换新 token 再签到
        if not access_token:
            access_token, refresh_token = exchange_token(refresh_token)
            acc["accessToken"] = access_token
            acc["refreshToken"] = refresh_token

        # 账号名优化：label 还是自动生成的"账号X"时，用 GetUserInfo 的真实用户名替换
        # （更新会随 push_accounts 回写本地与 GitHub，下次运行起日志直接显示用户名）
        if label.startswith("账号"):
            try:
                sn = fetch_screen_name(access_token)
                if sn:
                    acc["label"] = sn
                    label = sn
            except Exception:
                pass

        # 签到前查可用额度（官方 App 的"积分"）
        credits_before = fetch_credit_remain(access_token, uid, device_id)

        status, desc, checkin_credits = _attempt_checkin(access_token, uid, device_id)

        # 首签失败或凭证失效且还有 refreshToken：很可能 accessToken 已过期，换新后重试一次
        if status in ("fail", "auth_fail") and refresh_token:
            try:
                access_token, refresh_token = exchange_token(refresh_token)
                acc["accessToken"] = access_token
                acc["refreshToken"] = refresh_token
                status, desc, checkin_credits = _attempt_checkin(access_token, uid, device_id)
            except SystemExit:
                pass  # 换 token 失败，保留首次结果

        # 凭证失效（换 token 后仍认证失败）：明确提示重新登录，App 会显示登录态失效横幅。
        # 注意：sign_one 末尾会统一拼接 label，这里不要再加 label，避免"M: M:"重复
        if status == "auth_fail":
            status = "fail"
            desc = "凭证已失效，需重新登录"

        # 签到成功：显示本次领取的签到积分（status 响应的 credits，每日固定）
        credits_after = None
        earned = 0
        if status == "success":
            try:
                c = str(checkin_credits or "")
                if c.isdigit() and int(c) > 0:
                    earned = int(c)
                    desc = "签到成功，领取 +%s 积分" % c
            except Exception:
                pass
            # 重查一次可用额度，得出本次变化
            try:
                credits_after = fetch_credit_remain(access_token, uid, device_id)
            except Exception:
                credits_after = None

        return status, label + ": " + desc + _credits_suffix(credits_before, credits_after), earned
    except SystemExit as e:
        return "fail", label + ": " + str(e)
    except Exception as e:
        return "fail", label + ": 异常 " + str(e)


def push_logs(entries):
    # 把本次签到结果回写到仓库 sign_logs.json（用 GITHUB_TOKEN）。
    # 注意：TRAE/WorkBuddy 同时触发会并发写同一日志文件，409 冲突重试时
    # 必须重新读取最新内容再合并（不能沿用旧内容，否则会覆盖对方刚写入的日志）。
    try:
        repo = os.environ.get("GITHUB_REPOSITORY", "")
        token = os.environ.get("GITHUB_TOKEN", "")
        if not repo or "/" not in repo or not token:
            print("[日志] 未配置 GITHUB_TOKEN，跳过日志回写")
            return
        owner, reponame = repo.split("/", 1)
        url = "https://api.github.com/repos/" + owner + "/" + reponame + "/contents/" + REMOTE_LOG_FILE

        for attempt in range(3):
            # 读取最新内容与 sha（每次重试都重新读，避免覆盖并发写入的日志）
            latest, sha = [], None
            try:
                req = urllib.request.Request(url, headers={"Authorization": "Bearer " + token, "Accept": "application/vnd.github+json"})
                with urllib.request.urlopen(req, timeout=30) as resp:
                    obj = json.loads(resp.read().decode("utf-8", "replace"))
                    sha = obj.get("sha")
                    latest = json.loads(base64.b64decode(obj.get("content", "")).decode("utf-8", "replace")) if obj.get("content") else []
                if not isinstance(latest, list):
                    latest = []
            except Exception:
                latest, sha = [], None

            logs = entries + latest
            logs = logs[:MAX_LOGS]
            b64 = base64.b64encode(json.dumps(logs, ensure_ascii=False).encode("utf-8")).decode("ascii")
            data = {"message": "update sign logs", "content": b64}
            if sha:
                data["sha"] = sha
            req = urllib.request.Request(
                url,
                data=json.dumps(data).encode("utf-8"),
                headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"},
                method="PUT")
            try:
                with urllib.request.urlopen(req, timeout=30) as resp:
                    print("[Log] 已回写 " + str(len(entries)) + " 条签到日志到 GitHub")
                    return
            except urllib.error.HTTPError as e:
                if e.code == 409 and attempt < 2:
                    time.sleep(2 * (attempt + 1))  # 冲突：等对方写完，重新读最新内容再合并
                    continue
                raise
    except Exception as e:
        print("[Log] 回写失败: " + str(e))

def push_accounts(accounts):
    # 纠正 deviceId / 刷新 token 后，把最新账号凭证回写到仓库 trae_accounts.json（用 GITHUB_TOKEN）。
    try:
        repo = os.environ.get("GITHUB_REPOSITORY", "")
        token = os.environ.get("GITHUB_TOKEN", "")
        if not repo or "/" not in repo or not token:
            print("[日志] 未配置 GITHUB_TOKEN，跳过账号回写")
            return
        owner, reponame = repo.split("/", 1)

        out = []
        for a in accounts:
            b = dict(a)
            b["accessToken"] = _encrypt_token(b.get("accessToken") or "")
            b["refreshToken"] = _encrypt_token(b.get("refreshToken") or "")
            out.append(b)
        content = json.dumps(out, ensure_ascii=False, indent=2)
        b64 = base64.b64encode(content.encode("utf-8")).decode("ascii")
        url = "https://api.github.com/repos/" + owner + "/" + reponame + "/contents/" + REMOTE_ACCOUNTS_FILE

        sha = None
        try:
            req = urllib.request.Request(url, headers={"Authorization": "Bearer " + token, "Accept": "application/vnd.github+json"})
            with urllib.request.urlopen(req, timeout=30) as resp:
                obj = json.loads(resp.read().decode("utf-8", "replace"))
                sha = obj.get("sha")
        except Exception:
            sha = None

        data = {"message": "refresh trae tokens", "content": b64}
        if sha:
            data["sha"] = sha
        req = urllib.request.Request(
            url,
            data=json.dumps(data).encode("utf-8"),
            headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"},
            method="PUT")
        with urllib.request.urlopen(req, timeout=30) as resp:
            print("[日志] 已回写最新账号凭证到 GitHub")
    except Exception as e:
        print("[日志] 账号回写失败: " + str(e))


def _wx_config():
    # 微信 ClawBot 推送配置：开关 + SPT 由 App 同步到 scripts/wxpusher_config.json
    try:
        with open("wxpusher_config.json", "r", encoding="utf-8") as f:
            cfg = json.load(f)
        return bool(cfg.get("enabled", False)), str(cfg.get("spt") or "").strip()
    except Exception:
        return False, ""


def push_wxpusher(entries):
    # 可选功能：把本次签到结果推送到微信 ClawBot / WxPusher 客户端（极简推送 SPT）。
    # 开关与 SPT 都来自 scripts/wxpusher_config.json（App「设置-签到信息推送」里开启保存，
    # SPT 随仓库同步，换设备登录后自动显示）。
    enabled, spt = _wx_config()
    if not enabled or not spt:
        print("[推送] 未开启微信推送（App「设置-签到信息推送」开启并填写 SPT 后生效），跳过")
        return
    t = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime())
    source = "手动触发" if os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch" else "云端自动运行"
    lines = [
        "<p><b>⏰ 时间：</b>%s</p>" % t,
        "<p><b>🔔 来源：</b>%s</p>" % source,
        "<p><b>🧩 平台：</b>TRAE</p>",
        "<h3 style='margin:8px 0 4px'>账号明细</h3>",
    ]
    ok = already = fail = 0
    for e in entries:
        label = e.get("account") or "账号"
        result = e.get("result") or ""
        earned = e.get("earned") or 0
        if result == "成功":
            ok += 1
            if earned > 0:
                line = "✅ %s：签到成功，领取 <b>+%d</b> 积分" % (label, earned)
            else:
                line = "✅ %s：签到成功（未领取到积分）" % label
        elif result == "已签到":
            already += 1
            line = "🔁 %s：今日已签到，未领到积分" % label
        else:
            fail += 1
            detail = (e.get("detail") or "").strip()
            line = "❌ %s：签到失败%s" % (label, ("（" + detail[:100] + "）") if detail else "")
        lines.append("<p style='margin:2px 0'>%s</p>" % line)
    lines.append("<p style='margin-top:6px'><b>汇总：</b>成功 %d · 已签到 %d · 失败 %d</p>" % (ok, already, fail))
    html = "<h2>📮 TRAE 签到报告</h2>" + "".join(lines)
    summary = "TRAE 签到：成功 %d，已签到 %d，失败 %d" % (ok, already, fail)
    body = json.dumps({
        "content": html, "summary": summary[:100],
        "contentType": 2, "spt": spt,
    }).encode("utf-8")
    req = urllib.request.Request(
        "https://wxpusher.zjiecode.com/api/send/message/simple-push",
        data=body, headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            obj = json.loads(resp.read().decode("utf-8", "replace"))
        print("[推送] WxPusher code=%s msg=%s" % (obj.get("code"), obj.get("msg")))
    except Exception as e:
        print("[推送] WxPusher 调用失败: " + str(e))


def main():
    try:
        with open(ACCOUNTS_FILE, "r", encoding="utf-8") as f:
            accounts = json.load(f)
    except Exception as e:
        print("[错误] 读取 " + ACCOUNTS_FILE + " 失败: " + str(e))
        sys.exit(1)

    if not isinstance(accounts, list) or len(accounts) == 0:
        print("[提示] 没有账号，跳过")
        return

    print("[信息] 共处理 " + str(len(accounts)) + " 个账号")
    original_content = json.dumps(accounts, ensure_ascii=False, sort_keys=True)
    ok = 0
    already = 0
    fail = 0
    entries = []
    now = int(time.time() * 1000)
    for acc in accounts:
        status, desc, earned = sign_one(acc)
        print("[日志] " + desc)
        label = acc.get("label", "账号")
        if status == "already":
            result = "已签到"
            already += 1
        elif status == "success":
            result = "成功"
            ok += 1
        else:
            result = "失败"
            fail += 1
        source = "手动" if os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch" else "自动"
        entries.append({"time": now, "account": label, "uid": acc.get("uid", ""),
                        "result": result, "detail": desc, "platform": "TRAE",
                        "source": source, "earned": earned})

    # 若纠正了 deviceId 或刷新了 token，把最新账号写回本地与 GitHub，供下次运行使用
    if json.dumps(accounts, ensure_ascii=False, sort_keys=True) != original_content:
        try:
            with open(ACCOUNTS_FILE, "w", encoding="utf-8") as f:
                json.dump(accounts, f, ensure_ascii=False, indent=2)
        except Exception as e:
            print("[日志] 本地写回账号失败: " + str(e))
        push_accounts(accounts)

    print("[结果] 成功 {0}，已签到 {1}，失败 {2}，共 {3}".format(ok, already, fail, len(accounts)))
    push_logs(entries)
    # 微信 ClawBot 推送（可选，默认关闭；失败不影响签到结果）
    try:
        push_wxpusher(entries)
    except Exception as e:
        print("[推送] 异常: " + str(e))
    sys.exit(0 if (ok + already) == len(accounts) else 1)


if __name__ == "__main__":
    main()
""".trimIndent()

    val WB_SIGN_SCRIPT: String = """
#!/usr/bin/env python3
# -*- coding: utf-8 -*-
# WorkBuddy/CodeBuddy 多账号每日签到。读取 workbuddy_accounts.json，并把结果回写 sign_logs.json。
import base64
import json
import os
import sys
import time
import urllib.error
import urllib.request

ACCOUNTS_FILE = "workbuddy_accounts.json"
TIMEOUT = 60
LOG_FILE = "sign_logs.json"
REMOTE_LOG_FILE = "scripts/sign_logs.json"
REMOTE_ACCOUNTS_FILE = "scripts/workbuddy_accounts.json"
MAX_LOGS = 500

ALREADY_KEYWORDS = ("已签到", "已经签到", "already", "checked", "明天再来", "明日再来")


def _host(domain):
    d = (domain or "").lower()
    if "workbuddy.ai" in d or d == "workbuddy.ai":
        return "https://www.workbuddy.ai"
    return "https://www.codebuddy.cn"


def _post(url, body, headers):
    data = body.encode("utf-8")
    req = urllib.request.Request(url, data=data, headers=headers, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=TIMEOUT) as resp:
            raw = resp.read().decode("utf-8", "replace")
            return resp.status, _parse(raw), raw
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        return e.code, _parse(raw), raw
    except urllib.error.URLError as e:
        return 0, None, str(e.reason)


def _parse(raw):
    try:
        return json.loads(raw)
    except Exception:
        return None


def _get(url, headers):
    req = urllib.request.Request(url, headers=headers, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=TIMEOUT) as resp:
            raw = resp.read().decode("utf-8", "replace")
            return resp.status, _parse(raw), raw
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        return e.code, _parse(raw), raw
    except urllib.error.URLError as e:
        return 0, None, str(e.reason)


def _first(obj, *keys):
    if not isinstance(obj, dict):
        return None
    for k in keys:
        if obj.get(k) is not None:
            return obj.get(k)
    return None


def _deep_find(obj, *keys, _depth=0):
    # 递归查找任意 key 的字符串值（对齐原软件 LV1/l.s()：兼容 data 嵌套不同层级）
    if _depth > 10 or obj is None:
        return ""
    if isinstance(obj, dict):
        for k in keys:
            v = obj.get(k)
            if v is not None and not isinstance(v, (dict, list)):
                return str(v)
        for v in obj.values():
            r = _deep_find(v, *keys, _depth=_depth + 1)
            if r != "":
                return r
    elif isinstance(obj, list):
        for v in obj:
            r = _deep_find(v, *keys, _depth=_depth + 1)
            if r != "":
                return r
    return ""


def _first_location_id(obj, _depth=0):
    # 递归找 locations 列表，返回第一个元素的 id（对齐原软件 config 响应解析）
    if _depth > 10 or obj is None:
        return ""
    if isinstance(obj, dict):
        v = obj.get("locations")
        if isinstance(v, list) and v:
            first = v[0]
            if isinstance(first, dict):
                return str(first.get("id") or _deep_find(first, "id") or "")
        for x in obj.values():
            r = _first_location_id(x, _depth=_depth + 1)
            if r:
                return r
    elif isinstance(obj, list):
        for x in obj:
            r = _first_location_id(x, _depth=_depth + 1)
            if r:
                return r
    return ""


def _deep_find_list(obj, key, _depth=0):
    # 递归查找任意 key 的数组值（对齐原软件 get-user-resource 的 Response.Data.Accounts 解析）
    if _depth > 10 or obj is None:
        return []
    if isinstance(obj, dict):
        v = obj.get(key)
        if isinstance(v, list):
            return v
        for x in obj.values():
            r = _deep_find_list(x, key, _depth=_depth + 1)
            if r:
                return r
    elif isinstance(obj, list):
        for x in obj:
            r = _deep_find_list(x, key, _depth=_depth + 1)
            if r:
                return r
    return []


def _wb_quota(acc, access_token, host):
    # 对齐原软件 La2/b.F() 的 get-user-resource：查询周期额度/额度包
    # 返回 (周期剩余合计, 周期总额合计)；查询失败返回 None
    try:
        now_ms = int(time.time() * 1000)
        fmt = lambda t: time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(t / 1000))
        body = json.dumps({
            "PageNumber": 1, "PageSize": 100, "ProductCode": "p_tcaca",
            "Status": [0, 3],
            "PackageEndTimeRangeBegin": fmt(now_ms),
            "PackageEndTimeRangeEnd": fmt(now_ms + 3185136000000),
        })
        code, obj, raw = _post(host + "/v2/billing/meter/get-user-resource", body, _checkin_headers(acc, access_token, host))
        if code not in (200, 201):
            return None
        accounts = _deep_find_list(obj, "Accounts")
        if not accounts:
            return None
        remain = 0
        size = 0
        for a in accounts:
            if not isinstance(a, dict):
                continue
            r = a.get("CycleCapacityRemain")
            s = a.get("CycleCapacitySize")
            if isinstance(r, (int, float)):
                remain += int(r)
            if isinstance(s, (int, float)):
                size += int(s)
        if remain == 0 and size == 0:
            return None
        return (remain, size)
    except Exception:
        return None


def _quota_suffix(before, after):
    # 把签到前后额度拼成日志后缀，如 "（额度 80/100 → 85/100 +5）"
    def fmt(q):
        if not q:
            return None
        remain, size = q
        if size:
            return "%d/%d" % (remain, size)
        return str(remain)

    b = fmt(before)
    a = fmt(after)
    if b is None and a is None:
        return ""
    if b is None:
        return "（当前额度: " + a + "）"
    if a is None:
        return "（当前额度: " + b + "）"
    try:
        d = after[0] - before[0]
    except Exception:
        d = 0
    if d > 0:
        return "（额度 " + b + " → " + a + " +" + str(d) + "）"
    if d < 0:
        return "（额度 " + b + " → " + a + " " + str(d) + "）"
    return "（额度: " + a + "）"


def _is_auth_error_msg(msg):
    # 认证失败（token 过期/无效）的典型提示：这类响应不是"已签到"
    return any(k in msg for k in ("authenticate", "unauthorized", "invalid token", "not able"))


def _is_checked_in(obj):
    if not isinstance(obj, dict):
        return False
    if _first(obj, "code") in (10001, 1001):
        # 若文案是认证失败，不能算已签到（避免 token 失效被误判为已签到而不刷新）
        msg = str(_first(obj, "message", "msg") or "").lower()
        if _is_auth_error_msg(msg):
            return False
        return True
    msg = str(_first(obj, "message", "msg", "data") or "").lower()
    return any(k.lower() in msg for k in ALREADY_KEYWORDS)


def _is_success(obj):
    if not isinstance(obj, dict):
        return False
    return _first(obj, "code") in (0, 200)


def _decrypt_token(token):
    # AES-256-GCM 解密云端凭证（App 用 SIGN_KEY 加密上传）；无 v1: 前缀视为明文（兼容旧数据）
    try:
        if not token or not str(token).startswith("v1:"):
            return token
        key = os.environ.get("SIGN_KEY", "")
        if not key:
            raise SystemExit("[错误] 未配置 SIGN_KEY 加密密钥（请在 GitHub Actions Secrets 配置），无法解密凭证")
        import base64 as _b64
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        raw = _b64.b64decode(str(token)[3:])
        if len(raw) < 28:
            return token
        iv = raw[:12]
        data = raw[12:]
        return AESGCM(_b64.b64decode(key)).decrypt(iv, data, None).decode("utf-8")
    except SystemExit:
        raise
    except Exception:
        return token


def _encrypt_token(token):
    try:
        if not token:
            return token
        key = os.environ.get("SIGN_KEY", "")
        if not key:
            return token
        import base64 as _b64
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        iv = os.urandom(12)
        ct = AESGCM(_b64.b64decode(key)).encrypt(iv, token.encode("utf-8"), None)
        return "v1:" + _b64.b64encode(iv + ct).decode("ascii")
    except Exception:
        return token


def refresh_token(acc):
    access = acc.get("accessToken") or ""
    refresh = acc.get("refreshToken") or ""
    enterprise = acc.get("enterpriseId") or ""
    domain = acc.get("domain") or ""
    headers = {
        "Content-Type": "application/json", "Accept": "application/json",
        "User-Agent": "CLI/2.63.2 CodeBuddy/2.63.2",
        "Authorization": "Bearer " + access,
        "X-Refresh-Token": refresh,
        "X-Auth-Refresh-Source": "workbuddy",
    }
    if enterprise: headers["X-Enterprise-Id"] = enterprise
    code, obj, raw = _post("https://copilot.tencent.com/v2/plugin/auth/token/refresh", "{}", headers)
    if obj is None:
        return None
    data = obj.get("data") or obj
    new_access = (data.get("accessToken") or data.get("access_token") or "").strip()
    new_refresh = (data.get("refreshToken") or data.get("refresh_token") or "").strip() or refresh
    new_domain = (data.get("domain") or "").strip() or domain
    if not new_access:
        return None
    return {"accessToken": new_access, "refreshToken": new_refresh, "domain": new_domain}


def _checkin_headers(acc, access_token, host):
    # 对齐原软件 La2/b.p() 的完整请求头
    uid = acc.get("uid") or ""
    enterprise = acc.get("enterpriseId") or ""
    domain = acc.get("domain") or ""
    h = {
        "Content-Type": "application/json", "Accept": "application/json",
        "Accept-Encoding": "identity",
        "User-Agent": "CLI/2.63.2 CodeBuddy/2.63.2",
        "Authorization": "Bearer " + access_token,
        "X-Requested-With": "XMLHttpRequest",
        "Origin": host,
        "Referer": host + "/",
        "X-Product": "SaaS",
    }
    if uid: h["X-User-Id"] = uid
    if enterprise:
        h["X-Enterprise-Id"] = enterprise
        h["X-Tenant-Id"] = enterprise   # 对齐原软件：X-Tenant-Id 的值 = enterpriseId
    if domain: h["X-Domain"] = domain
    return h


def _apply_refresh(acc):
    # 用 refreshToken 换取新 token，并把最新凭证写回 acc（accessToken/refreshToken/domain）。
    refreshed = refresh_token(acc)
    if refreshed is None:
        return None
    acc["accessToken"] = refreshed["accessToken"]
    acc["refreshToken"] = refreshed["refreshToken"]
    if refreshed["domain"]:
        acc["domain"] = refreshed["domain"]
    return refreshed


def _do_checkin(acc, access_token, host):
    return _post(host + "/v2/billing/meter/daily-checkin", "{}", _checkin_headers(acc, access_token, host))


def travel_checkin(acc, access_token, host):
    # 对齐原软件 La2/b.e() 的旅行任务流程（buddy/travel）：
    #   status(GET) -> state:
    #     arrived            -> claim(POST) 领取旅行礼物
    #     idle               -> config(GET) 取 locations -> depart(POST {"location_id": id}) 派 Buddy 出发
    #     daily_limit_reached -> 今日已达上限
    # 返回 (状态, 描述)：success / already / fail / skip（功能未开放）
    label = acc.get("label", "WorkBuddy")
    headers = _checkin_headers(acc, access_token, host)
    try:
        # 1. 查询旅行状态
        code, obj, raw = _get(host + "/buddy/travel/status", headers)
        if code == 404:
            # 该旅行接口当前线上不存在（原版有该功能但服务端无此路由）：
            # 优雅跳过，不污染签到日志
            return "skip", label + ": 旅行功能未开放"
        if code not in (200, 201):
            return "fail", label + ": 旅行状态查询失败(HTTP " + str(code) + "): " + raw[:150]
        state = _deep_find(obj, "state").lower()
        if state == "daily_limit_reached":
            return "already", label + ": 今日旅行已达上限"
        if state == "arrived":
            # 2. 领取旅行礼物
            code, obj, raw = _post(host + "/buddy/travel/claim", "{}", headers)
            if code in (200, 201) and _is_success(obj):
                credit = _deep_find(obj, "credit", "reward_credit")
                msg = "已领旅行礼物"
                if credit not in ("", "0"):
                    msg += " +" + credit
                return "success", label + ": " + msg
            if _is_checked_in(obj) or "已领" in str(_deep_find(obj, "message", "msg") or ""):
                return "already", label + ": 今日已领旅行礼物"
            return "fail", label + ": 领取旅行礼物失败(HTTP " + str(code) + "): " + raw[:150]
        if state == "idle":
            # 3. 查询可出发地点
            code, obj, raw = _get(host + "/buddy/travel/config", headers)
            if code not in (200, 201):
                return "fail", label + ": 旅行配置查询失败(HTTP " + str(code) + "): " + raw[:150]
            loc_id = _first_location_id(obj)
            if not loc_id:
                return "fail", label + ": 没有可出发的旅行地点"
            # 4. 派 Buddy 出发
            body = json.dumps({"location_id": loc_id})
            code, obj, raw = _post(host + "/buddy/travel/depart", body, headers)
            if code in (200, 201) and _is_success(obj):
                name = _deep_find(obj, "name")
                msg = "已派 Buddy 出发"
                if name:
                    msg += " " + name
                return "success", label + ": " + msg
            return "fail", label + ": 派 Buddy 出发失败(HTTP " + str(code) + "): " + raw[:150]
        return "already", label + ": 旅行无操作(state=" + (state or "?") + ")"
    except Exception as e:
        return "fail", label + ": 旅行异常 " + str(e)


def sign_one(acc):
    # 返回 (状态, 描述)：status 为 success / already / fail
    # 日签到与旅行签到（buddy/travel）独立执行：旅行失败不影响日签结果，有进账则合并上报
    label = acc.get("label", "WorkBuddy")
    access_token = _decrypt_token((acc.get("accessToken") or "").strip())
    refresh = _decrypt_token((acc.get("refreshToken") or "").strip())
    if not access_token and not refresh:
        return "fail", label + ": 缺少 access/refresh token"
    host = _host(acc.get("domain") or "")
    try:
        # accessToken 缺失：先刷新再签到
        if not access_token:
            if _apply_refresh(acc) is None:
                return "fail", label + ": 刷新 token 失败，需重新登录"
            access_token = (acc.get("accessToken") or "").strip()

        # 账号名优化：label 还是默认"WorkBuddy/WorkBuddyX"时，用凭证里的真实昵称替换
        # （原版 La2/b.t() 从登录响应解析 name/nickname/nickName，App 登录时已存入 nickname；
        #   更新会随 push_accounts 回写本地与 GitHub，下次运行起日志直接显示昵称）
        nick = (acc.get("nickname") or "").strip()
        if nick and nick != label and (label.startswith("WorkBuddy") or label == "WorkBuddy"):
            acc["label"] = nick
            label = nick

        # --- 日签到（先查签到前额度） ---
        quota_before = _wb_quota(acc, access_token, host)
        code, obj, raw = _do_checkin(acc, access_token, host)
        if _is_checked_in(obj):
            status, desc = "already", label + ": 今日已签到"
        elif _is_success(obj):
            status, desc = "success", label + ": 签到成功"
        else:
            # 首签失败且还有 refreshToken：很可能 accessToken 已过期，刷新后重试一次
            if refresh and _apply_refresh(acc) is not None:
                access_token = (acc.get("accessToken") or "").strip()
                code, obj, raw = _do_checkin(acc, access_token, host)
                if _is_checked_in(obj):
                    status, desc = "already", label + ": 今日已签到"
                elif _is_success(obj):
                    status, desc = "success", label + ": 签到成功"
                else:
                    status, desc = "fail", label + ": 失败(HTTP " + str(code) + "): " + raw[:200]
            else:
                status, desc = "fail", label + ": 失败(HTTP " + str(code) + "): " + raw[:200]

        # --- 旅行签到（独立，失败不改变日签结果，成功/已签到则合并；skip=功能未开放不显示） ---
        try:
            tstatus, tdesc = travel_checkin(acc, access_token, host)
            if tstatus == "success":
                desc += " | " + tdesc
                if status == "fail":
                    status = "success"
            elif tstatus == "already":
                desc += " | " + tdesc
                if status == "fail":
                    status = "already"
            elif tstatus == "fail":
                desc += " | " + tdesc
        except Exception:
            pass

        # --- 签到后额度变化 ---
        quota_after = None
        if status in ("success", "already"):
            try:
                quota_after = _wb_quota(acc, access_token, host)
            except Exception:
                quota_after = None

        # 今日领取：以签到后的额度变化为准（即 desc 里的 +N，如 2000/2000 → 2100/2100 的 +100）
        earned = 0
        if status == "success" and quota_before and quota_after:
            try:
                d = quota_after[0] - quota_before[0]
                earned = d if d > 0 else 0
            except Exception:
                earned = 0
        desc += _quota_suffix(quota_before, quota_after)
        return status, desc, earned
    except Exception as e:
        return "fail", label + ": 异常 " + str(e)


def push_logs(entries):
    # 把本次签到结果回写到仓库 sign_logs.json（用 GITHUB_TOKEN）。
    # 注意：TRAE/WorkBuddy 同时触发会并发写同一日志文件，409 冲突重试时
    # 必须重新读取最新内容再合并（不能沿用旧内容，否则会覆盖对方刚写入的日志）。
    try:
        repo = os.environ.get("GITHUB_REPOSITORY", "")
        token = os.environ.get("GITHUB_TOKEN", "")
        if not repo or "/" not in repo or not token:
            print("[日志] 未配置 GITHUB_TOKEN，跳过日志回写")
            return
        owner, reponame = repo.split("/", 1)
        url = "https://api.github.com/repos/" + owner + "/" + reponame + "/contents/" + REMOTE_LOG_FILE

        for attempt in range(3):
            # 读取最新内容与 sha（每次重试都重新读，避免覆盖并发写入的日志）
            latest, sha = [], None
            try:
                req = urllib.request.Request(url, headers={"Authorization": "Bearer " + token, "Accept": "application/vnd.github+json"})
                with urllib.request.urlopen(req, timeout=30) as resp:
                    obj = json.loads(resp.read().decode("utf-8", "replace"))
                    sha = obj.get("sha")
                    latest = json.loads(base64.b64decode(obj.get("content", "")).decode("utf-8", "replace")) if obj.get("content") else []
                if not isinstance(latest, list):
                    latest = []
            except Exception:
                latest, sha = [], None

            logs = entries + latest
            logs = logs[:MAX_LOGS]
            b64 = base64.b64encode(json.dumps(logs, ensure_ascii=False).encode("utf-8")).decode("ascii")
            data = {"message": "update sign logs", "content": b64}
            if sha:
                data["sha"] = sha
            req = urllib.request.Request(
                url,
                data=json.dumps(data).encode("utf-8"),
                headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"},
                method="PUT")
            try:
                with urllib.request.urlopen(req, timeout=30) as resp:
                    print("[Log] 已回写 " + str(len(entries)) + " 条签到日志到 GitHub")
                    return
            except urllib.error.HTTPError as e:
                if e.code == 409 and attempt < 2:
                    time.sleep(2 * (attempt + 1))  # 冲突：等对方写完，重新读最新内容再合并
                    continue
                raise
    except Exception as e:
        print("[Log] 回写失败: " + str(e))

def push_accounts(accounts):
    # 刷新 token 后，把最新账号凭证回写到仓库 workbuddy_accounts.json（用 GITHUB_TOKEN）。
    try:
        repo = os.environ.get("GITHUB_REPOSITORY", "")
        token = os.environ.get("GITHUB_TOKEN", "")
        if not repo or "/" not in repo or not token:
            print("[日志] 未配置 GITHUB_TOKEN，跳过账号回写")
            return
        owner, reponame = repo.split("/", 1)

        out = []
        for a in accounts:
            b = dict(a)
            b["accessToken"] = _encrypt_token(b.get("accessToken") or "")
            b["refreshToken"] = _encrypt_token(b.get("refreshToken") or "")
            out.append(b)
        content = json.dumps(out, ensure_ascii=False, indent=2)
        b64 = base64.b64encode(content.encode("utf-8")).decode("ascii")
        url = "https://api.github.com/repos/" + owner + "/" + reponame + "/contents/" + REMOTE_ACCOUNTS_FILE

        sha = None
        try:
            req = urllib.request.Request(url, headers={"Authorization": "Bearer " + token, "Accept": "application/vnd.github+json"})
            with urllib.request.urlopen(req, timeout=30) as resp:
                obj = json.loads(resp.read().decode("utf-8", "replace"))
                sha = obj.get("sha")
        except Exception:
            sha = None

        data = {"message": "refresh workbuddy tokens", "content": b64}
        if sha:
            data["sha"] = sha
        req = urllib.request.Request(
            url,
            data=json.dumps(data).encode("utf-8"),
            headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"},
            method="PUT")
        with urllib.request.urlopen(req, timeout=30) as resp:
            print("[日志] 已回写最新账号凭证到 GitHub")
    except Exception as e:
        print("[日志] 账号回写失败: " + str(e))


def _wx_config():
    # 微信 ClawBot 推送配置：开关 + SPT 由 App 同步到 scripts/wxpusher_config.json
    try:
        with open("wxpusher_config.json", "r", encoding="utf-8") as f:
            cfg = json.load(f)
        return bool(cfg.get("enabled", False)), str(cfg.get("spt") or "").strip()
    except Exception:
        return False, ""


def push_wxpusher(entries):
    # 可选功能：把本次签到结果推送到微信 ClawBot / WxPusher 客户端（极简推送 SPT）。
    # 开关与 SPT 都来自 scripts/wxpusher_config.json（App「设置-签到信息推送」里开启保存，
    # SPT 随仓库同步，换设备登录后自动显示）。
    enabled, spt = _wx_config()
    if not enabled or not spt:
        print("[推送] 未开启微信推送（App「设置-签到信息推送」开启并填写 SPT 后生效），跳过")
        return
    t = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime())
    source = "手动触发" if os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch" else "云端自动运行"
    lines = [
        "<p><b>⏰ 时间：</b>%s</p>" % t,
        "<p><b>🔔 来源：</b>%s</p>" % source,
        "<p><b>🧩 平台：</b>WorkBuddy</p>",
        "<h3 style='margin:8px 0 4px'>账号明细</h3>",
    ]
    ok = already = fail = 0
    for e in entries:
        label = e.get("account") or "账号"
        result = e.get("result") or ""
        earned = e.get("earned") or 0
        if result == "成功":
            ok += 1
            if earned > 0:
                line = "✅ %s：签到成功，领取 <b>+%d</b> 额度" % (label, earned)
            else:
                line = "✅ %s：签到成功（未领取到额度）" % label
        elif result == "已签到":
            already += 1
            line = "🔁 %s：今日已签到，未领到额度" % label
        else:
            fail += 1
            detail = (e.get("detail") or "").strip()
            line = "❌ %s：签到失败%s" % (label, ("（" + detail[:100] + "）") if detail else "")
        lines.append("<p style='margin:2px 0'>%s</p>" % line)
    lines.append("<p style='margin-top:6px'><b>汇总：</b>成功 %d · 已签到 %d · 失败 %d</p>" % (ok, already, fail))
    html = "<h2>📮 WorkBuddy 签到报告</h2>" + "".join(lines)
    summary = "WorkBuddy 签到：成功 %d，已签到 %d，失败 %d" % (ok, already, fail)
    body = json.dumps({
        "content": html, "summary": summary[:100],
        "contentType": 2, "spt": spt,
    }).encode("utf-8")
    req = urllib.request.Request(
        "https://wxpusher.zjiecode.com/api/send/message/simple-push",
        data=body, headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            obj = json.loads(resp.read().decode("utf-8", "replace"))
        print("[推送] WxPusher code=%s msg=%s" % (obj.get("code"), obj.get("msg")))
    except Exception as e:
        print("[推送] WxPusher 调用失败: " + str(e))


def main():
    try:
        with open(ACCOUNTS_FILE, "r", encoding="utf-8") as f:
            accounts = json.load(f)
    except Exception as e:
        print("[错误] 读取 " + ACCOUNTS_FILE + " 失败: " + str(e))
        sys.exit(1)
    if not isinstance(accounts, list) or len(accounts) == 0:
        print("[提示] 没有 WorkBuddy 账号，跳过")
        return
    print("[信息] 共处理 " + str(len(accounts)) + " 个 WorkBuddy 账号")
    original_content = json.dumps(accounts, ensure_ascii=False, sort_keys=True)
    ok = 0
    already = 0
    fail = 0
    entries = []
    now = int(time.time() * 1000)
    for acc in accounts:
        status, desc, earned = sign_one(acc)
        print("[日志] " + desc)
        label = acc.get("label", "WorkBuddy")
        if status == "success":
            result = "成功"
            ok += 1
        elif status == "already":
            result = "已签到"
            already += 1
        else:
            result = "失败"
            fail += 1
        source = "手动" if os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch" else "自动"
        entries.append({"time": now, "account": label, "uid": acc.get("uid", ""),
                        "result": result, "detail": desc, "platform": "WorkBuddy",
                        "source": source, "earned": earned})

    # 若签到过程刷新了 token，把最新账号写回本地与 GitHub，供下次运行使用
    if json.dumps(accounts, ensure_ascii=False, sort_keys=True) != original_content:
        try:
            with open(ACCOUNTS_FILE, "w", encoding="utf-8") as f:
                json.dump(accounts, f, ensure_ascii=False, indent=2)
        except Exception as e:
            print("[日志] 本地写回账号失败: " + str(e))
        push_accounts(accounts)

    print("[结果] 成功 {0}，已签到 {1}，失败 {2}，共 {3}".format(ok, already, fail, len(accounts)))
    push_logs(entries)
    # 微信 ClawBot 推送（可选，默认关闭；失败不影响签到结果）
    try:
        push_wxpusher(entries)
    except Exception as e:
        print("[推送] 异常: " + str(e))
    sys.exit(0 if (ok + already) == len(accounts) else 1)


if __name__ == "__main__":
    main()
""".trimIndent()

    private fun buildQoderCnWorkflow(schedule: ScheduleTime): String {
        val cron = schedule.toUtcCron()
        return """
name: Qoder 中国版 自动签到

on:
  schedule:
    - cron: '${cron}'
  workflow_dispatch: {}

permissions:
  contents: write

jobs:
  checkin:
    runs-on: ubuntu-latest
    steps:
      - name: Checkout
        uses: actions/checkout@v4

      - name: Setup Python
        uses: actions/setup-python@v5
        with:
          python-version: '3.12'

      - name: 执行 Qoder 中国版多账号签到
        run: cd scripts && python qodercn_checkin_multi.py
        env:
          GITHUB_TOKEN: ${'$'}{{ secrets.GITHUB_TOKEN }}
""".trimIndent()
    }

    val QC_SIGN_SCRIPT: String = """
#!/usr/bin/env python3
# -*- coding: utf-8 -*-
# Qoder 中国版多账号每日签到。读取 qodercn_accounts.json，领取每日积分，并把结果回写 sign_logs.json。
#
# 签到规则（实测）：
# - 每日 UTC+8 10:00 刷新，领 100 积分，领取后 30 天有效
# - 判定「已领」看响应里 replayed == True，不是 HTTP 状态码
# - 领取请求体必须是空字符串（content-length 0），传 {} 会失败
# - 必须带 Cosy-ClientType: 10 与 user-agent: Qoder，否则拿不到可领活动
import base64
import json
import os
import sys
import time
import urllib.error
import urllib.request

ACCOUNTS_FILE = "qodercn_accounts.json"
TIMEOUT = 60
LOG_FILE = "sign_logs.json"
REMOTE_LOG_FILE = "scripts/sign_logs.json"
REMOTE_ACCOUNTS_FILE = "scripts/qodercn_accounts.json"
MAX_LOGS = 500

API_BASE = "https://openapi.qoder.com.cn"
CAMPAIGN_PATH = "/sash/api/v1/me/campaigns"
USAGE_PATH = "/sash/api/v2/me/usage"
USERINFO_PATH = "/api/v1/userinfo"

# 字段别名：App 导出的 snake_case 优先，兼容早期 camelCase
_FIELD_ALIASES = {
    "access_token": ("access_token", "accessToken"),
    "security_oauth_token": ("security_oauth_token", "securityOauthToken"),
    "refresh_token": ("refresh_token", "refreshToken"),
    "uid": ("uid", "user_id", "userId"),
    "machine_id": ("machine_id", "machineId"),
    "nickname": ("nickname", "nickName", "name"),
    "expires_at": ("expires_at", "expiresAt"),
}


def _g(acc, key, default=""):
    for k in _FIELD_ALIASES.get(key, (key,)):
        v = acc.get(k)
        if v is not None and v != "":
            return v
    return default


def _parse(raw):
    try:
        return json.loads(raw)
    except Exception:
        return None


def _decrypt_token(token):
    # AES-256-GCM 解密云端凭证（App 用 SIGN_KEY 加密上传）；无 v1: 前缀视为明文（兼容旧数据）
    try:
        if not token or not str(token).startswith("v1:"):
            return token
        key = os.environ.get("SIGN_KEY", "")
        if not key:
            raise SystemExit("[错误] 未配置 SIGN_KEY 加密密钥（请在 GitHub Actions Secrets 配置），无法解密凭证")
        import base64 as _b64
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        raw = _b64.b64decode(str(token)[3:])
        if len(raw) < 28:
            return token
        iv = raw[:12]
        data = raw[12:]
        return AESGCM(_b64.b64decode(key)).decrypt(iv, data, None).decode("utf-8")
    except SystemExit:
        raise
    except Exception:
        return token


def _encrypt_token(token):
    try:
        if not token:
            return token
        key = os.environ.get("SIGN_KEY", "")
        if not key:
            return token
        import base64 as _b64
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        iv = os.urandom(12)
        ct = AESGCM(_b64.b64decode(key)).encrypt(iv, token.encode("utf-8"), None)
        return "v1:" + _b64.b64encode(iv + ct).decode("ascii")
    except Exception:
        return token


def _headers(access_token):
    # 少任何一个都拿不到可领活动
    return {
        "accept": "application/json",
        "authorization": "Bearer " + access_token,
        "Cosy-ClientType": "10",
        "user-agent": "Qoder",
    }


def _get(url, headers):
    req = urllib.request.Request(url, headers=headers, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=TIMEOUT) as resp:
            raw = resp.read().decode("utf-8", "replace")
            return resp.status, _parse(raw), raw
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        return e.code, _parse(raw), raw
    except urllib.error.URLError as e:
        return 0, None, str(e.reason)


def _post(url, body, headers):
    data = (body or "").encode("utf-8")
    h = dict(headers)
    h["content-type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=h, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=TIMEOUT) as resp:
            raw = resp.read().decode("utf-8", "replace")
            return resp.status, _parse(raw), raw
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        return e.code, _parse(raw), raw
    except urllib.error.URLError as e:
        return 0, None, str(e.reason)


def _balance(access_token):
    # 余额 = userQuota.remaining + addOnQuota.remaining（两段相加，与 App 显示口径一致）
    status, obj, _ = _get(API_BASE + USAGE_PATH, _headers(access_token))
    if status != 200 or not isinstance(obj, dict):
        return None
    usage = obj.get("qoderUsage")
    if not isinstance(usage, dict):
        return None
    total = 0.0
    for k in ("userQuota", "addOnQuota"):
        q = usage.get(k)
        if isinstance(q, dict):
            try:
                total += float(q.get("remaining") or 0)
            except Exception:
                pass
    return round(total, 2)


def _account_type(access_token):
    # userType 只用来解释「为什么没有可领活动」，不参与领取判定：
    # personal_standard = 体验版（免费），personal_professional_trial = 试用期，
    # personal_professional / premium / ultimate = 个人付费订阅
    status, obj, _ = _get(API_BASE + USAGE_PATH, _headers(access_token))
    if status != 200 or not isinstance(obj, dict):
        return ""
    usage = obj.get("qoderUsage")
    if not isinstance(usage, dict):
        return ""
    return str(usage.get("userType") or "")


def _fmt_num(x):
    try:
        f = float(x)
    except Exception:
        return "0"
    return str(int(f)) if f == int(f) else str(round(f, 2))


def _campaign(access_token):
    # 只关心 CLAIM_BENEFIT 类型的活动（每日积分领取）。
    # 第 4 个返回值是服务端下发的活动总数：用来区分「一条活动都没有」和
    # 「有活动但没有签到活动」（例如只有 VIEW_DETAILS 广告活动）。
    status, obj, raw = _get(API_BASE + CAMPAIGN_PATH, _headers(access_token))
    if status != 200 or not isinstance(obj, dict):
        return status, None, raw, 0
    arr = obj.get("campaigns")
    if not isinstance(arr, list):
        return status, None, raw, 0
    total = len(arr)
    for c in arr:
        if not isinstance(c, dict):
            continue
        if str(c.get("actionType") or "") != "CLAIM_BENEFIT":
            continue
        amount = 0.0
        benefit = c.get("benefit")
        if isinstance(benefit, dict):
            try:
                amount = float(benefit.get("amount") or 0)
            except Exception:
                amount = 0.0
        return status, {
            "campaignId": str(c.get("campaignId") or ""),
            "claimStatus": str(c.get("claimStatus") or "").upper(),
            "amount": amount,
        }, raw, total
    return status, None, raw, total


def _claim(access_token, campaign_id):
    # 请求体必须是空字符串（content-length 0），传 {} 服务端会拒
    url = API_BASE + CAMPAIGN_PATH + "/" + campaign_id + "/claim"
    return _post(url, "", _headers(access_token))


def sign_one(acc):
    label = str(acc.get("label") or "").strip()
    nickname = str(_g(acc, "nickname") or "").strip()
    uid = str(_g(acc, "uid") or "").strip()
    if not label:
        label = nickname or (uid[-4:] if uid else "QoderCn")

    access_token = _decrypt_token(str(_g(acc, "access_token") or "").strip())
    if not access_token:
        access_token = _decrypt_token(str(_g(acc, "security_oauth_token") or "").strip())
    if not access_token:
        return "failed", label + "：缺少 access_token", 0

    if not uid:
        # uid 缺失时用 userinfo 的 id 补一次（不是 username）
        st, info, _ = _get(API_BASE + USERINFO_PATH, _headers(access_token))
        if st == 200 and isinstance(info, dict):
            uid = str(info.get("id") or "")
            if uid:
                acc["uid"] = uid

    before = _balance(access_token)

    status, camp, raw, camp_total = _campaign(access_token)
    if status in (401, 403):
        return "failed", label + "：凭证失效（HTTP " + str(status) + "）", 0
    if status != 200:
        return "failed", label + "：读取签到活动失败（HTTP " + str(status) + "）", 0
    if camp is None:
        # 服务端没下发签到活动 ≠ 今日已领过，两者必须分开报，否则会误导成「已签到」。
        # 实测：体验版（personal_standard）自 2026-11-19 起被官方移出活动范围，
        # 服务端只下发 VIEW_DETAILS 广告活动，永远领不到。
        suffix = "" if before is None else "（余额 " + _fmt_num(before) + " 积分）"
        utype = _account_type(access_token)
        if utype == "personal_standard":
            return "no_campaign", label + "：体验版账号不参与每日积分活动，无可领额度" + suffix, 0
        if camp_total == 0:
            return "no_campaign", label + "：当前无签到活动" + suffix, 0
        return "no_campaign", label + "：无签到活动（服务端未下发可领任务）" + suffix, 0
    if camp["claimStatus"] == "CLAIMED":
        suffix = "" if before is None else "（余额 " + _fmt_num(before) + " 积分）"
        return "already", label + "：今日已领取" + suffix, 0

    cid = camp["campaignId"]
    if not cid:
        return "failed", label + "：活动缺少 campaignId", 0

    st, obj, body = _claim(access_token, cid)
    if st in (401, 403):
        return "failed", label + "：领取时凭证失效（HTTP " + str(st) + "）", 0
    if st != 200 or not isinstance(obj, dict):
        detail = (body or "")[:120]
        return "failed", label + "：领取失败（HTTP " + str(st) + "）" + (("：" + detail) if detail else ""), 0

    # 幂等判定看 replayed，不是状态码
    if obj.get("replayed") is True:
        suffix = "" if before is None else "（余额 " + _fmt_num(before) + " 积分）"
        return "already", label + "：今日已领取" + suffix, 0

    amount = 0.0
    benefit = obj.get("benefit")
    if isinstance(benefit, dict):
        try:
            amount = float(benefit.get("amount") or 0)
        except Exception:
            amount = 0.0
    after = _balance(access_token)
    earned = amount
    if earned <= 0 and before is not None and after is not None:
        earned = max(0.0, after - before)
    earned_int = int(round(earned))
    suffix = ""
    if after is not None:
        suffix = "（余额 " + _fmt_num(after) + " 积分）"
    if earned_int > 0:
        return "success", label + "：领取成功 +" + str(earned_int) + " 积分" + suffix, earned_int
    return "success", label + "：领取成功" + suffix, 0


def push_logs(entries):
    # 把本次签到结果回写到仓库 sign_logs.json（用 GITHUB_TOKEN）。
    # 三个平台可能同时触发，409 冲突重试时必须重新读取最新内容再合并。
    try:
        repo = os.environ.get("GITHUB_REPOSITORY", "")
        token = os.environ.get("GITHUB_TOKEN", "")
        if not repo or "/" not in repo or not token:
            print("[日志] 未配置 GITHUB_TOKEN，跳过日志回写")
            return
        owner, reponame = repo.split("/", 1)
        url = "https://api.github.com/repos/" + owner + "/" + reponame + "/contents/" + REMOTE_LOG_FILE

        for attempt in range(3):
            latest, sha = [], None
            try:
                req = urllib.request.Request(url, headers={"Authorization": "Bearer " + token, "Accept": "application/vnd.github+json"})
                with urllib.request.urlopen(req, timeout=30) as resp:
                    obj = json.loads(resp.read().decode("utf-8", "replace"))
                    sha = obj.get("sha")
                    latest = json.loads(base64.b64decode(obj.get("content", "")).decode("utf-8", "replace")) if obj.get("content") else []
                if not isinstance(latest, list):
                    latest = []
            except Exception:
                latest, sha = [], None

            logs = entries + latest
            logs = logs[:MAX_LOGS]
            b64 = base64.b64encode(json.dumps(logs, ensure_ascii=False).encode("utf-8")).decode("ascii")
            data = {"message": "update sign logs", "content": b64}
            if sha:
                data["sha"] = sha
            req = urllib.request.Request(
                url,
                data=json.dumps(data).encode("utf-8"),
                headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"},
                method="PUT")
            try:
                with urllib.request.urlopen(req, timeout=30) as resp:
                    print("[Log] 已回写 " + str(len(entries)) + " 条签到日志到 GitHub")
                    return
            except urllib.error.HTTPError as e:
                if e.code == 409 and attempt < 2:
                    time.sleep(2 * (attempt + 1))
                    continue
                raise
    except Exception as e:
        print("[Log] 回写失败: " + str(e))


def push_accounts(accounts):
    # 凭证有更新时回写仓库 qodercn_accounts.json（用 GITHUB_TOKEN）。
    try:
        repo = os.environ.get("GITHUB_REPOSITORY", "")
        token = os.environ.get("GITHUB_TOKEN", "")
        if not repo or "/" not in repo or not token:
            print("[日志] 未配置 GITHUB_TOKEN，跳过账号回写")
            return
        owner, reponame = repo.split("/", 1)

        out = []
        for a in accounts:
            b = dict(a)
            b["access_token"] = _encrypt_token(b.get("access_token") or "")
            b["security_oauth_token"] = _encrypt_token(b.get("security_oauth_token") or "")
            b["refresh_token"] = _encrypt_token(b.get("refresh_token") or "")
            out.append(b)
        content = json.dumps(out, ensure_ascii=False, indent=2)
        b64 = base64.b64encode(content.encode("utf-8")).decode("ascii")
        url = "https://api.github.com/repos/" + owner + "/" + reponame + "/contents/" + REMOTE_ACCOUNTS_FILE

        sha = None
        try:
            req = urllib.request.Request(url, headers={"Authorization": "Bearer " + token, "Accept": "application/vnd.github+json"})
            with urllib.request.urlopen(req, timeout=30) as resp:
                obj = json.loads(resp.read().decode("utf-8", "replace"))
                sha = obj.get("sha")
        except Exception:
            sha = None

        data = {"message": "refresh qodercn credentials", "content": b64}
        if sha:
            data["sha"] = sha
        req = urllib.request.Request(
            url,
            data=json.dumps(data).encode("utf-8"),
            headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"},
            method="PUT")
        with urllib.request.urlopen(req, timeout=30) as resp:
            print("[日志] 已回写最新账号凭证到 GitHub")
    except Exception as e:
        print("[日志] 账号回写失败: " + str(e))


def _wx_config():
    try:
        with open("wxpusher_config.json", "r", encoding="utf-8") as f:
            cfg = json.load(f)
        return bool(cfg.get("enabled", False)), str(cfg.get("spt") or "").strip()
    except Exception:
        return False, ""


def push_wxpusher(entries):
    enabled, spt = _wx_config()
    if not enabled or not spt:
        print("[推送] 未开启微信推送，跳过")
        return
    t = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime())
    source = "手动触发" if os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch" else "云端自动运行"
    lines = [
        "<p><b>⏰ 时间：</b>%s</p>" % t,
        "<p><b>🔔 来源：</b>%s</p>" % source,
        "<p><b>🧩 平台：</b>Qoder 中国版</p>",
        "<h3 style='margin:8px 0 4px'>账号明细</h3>",
    ]
    ok = already = fail = nocamp = 0
    for e in entries:
        label = e.get("account") or "账号"
        result = e.get("result") or ""
        earned = e.get("earned") or 0
        if result == "成功":
            ok += 1
            if earned > 0:
                line = "✅ %s：签到成功，领取 <b>+%d</b> 积分" % (label, earned)
            else:
                line = "✅ %s：签到成功（未领取到积分）" % label
        elif result == "已签到":
            already += 1
            line = "🔁 %s：今日已领取" % label
        elif result == "无活动":
            nocamp += 1
            line = "⚪ %s：无签到活动" % label
        else:
            fail += 1
            detail = (e.get("detail") or "").strip()
            line = "❌ %s：签到失败%s" % (label, ("（" + detail[:100] + "）") if detail else "")
        lines.append("<p style='margin:2px 0'>%s</p>" % line)
    lines.append("<p style='margin-top:6px'><b>汇总：</b>成功 %d · 已签到 %d · 无活动 %d · 失败 %d</p>" % (ok, already, nocamp, fail))
    html = "<h2>📮 Qoder 中国版 签到报告</h2>" + "".join(lines)
    summary = "Qoder 中国版 签到：成功 %d，已签到 %d，无活动 %d，失败 %d" % (ok, already, nocamp, fail)
    body = json.dumps({
        "content": html, "summary": summary[:100],
        "contentType": 2, "spt": spt,
    }).encode("utf-8")
    req = urllib.request.Request(
        "https://wxpusher.zjiecode.com/api/send/message/simple-push",
        data=body, headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            obj = json.loads(resp.read().decode("utf-8", "replace"))
        print("[推送] WxPusher code=%s msg=%s" % (obj.get("code"), obj.get("msg")))
    except Exception as e:
        print("[推送] WxPusher 调用失败: " + str(e))


def main():
    try:
        with open(ACCOUNTS_FILE, "r", encoding="utf-8") as f:
            accounts = json.load(f)
    except Exception as e:
        print("[错误] 读取 " + ACCOUNTS_FILE + " 失败: " + str(e))
        sys.exit(1)
    if not isinstance(accounts, list) or len(accounts) == 0:
        print("[提示] 没有 Qoder 中国版账号，跳过")
        return
    print("[信息] 共处理 " + str(len(accounts)) + " 个 Qoder 中国版账号")
    original_content = json.dumps(accounts, ensure_ascii=False, sort_keys=True)
    ok = already = fail = nocamp = 0
    entries = []
    now = int(time.time() * 1000)
    for acc in accounts:
        status, desc, earned = sign_one(acc)
        print("[日志] " + desc)
        label = str(acc.get("label") or "") or str(_g(acc, "nickname") or "") or "QoderCn"
        if status == "success":
            result = "成功"
            ok += 1
        elif status == "already":
            result = "已签到"
            already += 1
        elif status == "no_campaign":
            # 没有签到活动不是失败，也不是「已签到」：单独记一档，避免误报
            result = "无活动"
            nocamp += 1
        else:
            result = "失败"
            fail += 1
        source = "手动" if os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch" else "自动"
        entries.append({"time": now, "account": label, "uid": str(_g(acc, "uid") or ""),
                        "result": result, "detail": desc, "platform": "QoderCn",
                        "source": source, "earned": earned})

    if json.dumps(accounts, ensure_ascii=False, sort_keys=True) != original_content:
        try:
            with open(ACCOUNTS_FILE, "w", encoding="utf-8") as f:
                json.dump(accounts, f, ensure_ascii=False, indent=2)
        except Exception as e:
            print("[日志] 本地写回账号失败: " + str(e))
        push_accounts(accounts)

    print("[结果] 成功 {0}，已签到 {1}，无活动 {2}，失败 {3}，共 {4}".format(ok, already, nocamp, fail, len(accounts)))
    push_logs(entries)
    try:
        push_wxpusher(entries)
    except Exception as e:
        print("[推送] 异常: " + str(e))
    sys.exit(0 if (ok + already + nocamp) == len(accounts) else 1)


if __name__ == "__main__":
    main()
""".trimIndent()

}

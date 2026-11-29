package com.jackkd.signapp.data

import com.google.gson.annotations.SerializedName

/**
 * 中国移动云盘（灵犀）凭证：Basic base64("mobile:手机号:令牌") 整串（明文）。
 * uid 用手机号 —— 令牌会过期换新，手机号才是稳定身份。
 */
data class McloudCredentials(
    val authHeader: String = "",   // "Basic xxx"
    val mobile: String = "",       // 手机号，稳定 uid
    val nickname: String = ""
) {
    fun isComplete(): Boolean = authHeader.isNotBlank() && mobile.isNotBlank()
}

data class McloudAccount(
    val id: String,
    val label: String,
    val credentials: McloudCredentials,
    val addedAt: Long = System.currentTimeMillis()
)

/** 上传到 GitHub 的凭证 JSON（snake_case，与插件 mcloud 分支约定）。 */
data class UploadMcloudAccount(
    @SerializedName("label") val label: String,
    @SerializedName("authorization") val authorization: String,
    @SerializedName("mobile") val mobile: String,
    @SerializedName("uid") val uid: String,
    @SerializedName("nickname") val nickname: String = ""
)

data class McloudScheduleTime(val hour: Int, val minute: Int) {
    fun toUtcCron(): String {
        val h = (hour - 8 + 24) % 24
        return "$minute $h * * *"
    }
}

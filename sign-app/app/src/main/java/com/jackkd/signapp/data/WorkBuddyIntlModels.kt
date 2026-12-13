package com.jackkd.signapp.data

import com.google.gson.annotations.SerializedName

/**
 * WorkBuddy 国际版（www.workbuddy.ai）账号凭证。
 * 结构与国内版一致，但作为独立渠道类型，避免国内/国际账号混用。
 */
data class WorkBuddyIntlCredentials(
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAt: Long = 0L,          // 过期时间戳（毫秒）
    val domain: String = "",           // www.workbuddy.ai
    val uid: String = "",
    val enterpriseId: String = "",
    val nickname: String = ""
) {
    fun isComplete(): Boolean =
        accessToken.isNotBlank() && refreshToken.isNotBlank() && uid.isNotBlank()
}

/** WorkBuddy 国际版账号 */
data class WorkBuddyIntlAccount(
    val id: String,
    val label: String,
    val credentials: WorkBuddyIntlCredentials,
    val addedAt: Long = System.currentTimeMillis()
)

/**
 * 上传到 GitHub 的 WorkBuddy 国际版账号凭证 JSON（写入独立文件
 * scripts/workbuddy-intl-accounts.json，仅做凭证同步，无签到脚本）。
 * snake_case 与国内版保持同一约定，便于将来通用工具解析。
 */
data class UploadWorkBuddyIntlAccount(
    @SerializedName("label") val label: String,
    @SerializedName("access_token") val accessToken: String,
    @SerializedName("refresh_token") val refreshToken: String,
    @SerializedName("domain") val domain: String,
    @SerializedName("user_id") val uid: String,
    @SerializedName("enterprise_id") val enterpriseId: String = "",
    @SerializedName("nickname") val nickname: String = ""
)

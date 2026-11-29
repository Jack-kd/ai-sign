package com.jackkd.signapp.data

import com.google.gson.annotations.SerializedName

/** 豆包凭证：完整 Cookie 串（明文，与插件/云端脚本共用）。 */
data class DoubaoCredentials(
    val cookie: String = "",
    val uid: String = "",          // = uid_tt，账号稳定标识
    val nickname: String = ""
) {
    fun isComplete(): Boolean = cookie.isNotBlank()
}

data class DoubaoAccount(
    val id: String,
    val label: String,
    val credentials: DoubaoCredentials,
    val addedAt: Long = System.currentTimeMillis()
)

/** 上传到 GitHub 的凭证 JSON（snake_case，与 doubao_checkin_multi.py 约定）。 */
data class UploadDoubaoAccount(
    @SerializedName("label") val label: String,
    @SerializedName("cookie") val cookie: String,
    @SerializedName("uid") val uid: String,
    @SerializedName("nickname") val nickname: String = ""
)

data class DoubaoScheduleTime(val hour: Int, val minute: Int) {
    fun toUtcCron(): String {
        val h = (hour - 8 + 24) % 24
        return "$minute $h * * *"
    }
}

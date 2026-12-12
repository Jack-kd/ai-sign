package com.jackkd.signapp.net

import java.security.MessageDigest
import java.util.UUID

/**
 * TRAE 的**确定性**设备指纹派生。
 *
 * 上游要三个「看起来随机、其实是 uid 决定的」ID。不是随机数：
 * 同一个 uid 换手机、重装 App，上游必须看到同一个设备，否则就是「新设备登录」，
 * 容易触发风控。算法逐条对齐 TraeWork2API 0.4.53 的 TraeUpstream：
 *
 * ```
 * seededStream(seed, salt, n):
 *     data = "$salt:$seed".toByteArray(UTF-8)
 *     out  = []
 *     i    = 0
 *     while len(out) < n:
 *         out += SHA256(data || int32BE(i++))
 * ```
 *
 * | 用途                | salt     | 字节 | 后处理 |
 * |---------------------|----------|------|--------|
 * | deviceIdFor         | `devid`  | 16   | 每字节 %10 → 取前 15 位十进制 |
 * | marketUserIdFor     | `market` | 16   | 置 UUID v4 / variant 位 → 8-4-4-4-12 |
 * | sessionIdFor        | `sess`   | 32   | 64 位小写 hex |
 *
 * ⚠️ deviceIdFor 取的是**前 15 个字节**做 %10（不是 16 个字节全部），
 * 因为 smali 里循环上界是 0xf。多算一位会得到 16 位数字，和上游不一致。
 */
object TraeFingerprint {

    /** 上游 seededStream 的等价实现：SHA256(salt:seed || counterBE32) 反复取字节。 */
    private fun seededStream(seed: String, salt: String, nbytes: Int): ByteArray {
        val prefix = "$salt:$seed".toByteArray(Charsets.UTF_8)
        val md = MessageDigest.getInstance("SHA-256")
        val out = ByteArray(nbytes)
        var filled = 0
        var counter = 0
        while (filled < nbytes) {
            md.reset()
            md.update(prefix)
            md.update(
                byteArrayOf(
                    ((counter ushr 24) and 0xFF).toByte(),
                    ((counter ushr 16) and 0xFF).toByte(),
                    ((counter ushr 8) and 0xFF).toByte(),
                    (counter and 0xFF).toByte(),
                )
            )
            val digest = md.digest()
            for (b in digest) {
                if (filled >= nbytes) break
                out[filled++] = b
            }
            counter++
        }
        return out
    }

    /** X-Device-Id：15 位十进制（`(b and 0xff) % 10` 逐字节拼接）。 */
    fun deviceIdFor(uid: String): String {
        if (uid.isEmpty()) return ""
        val bytes = seededStream(uid, "devid", 16)
        val sb = StringBuilder(15)
        for (i in 0 until 15) sb.append((bytes[i].toInt() and 0xFF) % 10)
        return sb.toString()
    }

    /** X-Market-User-Id：UUID 形态（把第 6/8 字节改成 v4 与 variant）。 */
    fun marketUserIdFor(uid: String): String {
        if (uid.isEmpty()) return ""
        val b = seededStream(uid, "market", 16)
        b[6] = (((b[6].toInt() and 0x0F) or 0x40).toByte())
        b[8] = (((b[8].toInt() and 0x3F) or 0x80).toByte())
        val hex = b.joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
        return buildString {
            append(hex, 0, 8); append('-')
            append(hex, 8, 12); append('-')
            append(hex, 12, 16); append('-')
            append(hex, 16, 20); append('-')
            append(hex, 20, 32)
        }
    }

    /** Vscode-Sessionid：64 位小写 hex。 */
    fun sessionIdFor(uid: String): String {
        if (uid.isEmpty()) return ""
        return seededStream(uid, "sess", 32).joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
    }

    /**
     * 登录时用的 device_id（登录那一刻还没有 uid，派生不出来）。
     *
     * 对齐原实现：15 位十进制、首位非 0。登录成功后这个值会被回调里的
     * device_id 覆盖，或者后续按 uid 重新派生。
     */
    fun randomDeviceId(): String {
        val r = java.security.SecureRandom()
        var n = r.nextLong()
        if (n < 0) n = -n
        return String.format("%015d", (n % 900000000000000L) + 100000000000000L)
    }

    /** 登录时用的 machine_id：32 字节随机 → 64 位 hex（对齐 LoginActivity 原实现）。 */
    fun randomMachineId(): String {
        val bytes = ByteArray(32)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
    }

    /** login_trace_id：(machineId + deviceId) 取最后 16 位，不足左补 0。 */
    fun loginTraceId(machineId: String, deviceId: String): String {
        val concat = machineId + deviceId
        return if (concat.length >= 16) concat.takeLast(16)
        else "0".repeat(16 - concat.length) + concat
    }

    /** 老账号没有 region 字段时按 uid 猜：纯数字且 ≥19 位算国际服。 */
    fun inferRegionFromUid(uid: String): String {
        val digits = uid.filter { it.isDigit() }
        return if (digits.length >= 19) "SG" else "CN"
    }
}

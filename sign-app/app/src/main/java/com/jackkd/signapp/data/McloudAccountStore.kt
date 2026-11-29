package com.jackkd.signapp.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/** 中国移动云盘账号本地存储：独立 SP，按手机号（mobile）去重。 */
class McloudAccountStore(context: Context) {
    private val sp = context.getSharedPreferences("mcloud_accounts", Context.MODE_PRIVATE)
    private val gson = Gson()

    @Synchronized fun load(): MutableList<McloudAccount> {
        val raw = sp.getString("accounts", null) ?: return mutableListOf()
        return try {
            val type = object : TypeToken<List<McloudAccount>>() {}.type
            (gson.fromJson<List<McloudAccount>>(raw, type) ?: mutableListOf()).toMutableList()
        } catch (e: Exception) { mutableListOf() }
    }

    @Synchronized fun save(accounts: List<McloudAccount>) {
        sp.edit().putString("accounts", gson.toJson(accounts)).commit()
    }

    @Synchronized fun findByUid(uid: String): McloudAccount? {
        if (uid.isBlank()) return null
        return load().firstOrNull { it.credentials.mobile == uid }
    }

    @Synchronized fun addOrUpdate(account: McloudAccount): McloudAccount {
        val list = load()
        val uid = account.credentials.mobile
        if (uid.isNotBlank()) {
            val existing = list.firstOrNull { it.credentials.mobile == uid }
            if (existing != null) {
                val updated = existing.copy(
                    credentials = account.credentials,
                    label = account.label.ifBlank { existing.label }
                )
                val idx = list.indexOf(existing)
                list[idx] = updated
                save(list)
                return updated
            }
        }
        val label = account.label.ifBlank {
            account.credentials.nickname.ifBlank {
                account.credentials.mobile.ifBlank {
                    com.jackkd.signapp.net.AccountName.derive(account.credentials.authHeader, account.credentials.mobile)
                        .ifBlank { nextLabel() }
                }
            }
        }
        val acc = account.copy(label = label)
        list.add(acc); save(list); return acc
    }

    @Synchronized fun remove(id: String) {
        val list = load(); list.removeAll { it.id == id }; save(list)
    }

    @Synchronized fun retainUids(validUids: Set<String>) {
        if (validUids.isEmpty()) return
        val list = load()
        val kept = list.filter { it.credentials.mobile in validUids }
        if (kept.size != list.size) save(kept)
    }

    @Synchronized fun update(account: McloudAccount) {
        val list = load()
        val idx = list.indexOfFirst { it.id == account.id }
        if (idx >= 0) { list[idx] = account; save(list) }
    }

    fun nextLabel(): String = "Mcloud" + ('A'.code + load().size).toChar()
}

package com.jackkd.signapp.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

/** 豆包账号本地存储：独立 SP，按 uid（uid_tt）去重。 */
class DoubaoAccountStore(context: Context) {
    private val sp = context.getSharedPreferences("doubao_accounts", Context.MODE_PRIVATE)
    private val gson = Gson()

    @Synchronized fun load(): MutableList<DoubaoAccount> {
        val raw = sp.getString("accounts", null) ?: return mutableListOf()
        return try {
            val type = object : TypeToken<List<DoubaoAccount>>() {}.type
            (gson.fromJson<List<DoubaoAccount>>(raw, type) ?: mutableListOf()).toMutableList()
        } catch (e: Exception) { mutableListOf() }
    }

    @Synchronized fun save(accounts: List<DoubaoAccount>) {
        sp.edit().putString("accounts", gson.toJson(accounts)).commit()
    }

    @Synchronized fun findByUid(uid: String): DoubaoAccount? {
        if (uid.isBlank()) return null
        return load().firstOrNull { it.credentials.uid == uid }
    }

    @Synchronized fun addOrUpdate(account: DoubaoAccount): DoubaoAccount {
        val list = load()
        val uid = account.credentials.uid
        if (uid.isNotBlank()) {
            val existing = list.firstOrNull { it.credentials.uid == uid }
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
                com.jackkd.signapp.net.AccountName.derive(account.credentials.cookie, account.credentials.uid)
                    .ifBlank { nextLabel() }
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
        val kept = list.filter { it.credentials.uid in validUids }
        if (kept.size != list.size) save(kept)
    }

    @Synchronized fun update(account: DoubaoAccount) {
        val list = load()
        val idx = list.indexOfFirst { it.id == account.id }
        if (idx >= 0) { list[idx] = account; save(list) }
    }

    fun nextLabel(): String = "Doubao" + ('A'.code + load().size).toChar()
}

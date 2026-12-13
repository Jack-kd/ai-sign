package com.jackkd.signapp.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.jackkd.signapp.net.AccountName

/**
 * WorkBuddy 国际版（www.workbuddy.ai）本地多账号存储。
 *
 * 与国内版 WorkBuddyAccountStore 完全分开：独立的 SharedPreferences 文件，
 * 国内/国际账号不再混存。国际版账号写独立的云端文件 workbuddy-intl-accounts.json，
 * 不受国内版签到脚本（硬编码 CN 端点刷新 token）影响。
 */
class WorkBuddyIntlAccountStore(context: Context) {
    private val sp = context.getSharedPreferences("workbuddy_intl_accounts", Context.MODE_PRIVATE)
    private val gson = Gson()

    @Synchronized
    fun load(): MutableList<WorkBuddyIntlAccount> {
        val raw = sp.getString("accounts", null) ?: return mutableListOf()
        return try {
            val type = object : TypeToken<List<WorkBuddyIntlAccount>>() {}.type
            (gson.fromJson<List<WorkBuddyIntlAccount>>(raw, type) ?: mutableListOf()).toMutableList()
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    @Synchronized
    fun save(accounts: List<WorkBuddyIntlAccount>) {
        sp.edit().putString("accounts", gson.toJson(accounts)).commit()
    }

    @Synchronized
    fun findByUid(uid: String): WorkBuddyIntlAccount? {
        if (uid.isBlank()) return null
        return load().firstOrNull { it.credentials.uid == uid }
    }

    @Synchronized
    fun addOrUpdate(account: WorkBuddyIntlAccount): WorkBuddyIntlAccount {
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
                AccountName.derive(account.credentials.accessToken, account.credentials.uid).ifBlank { nextLabel() }
            }
        }
        val acc = account.copy(label = label)
        list.add(acc)
        save(list)
        return acc
    }

    @Synchronized
    fun remove(id: String) {
        val list = load()
        list.removeAll { it.id == id }
        save(list)
    }

    /** 删除同步：validUids 为空不清理，避免云端读失败误删本地。 */
    @Synchronized
    fun retainUids(validUids: Set<String>) {
        if (validUids.isEmpty()) return
        val list = load()
        val kept = list.filter { it.credentials.uid in validUids }
        if (kept.size != list.size) save(kept)
    }

    @Synchronized
    fun update(account: WorkBuddyIntlAccount) {
        val list = load()
        val idx = list.indexOfFirst { it.id == account.id }
        if (idx >= 0) {
            list[idx] = account
            save(list)
        }
    }

    /** 生成下一条账号标签：WorkBuddyIntlA、WorkBuddyIntlB… */
    fun nextLabel(): String {
        val count = load().size
        val letter = ('A'.code + count).toChar()
        return "WorkBuddyIntl$letter"
    }
}

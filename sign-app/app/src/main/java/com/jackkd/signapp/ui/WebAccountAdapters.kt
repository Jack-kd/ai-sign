package com.jackkd.signapp.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.jackkd.signapp.R
import com.jackkd.signapp.data.DoubaoAccount
import com.jackkd.signapp.data.McloudAccount

/** 豆包账号列表适配器（副标题显示 uid）。 */
class DoubaoAccountAdapter(
    private val onDetail: (DoubaoAccount) -> Unit,
    private val onDelete: (DoubaoAccount) -> Unit,
    private val onLocalCheckin: (DoubaoAccount) -> Unit
) : RecyclerView.Adapter<DoubaoAccountAdapter.VH>() {
    private var items: List<DoubaoAccount> = emptyList()
    fun accountCount() = items.size
    private val credits = HashMap<String, String>()
    fun snapshotCredits() = HashMap(credits)
    fun restoreCredits(snap: HashMap<String, String>) { credits.putAll(snap); notifyDataSetChanged() }
    fun expiredCount() = 0
    fun sumCredits(): Double? {
        if (items.isEmpty()) return 0.0
        var any = false; var total = 0.0
        for ((id, text) in credits) if (items.any { it.id == id }) {
            val m = Regex("当前积分\\s+([+-]?[0-9]+(?:\\.[0-9]+)?)").find(text)
            val n = m?.groupValues?.get(1)?.toDoubleOrNull()
            if (n != null) { any = true; total += n }
        }
        return if (!any) null else total
    }
    fun submit(list: List<DoubaoAccount>) { items = list; notifyDataSetChanged() }
    fun creditsOf(accountId: String) = credits[accountId]
    fun setCredits(accountId: String, text: String) {
        credits[accountId] = text
        val idx = items.indexOfFirst { it.id == accountId }
        if (idx >= 0) notifyItemChanged(idx)
    }
    class VH(val root: View) : RecyclerView.ViewHolder(root)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_account, parent, false))
    override fun getItemCount() = items.size
    override fun onBindViewHolder(holder: VH, position: Int) {
        val acc = items[position]
        holder.root.findViewById<TextView>(R.id.tvAccountLabel).text = acc.label
        holder.root.findViewById<TextView>(R.id.tvAccountSub).text = "UID: " + acc.credentials.uid.ifBlank { "未获取" }
        val tvCredits = holder.root.findViewById<TextView>(R.id.tvAccountCredits)
        tvCredits.text = credits[acc.id] ?: "当前积分 --"
        val tv = android.util.TypedValue()
        holder.root.context.theme.resolveAttribute(R.attr.signPrimary, tv, true)
        tvCredits.setTextColor(tv.data)
        holder.root.findViewById<TextView>(R.id.tvTokenExpiry).visibility = View.GONE
        holder.root.setOnClickListener { onDetail(acc) }
        holder.root.findViewById<TextView>(R.id.btnDelete).setOnClickListener { onDelete(acc) }
        holder.root.findViewById<TextView>(R.id.btnLocalCheckin).setOnClickListener { onLocalCheckin(acc) }
    }
}

/** 中国移动云盘账号列表适配器（副标题显示脱敏手机号）。 */
class McloudAccountAdapter(
    private val onDetail: (McloudAccount) -> Unit,
    private val onDelete: (McloudAccount) -> Unit
) : RecyclerView.Adapter<McloudAccountAdapter.VH>() {
    private var items: List<McloudAccount> = emptyList()
    fun accountCount() = items.size
    class VH(val root: View) : RecyclerView.ViewHolder(root)
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_account, parent, false))
    override fun getItemCount() = items.size
    fun submit(list: List<McloudAccount>) { items = list; notifyDataSetChanged() }
    override fun onBindViewHolder(holder: VH, position: Int) {
        val acc = items[position]
        val m = acc.credentials.mobile
        val masked = if (m.length >= 7) m.take(3) + "****" + m.takeLast(4) else m
        holder.root.findViewById<TextView>(R.id.tvAccountLabel).text = acc.label
        holder.root.findViewById<TextView>(R.id.tvAccountSub).text = "手机号: $masked"
        holder.root.findViewById<TextView>(R.id.tvAccountCredits).text = "（云盘无积分）"
        holder.root.findViewById<TextView>(R.id.tvTokenExpiry).visibility = View.GONE
        holder.root.findViewById<TextView>(R.id.btnLocalCheckin).visibility = View.GONE
        holder.root.setOnClickListener { onDetail(acc) }
        holder.root.findViewById<TextView>(R.id.btnDelete).setOnClickListener { onDelete(acc) }
    }
}

package com.ssrad814.nasphoto

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import java.util.Locale

/** 一覧の 1 マス（フォルダ / 写真 / 動画） */
class TileAdapter(
    private val spanCount: Int,
    private val onClick: (Int) -> Unit,
    private val onFocus: (Int) -> Unit,
) : RecyclerView.Adapter<TileAdapter.VH>() {

    var items: List<Entry> = emptyList()
        private set

    fun submit(list: List<Entry>) {
        items = list
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    inner class VH(v: View) : RecyclerView.ViewHolder(v), Thumbs.Target {
        val thumbBox: View = v.findViewById(R.id.thumb_box)
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val icon: ImageView = v.findViewById(R.id.icon)
        val badge: ImageView = v.findViewById(R.id.badge)
        val ext: TextView = v.findViewById(R.id.ext)
        val name: TextView = v.findViewById(R.id.name)

        @Volatile
        override var boundKey: String? = null

        override fun onThumb(key: String, bmp: Bitmap?, final: Boolean) {
            if (key != boundKey) return
            if (bmp != null) {
                thumb.setImageBitmap(bmp)
                icon.visibility = View.INVISIBLE
                ext.visibility = View.GONE
            } else if (final) {
                // サムネイルを作れなかった（未対応の形式など）→ 種類アイコンのまま
                icon.visibility = View.VISIBLE
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_tile, parent, false)
        val vh = VH(v)
        // マスの幅に合わせて 16:9 の高さにする
        val density = parent.resources.displayMetrics.density
        val usable = parent.width - parent.paddingLeft - parent.paddingRight
        val cellW = if (usable > 0) usable / spanCount else (180 * density).toInt()
        val inner = cellW - (22 * density).toInt() // 余白 + 枠の分
        vh.thumbBox.layoutParams = vh.thumbBox.layoutParams.apply { height = inner * 9 / 16 }

        v.setOnClickListener {
            val pos = vh.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) onClick(pos)
        }
        v.setOnFocusChangeListener { view, hasFocus ->
            val s = if (hasFocus) 1.08f else 1f
            view.animate().scaleX(s).scaleY(s).setDuration(120).start()
            view.translationZ = if (hasFocus) 12 * density else 0f
            if (hasFocus) {
                val pos = vh.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onFocus(pos)
            }
        }
        return vh
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val e = items[position]
        holder.name.text = e.name
        holder.thumb.setImageDrawable(null)
        holder.icon.visibility = View.VISIBLE
        holder.badge.visibility = if (e.kind == Kind.VIDEO) View.VISIBLE else View.GONE
        when (e.kind) {
            Kind.FOLDER -> {
                holder.boundKey = null
                holder.icon.setImageResource(R.drawable.ic_folder)
                holder.ext.visibility = View.GONE
            }
            Kind.IMAGE, Kind.VIDEO -> {
                holder.icon.setImageResource(if (e.kind == Kind.VIDEO) R.drawable.ic_movie else R.drawable.ic_photo)
                holder.ext.text = e.ext.uppercase(Locale.ROOT)
                holder.ext.visibility = View.VISIBLE
                holder.boundKey = e.key
                Thumbs.request(e, holder)
            }
        }
    }

    override fun onViewRecycled(holder: VH) {
        holder.boundKey = null
        holder.thumb.setImageDrawable(null)
    }
}

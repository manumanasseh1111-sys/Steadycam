package com.example.steadycam.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.example.steadycam.R
import com.example.steadycam.graphics.CubeLut

class LutAdapter(
    private val onSelect: (CubeLut?) -> Unit,
    private val onToggleFavorite: (CubeLut) -> Unit,
    private val onDeleteCustom: (CubeLut) -> Unit
) : RecyclerView.Adapter<LutAdapter.LutVh>() {

    private var items: List<CubeLut?> = listOf(null)
    private var selectedId: String = "none"

    fun submitLuts(luts: List<CubeLut>, selectedLutId: String) {
        items = listOf(null) + luts
        selectedId = selectedLutId
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LutVh {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_lut_chip, parent, false)
        return LutVh(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: LutVh, position: Int) {
        val lut = items[position]
        val isSelected = (lut?.id ?: "none") == selectedId
        val ctx = holder.itemView.context

        if (lut == null) {
            holder.tvName.text = "None"
            holder.tvTag.text = "Original"
            holder.tvFav.visibility = View.GONE
            holder.tvDelete.visibility = View.GONE
        } else {
            holder.tvName.text = lut.title
            holder.tvTag.text = if (lut.isBuiltIn) "Film ${lut.size}³" else "Custom ${lut.size}³"
            holder.tvFav.visibility = View.VISIBLE
            holder.tvFav.text = if (lut.isFavorite) "★" else "☆"
            holder.tvDelete.visibility = if (lut.isBuiltIn) View.GONE else View.VISIBLE
        }

        holder.tvName.setTextColor(
            ContextCompat.getColor(ctx, if (isSelected) R.color.sc_amber else R.color.sc_text_primary)
        )
        holder.itemView.alpha = if (isSelected) 1.0f else 0.8f

        holder.itemView.setOnClickListener { onSelect(lut) }
        holder.tvFav.setOnClickListener { lut?.let(onToggleFavorite) }
        holder.tvDelete.setOnClickListener { lut?.let(onDeleteCustom) }
    }

    class LutVh(view: View) : RecyclerView.ViewHolder(view) {
        val tvFav: TextView = view.findViewById(R.id.tvLutFav)
        val tvName: TextView = view.findViewById(R.id.tvLutName)
        val tvTag: TextView = view.findViewById(R.id.tvLutTag)
        val tvDelete: TextView = view.findViewById(R.id.tvLutDelete)
    }
}

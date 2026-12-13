package com.jjanggyu.a90remote.viewer

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.jjanggyu.a90remote.R

/**
 * 바둑판(한눈에 보기)용 카드: 이름 + 온라인 점 + 최근 썸네일.
 * 썸네일은 ViewerScreen이 3초 간격으로 조금씩 받아 갱신한다.
 */
class DeviceGridAdapter(
    private val items: MutableList<Device>,
    private val thumbs: Map<String, Bitmap>,
    private val onClick: (Device) -> Unit
) : RecyclerView.Adapter<DeviceGridAdapter.Holder>() {

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val thumb: ImageView = view.findViewById(R.id.imgThumb)
        val thumbEmpty: TextView = view.findViewById(R.id.txtThumbEmpty)
        val dot: View = view.findViewById(R.id.dotStatus)
        val name: TextView = view.findViewById(R.id.txtGridName)
        val address: TextView = view.findViewById(R.id.txtGridAddr)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_device_grid, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val device = items[position]
        holder.name.text = device.name
        holder.address.text = device.addressLabel
        StatusDot.draw(holder.dot, device.online)
        val bitmap = thumbs[device.id]
        if (bitmap != null && !bitmap.isRecycled) {
            holder.thumb.setImageBitmap(bitmap)
            holder.thumb.visibility = View.VISIBLE
            holder.thumbEmpty.visibility = View.GONE
        } else {
            holder.thumb.setImageDrawable(null)
            holder.thumb.visibility = View.INVISIBLE
            holder.thumbEmpty.visibility = View.VISIBLE
            holder.thumbEmpty.text = when (device.online) {
                false -> holder.itemView.context.getString(R.string.viewer_grid_offline)
                else -> holder.itemView.context.getString(R.string.viewer_grid_no_thumb)
            }
        }
        holder.itemView.setOnClickListener { onClick(device) }
    }

    fun notifyListChanged() {
        notifyDataSetChanged()
    }
}

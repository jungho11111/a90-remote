package com.jjanggyu.a90remote.viewer

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.jjanggyu.a90remote.R

/** 온라인 상태 점 색칠 */
object StatusDot {
    fun draw(view: View, online: Boolean?) {
        val drawable = when (online) {
            true -> R.drawable.bg_dot_online
            false -> R.drawable.bg_dot_offline
            null -> R.drawable.bg_dot_unknown
        }
        try {
            view.setBackgroundResource(drawable)
        } catch (_: Throwable) {
        }
    }
}

class DeviceAdapter(
    private val items: MutableList<Device>,
    private val onClick: (Device) -> Unit,
    private val onEdit: (Device) -> Unit,
    private val onDelete: (Device) -> Unit
) : RecyclerView.Adapter<DeviceAdapter.Holder>() {

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.txtDeviceName)
        val address: TextView = view.findViewById(R.id.txtDeviceAddr)
        val dot: View = view.findViewById(R.id.dotStatus)
        val menu: ImageButton = view.findViewById(R.id.btnDeviceMenu)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_device, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val device = items[position]
        holder.name.text = device.name
        holder.address.text = if (device.pin.isEmpty()) {
            device.addressLabel
        } else {
            "${device.addressLabel} · PIN"
        }
        StatusDot.draw(holder.dot, device.online)
        holder.itemView.setOnClickListener { onClick(device) }
        holder.itemView.setOnLongClickListener {
            showMenu(holder, device)
            true
        }
        holder.menu.setOnClickListener { showMenu(holder, device) }
    }

    private fun showMenu(holder: Holder, device: Device) {
        val popup = PopupMenu(holder.itemView.context, holder.menu)
        popup.menu.add(0, MENU_EDIT, 0, R.string.dialog_edit)
        popup.menu.add(0, MENU_DELETE, 1, R.string.dialog_delete)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_EDIT -> {
                    onEdit(device)
                    true
                }

                MENU_DELETE -> {
                    onDelete(device)
                    true
                }

                else -> false
            }
        }
        popup.show()
    }

    fun notifyListChanged() {
        notifyDataSetChanged()
    }

    companion object {
        private const val MENU_EDIT = 1
        private const val MENU_DELETE = 2
    }
}

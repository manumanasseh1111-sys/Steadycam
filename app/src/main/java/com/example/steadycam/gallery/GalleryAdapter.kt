package com.example.steadycam.gallery

import android.graphics.Bitmap
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.example.steadycam.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GalleryAdapter(
    private val scope: CoroutineScope,
    private val onClick: (MediaItem) -> Unit
) : RecyclerView.Adapter<GalleryAdapter.MediaVh>() {

    private var items: List<MediaItem> = emptyList()

    fun submitList(newItems: List<MediaItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MediaVh {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_gallery_media, parent, false)
        return MediaVh(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: MediaVh, position: Int) {
        val item = items[position]
        holder.loadJob?.cancel()
        holder.ivThumb.setImageBitmap(null)

        holder.tvBadge.text = if (item.isVideo) "VID" else item.versionTag.badge
        if (item.isVideo && item.durationMs > 0L) {
            holder.tvDuration.visibility = View.VISIBLE
            val totalSec = (item.durationMs / 1000L).toInt()
            holder.tvDuration.text = String.format("%02d:%02d", totalSec / 60, totalSec % 60)
        } else {
            holder.tvDuration.visibility = View.GONE
        }

        val ctx = holder.itemView.context.applicationContext
        holder.loadJob = scope.launch(Dispatchers.IO) {
            val bmp = loadThumbnail(ctx, item)
            withContext(Dispatchers.Main) {
                if (bmp != null) holder.ivThumb.setImageBitmap(bmp)
            }
        }

        holder.itemView.setOnClickListener { onClick(item) }
    }

    private fun loadThumbnail(ctx: android.content.Context, item: MediaItem): Bitmap? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ctx.contentResolver.loadThumbnail(item.uri, Size(320, 320), null)
            } else {
                if (item.isVideo) {
                    @Suppress("DEPRECATION")
                    MediaStore.Video.Thumbnails.getThumbnail(
                        ctx.contentResolver,
                        item.id,
                        MediaStore.Video.Thumbnails.MINI_KIND,
                        null
                    )
                } else {
                    @Suppress("DEPRECATION")
                    MediaStore.Images.Thumbnails.getThumbnail(
                        ctx.contentResolver,
                        item.id,
                        MediaStore.Images.Thumbnails.MINI_KIND,
                        null
                    )
                }
            }
        }.getOrNull()
    }

    class MediaVh(view: View) : RecyclerView.ViewHolder(view) {
        val ivThumb: ImageView = view.findViewById(R.id.ivThumb)
        val tvBadge: TextView = view.findViewById(R.id.tvVersionBadge)
        val tvDuration: TextView = view.findViewById(R.id.tvDurationBadge)
        var loadJob: Job? = null
    }
}

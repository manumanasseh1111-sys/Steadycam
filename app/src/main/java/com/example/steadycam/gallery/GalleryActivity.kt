package com.example.steadycam.gallery

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.steadycam.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GalleryActivity : AppCompatActivity() {

    private enum class FilterMode { ALL, PHOTOS, VIDEOS, GRADED }

    private lateinit var galleryManager: MediaGalleryManager
    private lateinit var adapter: GalleryAdapter
    private lateinit var rvGallery: RecyclerView
    private lateinit var tvEmpty: TextView

    private var allItems: List<MediaItem> = emptyList()
    private var filterMode = FilterMode.ALL
    private var sortOrder = MediaSortOrder.NEWEST_FIRST

    private val storagePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        loadMedia()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_gallery)

        galleryManager = MediaGalleryManager(this)
        rvGallery = findViewById(R.id.rvGallery)
        tvEmpty = findViewById(R.id.tvEmptyGallery)

        adapter = GalleryAdapter(lifecycleScope) { item ->
            val intent = Intent(this, MediaViewerActivity::class.java).apply {
                putExtra(MediaViewerActivity.EXTRA_URI, item.uri.toString())
                putExtra(MediaViewerActivity.EXTRA_ALT_URI, item.pairedAlternateUri?.toString())
                putExtra(MediaViewerActivity.EXTRA_NAME, item.displayName)
                putExtra(MediaViewerActivity.EXTRA_IS_VIDEO, item.isVideo)
                putExtra(MediaViewerActivity.EXTRA_SIZE, item.sizeBytes)
                putExtra(MediaViewerActivity.EXTRA_WIDTH, item.width)
                putExtra(MediaViewerActivity.EXTRA_HEIGHT, item.height)
                putExtra(MediaViewerActivity.EXTRA_DURATION, item.durationMs)
                putExtra(MediaViewerActivity.EXTRA_MIME, item.mimeType)
                putExtra(MediaViewerActivity.EXTRA_VERSION, item.versionTag.badge)
            }
            startActivity(intent)
        }

        rvGallery.layoutManager = GridLayoutManager(this, 3)
        rvGallery.adapter = adapter

        findViewById<View>(R.id.btnGalleryBack).setOnClickListener { finish() }

        val btnSort = findViewById<TextView>(R.id.btnSortOrder)
        btnSort.setOnClickListener {
            val nextIdx = (sortOrder.ordinal + 1) % MediaSortOrder.entries.size
            sortOrder = MediaSortOrder.entries[nextIdx]
            btnSort.text = sortOrder.label
            loadMedia()
        }

        val fAll = findViewById<TextView>(R.id.filterAll)
        val fPhotos = findViewById<TextView>(R.id.filterPhotos)
        val fVideos = findViewById<TextView>(R.id.filterVideos)
        val fGraded = findViewById<TextView>(R.id.filterGraded)

        fun setFilter(mode: FilterMode) {
            filterMode = mode
            listOf(fAll to FilterMode.ALL, fPhotos to FilterMode.PHOTOS, fVideos to FilterMode.VIDEOS, fGraded to FilterMode.GRADED)
                .forEach { (tv, m) ->
                    tv.setTextColor(
                        ContextCompat.getColor(
                            this,
                            if (m == mode) R.color.sc_amber else R.color.sc_text_secondary
                        )
                    )
                }
            applyFilter()
        }

        fAll.setOnClickListener { setFilter(FilterMode.ALL) }
        fPhotos.setOnClickListener { setFilter(FilterMode.PHOTOS) }
        fVideos.setOnClickListener { setFilter(FilterMode.VIDEOS) }
        fGraded.setOnClickListener { setFilter(FilterMode.GRADED) }

        ensureMediaPermissionsAndLoad()
    }

    override fun onResume() {
        super.onResume()
        loadMedia()
    }

    private fun ensureMediaPermissionsAndLoad() {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            loadMedia()
        } else {
            storagePermLauncher.launch(missing.toTypedArray())
        }
    }

    private fun loadMedia() {
        lifecycleScope.launch(Dispatchers.IO) {
            val items = galleryManager.queryAllMedia(sortOrder)
            withContext(Dispatchers.Main) {
                allItems = items
                applyFilter()
            }
        }
    }

    private fun applyFilter() {
        val filtered = when (filterMode) {
            FilterMode.ALL -> allItems
            FilterMode.PHOTOS -> allItems.filter { !it.isVideo }
            FilterMode.VIDEOS -> allItems.filter { it.isVideo }
            FilterMode.GRADED -> allItems.filter { !it.isVideo && it.versionTag != MediaVersionTag.ORIGINAL }
        }
        adapter.submitList(filtered)
        tvEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
    }
}

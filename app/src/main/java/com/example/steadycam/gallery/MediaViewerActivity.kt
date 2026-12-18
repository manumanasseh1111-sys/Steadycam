package com.example.steadycam.gallery

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.steadycam.R
import com.example.steadycam.ai.ImageEnhancementEngine
import com.example.steadycam.graphics.ColorGradeParams
import com.example.steadycam.graphics.LutManager
import com.example.steadycam.graphics.PhotoProcessingEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MediaViewerActivity : AppCompatActivity() {

    private lateinit var galleryManager: MediaGalleryManager
    private lateinit var lutManager: LutManager
    private lateinit var photoProcessor: PhotoProcessingEngine
    private lateinit var enhancementEngine: ImageEnhancementEngine

    private lateinit var ivFullPhoto: ImageView
    private lateinit var videoPlayer: VideoView
    private lateinit var btnPlayPause: TextView
    private lateinit var btnToggleOrigProc: TextView
    private lateinit var tvTitle: TextView

    private var primaryUri: Uri? = null
    private var altUri: Uri? = null
    private var showingAlternate = false
    private var isVideo = false
    private var mimeType = "image/jpeg"

    private val deleteLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { res ->
        if (res.resultCode == RESULT_OK) {
            Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_media_viewer)

        galleryManager = MediaGalleryManager(this)
        lutManager = LutManager(this)
        photoProcessor = PhotoProcessingEngine()
        enhancementEngine = ImageEnhancementEngine()

        ivFullPhoto = findViewById(R.id.ivFullPhoto)
        videoPlayer = findViewById(R.id.videoPlayer)
        btnPlayPause = findViewById(R.id.btnPlayPauseVideo)
        btnToggleOrigProc = findViewById(R.id.btnToggleOrigProc)
        tvTitle = findViewById(R.id.tvViewerTitle)

        primaryUri = intent.getStringExtra(EXTRA_URI)?.let { Uri.parse(it) }
        altUri = intent.getStringExtra(EXTRA_ALT_URI)?.let { Uri.parse(it) }
        val displayName = intent.getStringExtra(EXTRA_NAME) ?: "Media"
        isVideo = intent.getBooleanExtra(EXTRA_IS_VIDEO, false)
        val sizeBytes = intent.getLongExtra(EXTRA_SIZE, 0L)
        val width = intent.getIntExtra(EXTRA_WIDTH, 0)
        val height = intent.getIntExtra(EXTRA_HEIGHT, 0)
        val durationMs = intent.getLongExtra(EXTRA_DURATION, 0L)
        mimeType = intent.getStringExtra(EXTRA_MIME) ?: if (isVideo) "video/mp4" else "image/jpeg"
        val versionBadge = intent.getStringExtra(EXTRA_VERSION) ?: ""

        tvTitle.text = if (versionBadge.isNotEmpty()) "[$versionBadge] $displayName" else displayName

        findViewById<View>(R.id.btnViewerBack).setOnClickListener { finish() }

        val activeUri = primaryUri ?: return

        if (isVideo) {
            ivFullPhoto.visibility = View.GONE
            videoPlayer.visibility = View.VISIBLE
            btnPlayPause.visibility = View.VISIBLE
            videoPlayer.setVideoURI(activeUri)
            videoPlayer.setOnPreparedListener { mp ->
                mp.isLooping = true
                videoPlayer.start()
                btnPlayPause.text = "⏸ Pause"
            }
            btnPlayPause.setOnClickListener {
                if (videoPlayer.isPlaying) {
                    videoPlayer.pause()
                    btnPlayPause.text = "▶ Play"
                } else {
                    videoPlayer.start()
                    btnPlayPause.text = "⏸ Pause"
                }
            }
        } else {
            loadPhotoIntoViewer(activeUri)
            findViewById<View>(R.id.btnApplyLutEdit).apply {
                visibility = View.VISIBLE
                setOnClickListener { showPostEditDialog() }
            }
            if (altUri != null) {
                btnToggleOrigProc.visibility = View.VISIBLE
                btnToggleOrigProc.text = if (versionBadge == "ORIG") "View Graded" else "View Original"
                btnToggleOrigProc.setOnClickListener {
                    showingAlternate = !showingAlternate
                    val target = if (showingAlternate) altUri!! else activeUri
                    loadPhotoIntoViewer(target)
                    btnToggleOrigProc.text = if (showingAlternate) "View Current" else {
                        if (versionBadge == "ORIG") "View Graded" else "View Original"
                    }
                }
            }
        }

        findViewById<View>(R.id.btnShareMedia).setOnClickListener {
            val uriToShare = currentDisplayedUri() ?: return@setOnClickListener
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uriToShare)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Share via"))
        }

        findViewById<View>(R.id.btnMediaInfo).setOnClickListener {
            val mb = String.format("%.2f MB", sizeBytes / (1024f * 1024f))
            val extra = if (isVideo) "\nDuration: ${durationMs / 1000}s" else "\nVersion: $versionBadge"
            AlertDialog.Builder(this)
                .setTitle("Media Details")
                .setMessage(
                    "File: $displayName\nResolution: ${width}x${height}\nSize: $mb\nMIME: $mimeType$extra\nURI: ${currentDisplayedUri()}"
                )
                .setPositiveButton("OK", null)
                .show()
        }

        findViewById<View>(R.id.btnDeleteMedia).setOnClickListener {
            val target = currentDisplayedUri() ?: return@setOnClickListener
            when (val res = galleryManager.deleteMedia(target)) {
                is MediaGalleryManager.DeleteResult.Deleted -> {
                    Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show()
                    finish()
                }
                is MediaGalleryManager.DeleteResult.NeedsUserConfirmation -> {
                    deleteLauncher.launch(IntentSenderRequest.Builder(res.intentSender).build())
                }
                is MediaGalleryManager.DeleteResult.Failed -> {
                    Toast.makeText(this, res.error, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun currentDisplayedUri(): Uri? = if (showingAlternate && altUri != null) altUri else primaryUri

    private fun loadPhotoIntoViewer(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            val screenMaxDimension = maxOf(
                resources.displayMetrics.widthPixels,
                resources.displayMetrics.heightPixels
            ).coerceAtLeast(1080)
            val bmp = decodeSampledBitmap(uri, screenMaxDimension)
            withContext(Dispatchers.Main) {
                if (bmp != null) ivFullPhoto.setImageBitmap(bmp)
            }
        }
    }

    /**
     * Decodes a display/edit copy without allocating a full 48MP ARGB bitmap.
     * The original file in MediaStore is never modified by this sampling step.
     */
    private fun decodeSampledBitmap(uri: Uri, maxDimension: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        } ?: return null

        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        val longestSide = maxOf(bounds.outWidth, bounds.outHeight)
        while (longestSide / sampleSize > maxDimension) {
            sampleSize *= 2
        }

        val options = BitmapFactory.Options().apply {
            inJustDecodeBounds = false
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, options)
        }
    }

    private fun showPostEditDialog() {
        val luts = lutManager.luts.value
        val options = arrayOf("AI Enhance Only") + luts.map { "LUT: ${it.title} + AI" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Apply LUT / AI Enhance")
            .setItems(options) { _, which ->
                val chosenLut = if (which == 0) null else luts[which - 1]
                applyPostProcessAndSave(chosenLut)
            }
            .show()
    }

    private fun applyPostProcessAndSave(lut: com.example.steadycam.graphics.CubeLut?) {
        val uri = currentDisplayedUri() ?: return
        Toast.makeText(this, "Processing on GPU...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch(Dispatchers.Default) {
            // The processing engine is capped at 4096 px on its longest
            // side. Decode to that limit up-front instead of allocating a
            // full 48MP bitmap that would immediately be downscaled anyway.
            val src: Bitmap? = decodeSampledBitmap(uri, 4096)
            if (src == null) return@launch
            val analysis = enhancementEngine.analyzeAndEnhanceParams(src, ColorGradeParams())
            val out = photoProcessor.processBitmap(
                source = src,
                lut = lut,
                params = analysis.adjustedParams,
                subjectMaskBitmap = analysis.subjectMask,
                aiEnhanceAmount = analysis.aiEnhanceAmount
            )
            src.recycle()
            analysis.subjectMask?.recycle()

            val tag = lut?.id ?: "AI"
            val saved = galleryManager.savePhotoBitmap(
                bitmap = out,
                displayName = "SC_PRO_${System.currentTimeMillis()}_${tag}_AI.jpg",
                isProcessedVersion = true,
                lutTitle = lut?.title ?: "AI Enhanced"
            )
            withContext(Dispatchers.Main) {
                ivFullPhoto.setImageBitmap(out)
                if (saved != null) {
                    primaryUri = saved
                    Toast.makeText(
                        this@MediaViewerActivity,
                        "Saved graded photo (${analysis.sceneSummary})",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        enhancementEngine.release()
    }

    companion object {
        const val EXTRA_URI = "extra_uri"
        const val EXTRA_ALT_URI = "extra_alt_uri"
        const val EXTRA_NAME = "extra_name"
        const val EXTRA_IS_VIDEO = "extra_is_video"
        const val EXTRA_SIZE = "extra_size"
        const val EXTRA_WIDTH = "extra_width"
        const val EXTRA_HEIGHT = "extra_height"
        const val EXTRA_DURATION = "extra_duration"
        const val EXTRA_MIME = "extra_mime"
        const val EXTRA_VERSION = "extra_version"
    }
}

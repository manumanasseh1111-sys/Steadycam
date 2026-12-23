package com.example.steadycam.gallery

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import androidx.camera.core.ImageCapture
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Output target prepared for a CameraX still capture. On Android 10+ MediaStore
 * creates the row during capture; on older Android versions the target is a file.
 */
data class PreparedPhotoOutput(
    val options: ImageCapture.OutputFileOptions,
    val fallbackUri: Uri? = null
)

/**
 * Scoped-storage compliant MediaStore manager for SteadyCam Pro photos,
 * processed LUT/AI photo versions, and recorded MP4 videos.
 */
class MediaGalleryManager(private val context: Context) {

    /**
     * Creates a MediaStore-backed destination for a JPEG or DNG produced by
     * CameraX's RAW+JPEG capture API.
     */
    fun prepareCameraXPhotoOutput(
        displayName: String,
        mimeType: String,
        relativeFolder: String
    ): PreparedPhotoOutput {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                put(MediaStore.Images.Media.RELATIVE_PATH, relativeFolder)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val options = ImageCapture.OutputFileOptions.Builder(
                resolver,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                values
            ).build()
            return PreparedPhotoOutput(options)
        }

        val pictures = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_PICTURES
        )
        val directory = File(pictures, relativeFolder.removePrefix("Pictures/"))
            .apply { mkdirs() }
        val file = File(directory, displayName)
        return PreparedPhotoOutput(
            options = ImageCapture.OutputFileOptions.Builder(file).build(),
            fallbackUri = Uri.fromFile(file)
        )
    }

    /** Makes a just-written CameraX MediaStore output visible to gallery apps. */
    fun publishCameraXPhoto(uri: Uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            context.contentResolver.update(uri, values, null, null)
        } else {
            MediaScannerConnection.scanFile(
                context,
                arrayOf(uri.path ?: return),
                null,
                null
            )
        }
    }

    fun deleteCameraXPhoto(uri: Uri?) {
        if (uri == null) return
        runCatching { context.contentResolver.delete(uri, null, null) }
    }

    /** Reads the saved JPEG's real pixel dimensions without decoding its pixels. */
    fun getPhotoDimensions(uri: Uri): Pair<Int, Int>? {
        val projection = arrayOf(
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT
        )
        val fromStore = runCatching {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val width = cursor.getInt(0)
                    val height = cursor.getInt(1)
                    if (width > 0 && height > 0) width to height else null
                } else null
            }
        }.getOrNull()
        if (fromStore != null) return fromStore

        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeStream(input, null, bounds)
                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    bounds.outWidth to bounds.outHeight
                } else null
            }
        }.getOrNull()
    }

    fun savePhotoBitmap(
        bitmap: Bitmap,
        displayName: String,
        isProcessedVersion: Boolean,
        lutTitle: String?
    ): Uri? {
        val resolver = context.contentResolver
        val subFolder = if (isProcessedVersion) "Pictures/SteadyCamPro" else "Pictures/SteadyCamPro/Originals"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, subFolder)
                put(MediaStore.Images.Media.IS_PENDING, 1)
                if (!lutTitle.isNullOrBlank()) {
                    put(MediaStore.Images.Media.DESCRIPTION, "SteadyCam Pro ($lutTitle)")
                }
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            try {
                val output = resolver.openOutputStream(uri)
                    ?: error("Unable to open the processed photo output stream.")
                output.use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 98, out)) {
                        "JPEG compression failed for $displayName."
                    }
                    out.flush()
                }

                val publishValues = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                check(resolver.update(uri, publishValues, null, null) > 0) {
                    "Unable to publish the photo to MediaStore."
                }
                return uri
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                if (isProcessedVersion) "SteadyCamPro" else "SteadyCamPro/Originals"
            ).apply { mkdirs() }
            val file = File(dir, displayName)
            try {
                FileOutputStream(file).use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 98, out)) {
                        "JPEG compression failed for $displayName."
                    }
                    out.flush()
                }
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(file.absolutePath),
                    arrayOf("image/jpeg"),
                    null
                )
                return Uri.fromFile(file)
            } catch (t: Throwable) {
                runCatching { file.delete() }
                throw t
            }
        }
    }

    /**
     * Saves the camera-produced JPEG bytes without decoding and recompressing pixels.
     * The EXIF orientation tag is updated in-place so galleries display the capture
     * upright while preserving the original JPEG image data.
     */
    fun savePhotoJpegBytes(
        jpegBytes: ByteArray,
        displayName: String,
        orientationDegrees: Int
    ): Uri? {
        val resolver = context.contentResolver
        val subFolder = "Pictures/SteadyCamPro/Originals"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, subFolder)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            try {
                resolver.openOutputStream(uri)?.use { output ->
                    output.write(jpegBytes)
                    output.flush()
                } ?: error("Unable to open the original photo output stream")

                writeExifOrientation(uri, orientationDegrees)
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                return uri
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "SteadyCamPro/Originals"
            ).apply { mkdirs() }
            val file = File(dir, displayName)
            FileOutputStream(file).use { output ->
                output.write(jpegBytes)
                output.flush()
            }
            runCatching {
                val exif = ExifInterface(file.absolutePath)
                exif.setAttribute(
                    ExifInterface.TAG_ORIENTATION,
                    orientationToExifValue(orientationDegrees).toString()
                )
                exif.saveAttributes()
            }
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf("image/jpeg"), null)
            return Uri.fromFile(file)
        }
    }

    private fun writeExifOrientation(uri: Uri, orientationDegrees: Int) {
        val normalized = ((orientationDegrees % 360) + 360) % 360
        if (normalized == 0) return
        val descriptor = context.contentResolver.openFileDescriptor(uri, "rw")
            ?: error("Unable to open the saved JPEG to write its orientation metadata.")
        descriptor.use {
            val exif = ExifInterface(it.fileDescriptor)
            exif.setAttribute(
                ExifInterface.TAG_ORIENTATION,
                orientationToExifValue(normalized).toString()
            )
            exif.saveAttributes()
        }
    }

    private fun orientationToExifValue(degrees: Int): Int = when (((degrees % 360) + 360) % 360) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    fun saveVideoFile(sourceFile: File, displayName: String): Uri? {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/SteadyCamPro")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
            try {
                val output = resolver.openOutputStream(uri)
                    ?: error("Unable to open the video output stream.")
                output.use { out ->
                    FileInputStream(sourceFile).use { input ->
                        input.copyTo(out, bufferSize = 64 * 1024)
                    }
                    out.flush()
                }

                val publishValues = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                check(resolver.update(uri, publishValues, null, null) > 0) {
                    "Unable to publish the video to MediaStore."
                }
                return uri
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "SteadyCamPro"
            ).apply { mkdirs() }
            val dest = File(dir, displayName)
            try {
                sourceFile.copyTo(dest, overwrite = true)
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(dest.absolutePath),
                    arrayOf("video/mp4"),
                    null
                )
                return Uri.fromFile(dest)
            } catch (t: Throwable) {
                runCatching { dest.delete() }
                throw t
            }
        }
    }

    fun queryAllMedia(sortOrder: MediaSortOrder = MediaSortOrder.NEWEST_FIRST): List<MediaItem> {
        val items = mutableListOf<MediaItem>()
        items += queryImages()
        items += queryVideos()

        // Pair Original and Processed photos sharing the same capture timestamp token
        val byGroup = items.filter { !it.isVideo && it.captureTimestampGroup != null }
            .groupBy { it.captureTimestampGroup!! }

        val linked = items.map { item ->
            val group = item.captureTimestampGroup
            if (!item.isVideo && group != null) {
                val siblings = byGroup[group].orEmpty()
                val alternate = if (item.versionTag == MediaVersionTag.ORIGINAL) {
                    siblings.firstOrNull { it.versionTag != MediaVersionTag.ORIGINAL }
                } else {
                    siblings.firstOrNull { it.versionTag == MediaVersionTag.ORIGINAL }
                }
                item.copy(pairedAlternateUri = alternate?.uri)
            } else {
                item
            }
        }

        return when (sortOrder) {
            MediaSortOrder.NEWEST_FIRST -> linked.sortedByDescending { it.dateAddedSec }
            MediaSortOrder.OLDEST_FIRST -> linked.sortedBy { it.dateAddedSec }
            MediaSortOrder.LARGEST_FIRST -> linked.sortedByDescending { it.sizeBytes }
        }
    }

    private fun queryImages(): List<MediaItem> {
        val out = mutableListOf<MediaItem>()
        val projection = mutableListOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
            MediaStore.Images.Media.MIME_TYPE
        )
        val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
        } else {
            "${MediaStore.Images.Media.DATA} LIKE ?"
        }
        val args = arrayOf("%SteadyCamPro%")

        runCatching {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection.toTypedArray(),
                selection,
                args,
                "${MediaStore.Images.Media.DATE_ADDED} DESC"
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val dateCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
                val wCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
                val hCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)
                val mimeCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)

                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val name = c.getString(nameCol) ?: "photo.jpg"
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    val tag = when {
                        name.contains("_AI") -> MediaVersionTag.AI_ENHANCED
                        name.startsWith("SC_PRO_") -> MediaVersionTag.LUT_GRADED
                        else -> MediaVersionTag.ORIGINAL
                    }
                    val tsGroup = extractTimestampGroup(name)
                    out += MediaItem(
                        id = id,
                        uri = uri,
                        displayName = name,
                        isVideo = false,
                        dateAddedSec = c.getLong(dateCol),
                        sizeBytes = c.getLong(sizeCol),
                        durationMs = 0L,
                        width = c.getInt(wCol),
                        height = c.getInt(hCol),
                        mimeType = c.getString(mimeCol) ?: "image/jpeg",
                        versionTag = tag,
                        captureTimestampGroup = tsGroup
                    )
                }
            }
        }
        return out
    }

    private fun queryVideos(): List<MediaItem> {
        val out = mutableListOf<MediaItem>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT,
            MediaStore.Video.Media.MIME_TYPE
        )
        val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
        } else {
            "${MediaStore.Video.Media.DATA} LIKE ?"
        }
        val args = arrayOf("%SteadyCamPro%")

        runCatching {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                "${MediaStore.Video.Media.DATE_ADDED} DESC"
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val dateCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val durCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                val wCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.WIDTH)
                val hCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.HEIGHT)
                val mimeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.MIME_TYPE)

                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val name = c.getString(nameCol) ?: "video.mp4"
                    val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                    out += MediaItem(
                        id = id,
                        uri = uri,
                        displayName = name,
                        isVideo = true,
                        dateAddedSec = c.getLong(dateCol),
                        sizeBytes = c.getLong(sizeCol),
                        durationMs = c.getLong(durCol),
                        width = c.getInt(wCol),
                        height = c.getInt(hCol),
                        mimeType = c.getString(mimeCol) ?: "video/mp4",
                        versionTag = MediaVersionTag.LUT_GRADED,
                        captureTimestampGroup = null
                    )
                }
            }
        }
        return out
    }

    sealed class DeleteResult {
        data object Deleted : DeleteResult()
        data class NeedsUserConfirmation(val intentSender: IntentSender) : DeleteResult()
        data class Failed(val error: String) : DeleteResult()
    }

    fun deleteMedia(uri: Uri): DeleteResult {
        return try {
            val rows = context.contentResolver.delete(uri, null, null)
            if (rows > 0) DeleteResult.Deleted else DeleteResult.Failed("Item could not be deleted.")
        } catch (sec: SecurityException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val pending = MediaStore.createDeleteRequest(context.contentResolver, listOf(uri))
                DeleteResult.NeedsUserConfirmation(pending.intentSender)
            } else {
                DeleteResult.Failed(sec.localizedMessage ?: "Permission denied")
            }
        } catch (t: Throwable) {
            DeleteResult.Failed(t.localizedMessage ?: "Delete error")
        }
    }

    private fun extractTimestampGroup(name: String): Long? {
        val match = Regex("SC_(?:ORIG|PRO)_(\\d+)").find(name)
        return match?.groupValues?.getOrNull(1)?.toLongOrNull()
    }
}

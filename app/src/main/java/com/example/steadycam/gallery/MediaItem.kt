package com.example.steadycam.gallery

import android.net.Uri

enum class MediaVersionTag(val badge: String) {
    ORIGINAL("ORIG"),
    LUT_GRADED("LUT"),
    AI_ENHANCED("AI+")
}

enum class MediaSortOrder(val label: String) {
    NEWEST_FIRST("Newest First"),
    OLDEST_FIRST("Oldest First"),
    LARGEST_FIRST("Largest Size")
}

data class MediaItem(
    val id: Long,
    val uri: Uri,
    val displayName: String,
    val isVideo: Boolean,
    val dateAddedSec: Long,
    val sizeBytes: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val mimeType: String,
    val versionTag: MediaVersionTag,
    val captureTimestampGroup: Long?,
    val pairedAlternateUri: Uri? = null
)

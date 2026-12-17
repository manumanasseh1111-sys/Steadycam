package com.example.steadycam.graphics

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileInputStream
import java.util.UUID

/**
 * Manages built-in cinematic film LUTs and user-imported .cube 3D LUTs
 * with validation, persistent storage, and favorite management.
 */
class LutManager(private val context: Context) {

    private val lutsDir = File(context.filesDir, "custom_luts").apply { mkdirs() }
    private val prefs = context.getSharedPreferences("steadycam_luts", Context.MODE_PRIVATE)

    private val _luts = MutableStateFlow<List<CubeLut>>(emptyList())
    val luts: StateFlow<List<CubeLut>> = _luts.asStateFlow()

    init {
        reloadAll()
    }

    fun reloadAll() {
        val favIds = prefs.getStringSet("favorite_luts", setOf("teal_orange", "kodak_2383")) ?: emptySet()
        val builtIns = CubeLut.builtInFilmProfiles().map {
            it.copy(isFavorite = favIds.contains(it.id))
        }
        val customs = lutsDir.listFiles { f -> f.extension.equals("cube", ignoreCase = true) }
            ?.sortedBy { it.lastModified() }
            ?.mapNotNull { file ->
                runCatching {
                    val id = "custom_${file.nameWithoutExtension}"
                    FileInputStream(file).use { stream ->
                        CubeLut.parse(
                            input = stream,
                            id = id,
                            fallbackTitle = file.nameWithoutExtension,
                            isBuiltIn = false,
                            isFavorite = favIds.contains(id)
                        )
                    }
                }.getOrNull()
            } ?: emptyList()

        _luts.value = (builtIns + customs).sortedWith(
            compareByDescending<CubeLut> { it.isFavorite }.thenBy { it.isBuiltIn.not() }
        )
    }

    fun getLutById(id: String): CubeLut? {
        if (id == "none") return null
        return _luts.value.firstOrNull { it.id == id }
    }

    fun importCubeLut(uri: Uri): Result<CubeLut> {
        return runCatching {
            val fileName = resolveDisplayName(uri) ?: "Custom_${System.currentTimeMillis()}.cube"
            val inputStream = context.contentResolver.openInputStream(uri)
                ?: throw IllegalArgumentException("Unable to open selected LUT file.")

            val bytes = inputStream.use { it.readBytes() }
            val uniqueBase = "${fileName.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9_-]"), "_")}_${UUID.randomUUID().toString().take(6)}"
            val id = "custom_$uniqueBase"

            val parsed = bytes.inputStream().use {
                CubeLut.parse(
                    input = it,
                    id = id,
                    fallbackTitle = fileName.substringBeforeLast('.'),
                    isBuiltIn = false,
                    isFavorite = true
                )
            }

            val destFile = File(lutsDir, "$uniqueBase.cube")
            destFile.writeBytes(bytes)

            val favs = (prefs.getStringSet("favorite_luts", emptySet()) ?: emptySet()).toMutableSet()
            favs.add(id)
            prefs.edit().putStringSet("favorite_luts", favs).apply()

            reloadAll()
            parsed
        }
    }

    fun toggleFavorite(lutId: String) {
        if (lutId == "none") return
        val favs = (prefs.getStringSet("favorite_luts", emptySet()) ?: emptySet()).toMutableSet()
        if (favs.contains(lutId)) favs.remove(lutId) else favs.add(lutId)
        prefs.edit().putStringSet("favorite_luts", favs).apply()
        reloadAll()
    }

    fun deleteCustomLut(lutId: String): Boolean {
        if (!lutId.startsWith("custom_")) return false
        val base = lutId.removePrefix("custom_")
        val file = File(lutsDir, "$base.cube")
        val deleted = if (file.exists()) file.delete() else false
        if (deleted) {
            val favs = (prefs.getStringSet("favorite_luts", emptySet()) ?: emptySet()).toMutableSet()
            favs.remove(lutId)
            prefs.edit().putStringSet("favorite_luts", favs).apply()
            reloadAll()
        }
        return deleted
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }
}

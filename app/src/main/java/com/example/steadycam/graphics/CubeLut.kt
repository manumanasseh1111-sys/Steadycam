package com.example.steadycam.graphics

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow

/**
 * Represents a validated 3D Color Lookup Table (.cube specification) packed into
 * RGBA8 bytes ready for OpenGL ES 3.0 GL_TEXTURE_3D hardware trilinear sampling.
 */
data class CubeLut(
    val id: String,
    val title: String,
    val size: Int,
    val domainMin: FloatArray = floatArrayOf(0f, 0f, 0f),
    val domainMax: FloatArray = floatArrayOf(1f, 1f, 1f),
    val rgbaBytes: ByteArray,
    val isBuiltIn: Boolean = false,
    val isFavorite: Boolean = false
) {
    fun toDirectByteBuffer(): ByteBuffer {
        val buf = ByteBuffer.allocateDirect(rgbaBytes.size).order(ByteOrder.nativeOrder())
        buf.put(rgbaBytes)
        buf.position(0)
        return buf
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CubeLut) return false
        return id == other.id && title == other.title && size == other.size && isFavorite == other.isFavorite
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + size
        return result
    }

    companion object {
        private const val MIN_SIZE = 2
        private const val MAX_SIZE = 65

        /**
         * Parses and validates an Adobe/Resolve .cube 3D LUT stream.
         * Throws IllegalArgumentException on unsupported (e.g. 1D-only) or malformed LUTs.
         */
        fun parse(
            input: InputStream,
            id: String,
            fallbackTitle: String,
            isBuiltIn: Boolean = false,
            isFavorite: Boolean = false
        ): CubeLut {
            var title = fallbackTitle
            var size = -1
            val domainMin = floatArrayOf(0f, 0f, 0f)
            val domainMax = floatArrayOf(1f, 1f, 1f)
            val entries = ArrayList<Float>(17 * 17 * 17 * 3)

            BufferedReader(InputStreamReader(input)).use { reader ->
                var lineNum = 0
                while (true) {
                    val raw = reader.readLine() ?: break
                    lineNum++
                    val line = raw.trim()
                    if (line.isEmpty() || line.startsWith("#")) continue

                    when {
                        line.startsWith("TITLE", ignoreCase = true) -> {
                            val extracted = line.substringAfter("TITLE", "")
                                .trim()
                                .trim('"')
                                .trim()
                            if (extracted.isNotEmpty()) title = extracted
                        }
                        line.startsWith("LUT_1D_SIZE", ignoreCase = true) -> {
                            throw IllegalArgumentException("1D .cube LUTs are not supported; please import a 3D .cube LUT (LUT_3D_SIZE).")
                        }
                        line.startsWith("LUT_3D_SIZE", ignoreCase = true) -> {
                            val parsed = line.split(Regex("\\s+")).getOrNull(1)?.toIntOrNull()
                                ?: throw IllegalArgumentException("Invalid LUT_3D_SIZE at line $lineNum")
                            if (parsed !in MIN_SIZE..MAX_SIZE) {
                                throw IllegalArgumentException("LUT_3D_SIZE $parsed out of supported range ($MIN_SIZE..$MAX_SIZE)")
                            }
                            size = parsed
                            entries.ensureCapacity(size * size * size * 3)
                        }
                        line.startsWith("DOMAIN_MIN", ignoreCase = true) -> {
                            val parts = line.split(Regex("\\s+"))
                            if (parts.size < 4) throw IllegalArgumentException("Invalid DOMAIN_MIN at line $lineNum")
                            for (i in 0..2) {
                                domainMin[i] = parts[i + 1].toFloatOrNull()
                                    ?: throw IllegalArgumentException("Invalid DOMAIN_MIN float at line $lineNum")
                            }
                        }
                        line.startsWith("DOMAIN_MAX", ignoreCase = true) -> {
                            val parts = line.split(Regex("\\s+"))
                            if (parts.size < 4) throw IllegalArgumentException("Invalid DOMAIN_MAX at line $lineNum")
                            for (i in 0..2) {
                                domainMax[i] = parts[i + 1].toFloatOrNull()
                                    ?: throw IllegalArgumentException("Invalid DOMAIN_MAX float at line $lineNum")
                            }
                        }
                        line.startsWith("LUT_3D_INPUT_RANGE", ignoreCase = true) -> {
                            // Optional keyword in some generators; ignore safely
                        }
                        else -> {
                            val parts = line.split(Regex("\\s+"))
                            if (parts.size < 3) {
                                throw IllegalArgumentException("Malformed RGB triplet at line $lineNum: '$line'")
                            }
                            val r = parts[0].toFloatOrNull()
                                ?: throw IllegalArgumentException("Invalid R value at line $lineNum")
                            val g = parts[1].toFloatOrNull()
                                ?: throw IllegalArgumentException("Invalid G value at line $lineNum")
                            val b = parts[2].toFloatOrNull()
                                ?: throw IllegalArgumentException("Invalid B value at line $lineNum")
                            entries.add(r)
                            entries.add(g)
                            entries.add(b)
                        }
                    }
                }
            }

            if (size < MIN_SIZE) {
                throw IllegalArgumentException("Missing LUT_3D_SIZE header in .cube file.")
            }
            val expectedEntries = size * size * size
            val actualEntries = entries.size / 3
            if (actualEntries != expectedEntries) {
                throw IllegalArgumentException(
                    "LUT entry count mismatch: expected $expectedEntries (${size}³) triplets, found $actualEntries."
                )
            }

            val rgba = ByteArray(expectedEntries * 4)
            var src = 0
            var dst = 0
            for (i in 0 until expectedEntries) {
                val r = (entries[src++].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
                val g = (entries[src++].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
                val b = (entries[src++].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
                rgba[dst++] = r.toByte()
                rgba[dst++] = g.toByte()
                rgba[dst++] = b.toByte()
                rgba[dst++] = 255.toByte()
            }

            return CubeLut(
                id = id,
                title = title,
                size = size,
                domainMin = domainMin,
                domainMax = domainMax,
                rgbaBytes = rgba,
                isBuiltIn = isBuiltIn,
                isFavorite = isFavorite
            )
        }

        /**
         * Procedurally generates a 17x17x17 3D LUT using a real color-transform function
         * mapped over the full 3D RGB cube (R fastest, then G, then B).
         */
        fun generateBuiltIn(
            id: String,
            title: String,
            size: Int = 17,
            isFavorite: Boolean = false,
            transform: (r: Float, g: Float, b: Float) -> FloatArray
        ): CubeLut {
            val total = size * size * size
            val rgba = ByteArray(total * 4)
            val denom = (size - 1).toFloat()
            var idx = 0
            for (bIdx in 0 until size) {
                val b = bIdx / denom
                for (gIdx in 0 until size) {
                    val g = gIdx / denom
                    for (rIdx in 0 until size) {
                        val r = rIdx / denom
                        val out = transform(r, g, b)
                        rgba[idx++] = (out[0].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                        rgba[idx++] = (out[1].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                        rgba[idx++] = (out[2].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                        rgba[idx++] = 255.toByte()
                    }
                }
            }
            return CubeLut(
                id = id,
                title = title,
                size = size,
                rgbaBytes = rgba,
                isBuiltIn = true,
                isFavorite = isFavorite
            )
        }

        fun builtInFilmProfiles(): List<CubeLut> = listOf(
            generateBuiltIn("teal_orange", "Teal & Orange", isFavorite = true) { r, g, b ->
                val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val sCurve = { x: Float -> (x * x * (3f - 2f * x)) * 0.65f + x * 0.35f }
                val shadowW = (1f - lum).pow(1.6f)
                val highW = lum.pow(1.3f)
                val nr = sCurve(r) - 0.11f * shadowW + 0.12f * highW
                val ng = sCurve(g) + 0.03f * shadowW + 0.02f * highW
                val nb = sCurve(b) + 0.14f * shadowW - 0.13f * highW
                floatArrayOf(nr, ng, nb)
            },
            generateBuiltIn("kodak_2383", "Kodak 2383", isFavorite = true) { r, g, b ->
                val toe = { x: Float -> (x.pow(1.12f) * (3f - 2f * x.pow(0.95f))) }
                val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val cr = toe(r) * 1.03f - 0.015f * (1f - lum)
                val cg = toe(g) * 0.99f
                val cb = toe(b) * 0.93f + 0.025f * (1f - lum)
                // Gentle saturation boost in midtones
                val newLum = 0.2126f * cr + 0.7152f * cg + 0.0722f * cb
                val sat = 1.12f
                floatArrayOf(
                    newLum + (cr - newLum) * sat,
                    newLum + (cg - newLum) * sat,
                    newLum + (cb - newLum) * sat
                )
            },
            generateBuiltIn("fuji_eterna", "Fuji Eterna") { r, g, b ->
                val soft = { x: Float -> 0.03f + x * 0.93f }
                val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val sat = 0.84f
                val sr = lum + (soft(r) - lum) * sat - 0.01f * (1f - lum)
                val sg = lum + (soft(g) - lum) * sat + 0.015f * (1f - lum)
                val sb = lum + (soft(b) - lum) * sat + 0.02f * (1f - lum)
                floatArrayOf(sr, sg, sb)
            },
            generateBuiltIn("bleach_bypass", "Bleach Bypass") { r, g, b ->
                val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val contrastLum = lum * lum * (3f - 2f * lum)
                val mix = 0.55f
                floatArrayOf(
                    r * (1f - mix) + contrastLum * mix * 0.98f,
                    g * (1f - mix) + contrastLum * mix * 1.00f,
                    b * (1f - mix) + contrastLum * mix * 1.03f
                )
            },
            generateBuiltIn("noir_mono", "Noir B&W") { r, g, b ->
                val lum = (0.299f * r + 0.587f * g + 0.114f * b).coerceIn(0f, 1f)
                val filmBw = (lum.pow(1.08f) * (3f - 2f * lum)) * 0.85f + lum * 0.15f
                floatArrayOf(filmBw, filmBw, filmBw * 1.015f)
            },
            generateBuiltIn("golden_hour", "Golden Hour") { r, g, b ->
                val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val warm = lum.pow(0.85f)
                floatArrayOf(
                    r * 1.06f + 0.07f * warm,
                    g * 1.00f + 0.03f * warm,
                    b * 0.88f + 0.03f * (1f - lum)
                )
            }
        )
    }
}

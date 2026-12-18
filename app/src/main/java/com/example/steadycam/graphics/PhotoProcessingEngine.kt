package com.example.steadycam.graphics

import android.graphics.Bitmap
import android.opengl.GLES30
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Offscreen OpenGL ES 3.0 photo processor applying exact 3D LUT trilinear grading,
 * cinematic color controls, and optional AI subject mask enhancement to full-resolution Bitmaps.
 */
class PhotoProcessingEngine {

    private val lock = Any()

    fun processBitmap(
        source: Bitmap,
        lut: CubeLut?,
        params: ColorGradeParams,
        subjectMaskBitmap: Bitmap? = null,
        aiEnhanceAmount: Float = 0f
    ): Bitmap = synchronized(lock) {
        val maxDim = 4096
        val workBitmap = if (source.width > maxDim || source.height > maxDim) {
            val scale = maxDim.toFloat() / maxOf(source.width, source.height)
            Bitmap.createScaledBitmap(
                source,
                (source.width * scale).toInt().coerceAtLeast(1),
                (source.height * scale).toInt().coerceAtLeast(1),
                true
            )
        } else {
            source
        }

        val w = workBitmap.width
        val h = workBitmap.height

        val egl = EglCore(recordable = false)
        val surface = egl.createOffscreenSurface(w, h)
        egl.makeCurrent(surface)

        val texIds = IntArray(3)
        GLES30.glGenTextures(3, texIds, 0)
        val srcTex = texIds[0]
        val lutTex = texIds[1]
        val maskTex = texIds[2]

        var program = 0
        try {
            program = CinematicShaders.compileProgram(
                CinematicShaders.VERTEX_SHADER,
                CinematicShaders.FRAGMENT_2D_AI
            )
            // Uniform updates below (including the 3D LUT sampler assignments)
            // require this program to be current. Previously glUseProgram was
            // called only after those assignments, so GLES rejected them and
            // the photo LUT path could silently render with uninitialized values.
            GLES30.glUseProgram(program)

            // Upload source bitmap (flip Y on readback so upload normal)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, workBitmap, 0)

            // Upload subject mask (or 1x1 zero texture)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskTex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            if (subjectMaskBitmap != null) {
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, subjectMaskBitmap, 0)
            } else {
                val empty = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, empty, 0)
                empty.recycle()
            }

            // Keep the 3D LUT sampler on its own texture unit even when no
            // LUT is selected. GLES requires active samplers of different types
            // (sampler2D source/mask and sampler3D LUT) to use distinct units.
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
            if (lut != null) {
                GLES30.glTexImage3D(
                    GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8,
                    lut.size, lut.size, lut.size, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, lut.toDirectByteBuffer()
                )
            } else {
                val neutralLut = ByteBuffer.allocateDirect(4)
                    .order(ByteOrder.nativeOrder())
                    .put(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
                    .apply { position(0) }
                GLES30.glTexImage3D(
                    GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8,
                    1, 1, 1, 0,
                    GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, neutralLut
                )
            }
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uLutTex"), 1)
            GLES30.glUniform1i(
                GLES30.glGetUniformLocation(program, "uHasLut"),
                if (lut != null) 1 else 0
            )

            GLES30.glViewport(0, 0, w, h)
            GLES30.glUseProgram(program)

            val quad: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(
                        floatArrayOf(
                            -1f, -1f, 0f, 0f,
                             1f, -1f, 1f, 0f,
                            -1f,  1f, 0f, 1f,
                             1f,  1f, 1f, 1f
                        )
                    )
                    position(0)
                }

            quad.position(0)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quad)
            quad.position(2)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quad)

            val identity4 = floatArrayOf(
                1f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0f,
                0f, 0f, 0f, 1f
            )
            val identity3 = floatArrayOf(
                1f, 0f, 0f,
                0f, 1f, 0f,
                0f, 0f, 1f
            )
            GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uTexMatrix"), 1, false, identity4, 0)
            GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(program, "uStabMatrix"), 1, false, identity3, 0)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uAspectScale"), 1f, 1f)
            // Photo processing has no horizon transform; explicitly disable
            // the preview-only blurred corner extension.
            GLES30.glUniform1f(
                GLES30.glGetUniformLocation(program, "uHorizonLockBackgroundScale"),
                1f
            )

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, srcTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uSourceTex"), 0)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskTex)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uSubjectMask"), 2)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uAiEnhance"), aiEnhanceAmount)

            if (lut != null) {
                GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uLutSize"), lut.size.toFloat())
                GLES30.glUniform3fv(GLES30.glGetUniformLocation(program, "uLutDomainMin"), 1, lut.domainMin, 0)
                GLES30.glUniform3fv(GLES30.glGetUniformLocation(program, "uLutDomainMax"), 1, lut.domainMax, 0)
            } else {
                GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uLutSize"), 1f)
                GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uLutDomainMin"), 0f, 0f, 0f)
                GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uLutDomainMax"), 1f, 1f, 1f)
            }

            GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uLutIntensity"), params.lutIntensity)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uContrast"), params.contrast)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uSaturation"), params.saturation)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uTemperature"), params.temperature)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uTint"), params.tint)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uHighlights"), params.highlights)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uShadows"), params.shadows)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uSharpness"), params.sharpness)
            GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uNoiseReduction"), params.noiseReduction)
            GLES30.glUniform2f(GLES30.glGetUniformLocation(program, "uTexelSize"), 1f / w, 1f / h)
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uCompareEnabled"), 0)

            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glFinish()

            val pixelBuf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixelBuf)
            pixelBuf.rewind()

            val outBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            outBitmap.copyPixelsFromBuffer(pixelBuf)
            if (workBitmap !== source) workBitmap.recycle()
            return outBitmap
        } finally {
            if (program != 0) GLES30.glDeleteProgram(program)
            GLES30.glDeleteTextures(3, texIds, 0)
            egl.destroySurface(surface)
            egl.release()
        }
    }
}

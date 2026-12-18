package com.example.steadycam.graphics

import android.opengl.GLES30
import android.util.Log

/**
 * OpenGL ES 3.00 shaders for real-time camera preview/video encoding and
 * high-resolution photograph processing with genuine 3D LUT sampling,
 * stabilization warp matrix, noise reduction, sharpening, and color grading.
 */
object CinematicShaders {

    val VERTEX_SHADER = """
        #version 300 es
        layout(location = 0) in vec4 aPosition;
        layout(location = 1) in vec2 aTexCoord;

        uniform mat4 uTexMatrix;
        uniform mat3 uStabMatrix;
        uniform vec2 uAspectScale;
        uniform int uRotateOutput90;

        out vec2 vTexCoord;
        out vec2 vScreenUv;

        void main() {
            gl_Position = aPosition;

            // In portrait capture mode the encoder surface stays landscape
            // (e.g. 3840x2160) for broad hardware codec compatibility. Rotate
            // its output UVs so the encoded pixels are upright after the MP4
            // 90-degree orientation hint is applied by the player.
            vec2 outputUv = aTexCoord;
            if (uRotateOutput90 == 1) {
                outputUv = vec2(1.0 - aTexCoord.y, aTexCoord.x);
            }
            vScreenUv = outputUv;

            // Center-based stabilization & crop compensation in aspect-corrected UV space
            vec2 centered = (outputUv - 0.5) * uAspectScale;
            vec3 warped = uStabMatrix * vec3(centered, 1.0);
            vec2 unwarpedUv = (warped.xy / max(0.0001, warped.z)) / uAspectScale + 0.5;

            vec4 camUv = uTexMatrix * vec4(unwarpedUv, 0.0, 1.0);
            vTexCoord = camUv.xy;
        }
    """.trimIndent()

    private fun buildFragmentShader(useExternalOes: Boolean, useSubjectMask: Boolean): String {
        val ext = if (useExternalOes) "#extension GL_OES_EGL_image_external_essl3 : require\n" else ""
        val samplerType = if (useExternalOes) "samplerExternalOES" else "sampler2D"
        val maskUniform = if (useSubjectMask) "uniform sampler2D uSubjectMask;\nuniform float uAiEnhance;\n" else ""
        val maskLogic = if (useSubjectMask) {
            """
            float subjectMask = texture(uSubjectMask, vScreenUv).r;
            // Subject gets gentle micro-contrast clarity; background gets slightly softer denoise
            float aiClarity = uAiEnhance * subjectMask * 0.14;
            color += (color - blurred) * aiClarity;
            color = mix(color, color * 1.04 - 0.015, uAiEnhance * subjectMask * 0.35);
            """.trimIndent()
        } else ""

        return """
            #version 300 es
            $ext
            precision highp float;
            precision mediump sampler3D;

            uniform $samplerType uSourceTex;
            uniform sampler3D uLutTex;
            $maskUniform

            uniform int uHasLut;
            uniform float uLutSize;
            uniform vec3 uLutDomainMin;
            uniform vec3 uLutDomainMax;
            uniform float uLutIntensity;

            uniform float uContrast;
            uniform float uSaturation;
            uniform float uTemperature;
            uniform float uTint;
            uniform float uHighlights;
            uniform float uShadows;
            uniform float uSharpness;
            uniform float uNoiseReduction;
            uniform vec2 uTexelSize;

            uniform int uCompareEnabled;
            uniform float uCompareSplit;

            in vec2 vTexCoord;
            in vec2 vScreenUv;
            out vec4 fragColor;

            vec3 sampleSource(vec2 uv) {
                return texture(uSourceTex, clamp(uv, 0.001, 0.999)).rgb;
            }

            void main() {
                vec3 orig = sampleSource(vTexCoord);

                if (uCompareEnabled == 1) {
                    if (abs(vScreenUv.x - uCompareSplit) < 0.003) {
                        fragColor = vec4(1.0, 0.78, 0.25, 1.0);
                        return;
                    }
                    if (vScreenUv.x < uCompareSplit) {
                        fragColor = vec4(orig, 1.0);
                        return;
                    }
                }

                vec3 color = orig;
                vec3 blurred = orig;

                // 1. Spatial edge-preserving noise reduction & sharpening (5-tap cross)
                if (uNoiseReduction > 0.01 || uSharpness > 0.01) {
                    vec3 n1 = sampleSource(vTexCoord + vec2(uTexelSize.x, 0.0));
                    vec3 n2 = sampleSource(vTexCoord - vec2(uTexelSize.x, 0.0));
                    vec3 n3 = sampleSource(vTexCoord + vec2(0.0, uTexelSize.y));
                    vec3 n4 = sampleSource(vTexCoord - vec2(0.0, uTexelSize.y));
                    blurred = (orig + n1 + n2 + n3 + n4) * 0.2;

                    if (uNoiseReduction > 0.01) {
                        float diff = length(orig - blurred);
                        // smoothstep requires edge0 < edge1. Protect strong edges
                        // from denoising and blend only low-contrast noise toward blur.
                        float edgeWeight = 1.0 - smoothstep(0.02, 0.18, diff);
                        color = mix(orig, blurred, uNoiseReduction * 0.75 * edgeWeight);
                    }
                    if (uSharpness > 0.01) {
                        vec3 detail = color - blurred;
                        color = clamp(color + detail * (uSharpness * 1.45), 0.0, 1.0);
                    }
                }

                $maskLogic

                // 2. White balance temperature & tint adjustment
                if (abs(uTemperature) > 0.005 || abs(uTint) > 0.005) {
                    color.r += uTemperature * 0.09 + uTint * 0.04;
                    color.g -= uTint * 0.07;
                    color.b -= uTemperature * 0.09 - uTint * 0.04;
                    color = clamp(color, 0.0, 1.0);
                }

                // 3. Shadows & Highlights selective luminance curve
                if (abs(uShadows) > 0.005 || abs(uHighlights) > 0.005) {
                    float lum = dot(color, vec3(0.2126, 0.7152, 0.0722));
                    float shadowMask = pow(1.0 - lum, 2.0);
                    float highlightMask = pow(lum, 2.0);
                    color += color * (uShadows * 0.45 * shadowMask);
                    color += (1.0 - color) * (uHighlights * 0.40 * highlightMask);
                    color = clamp(color, 0.0, 1.0);
                }

                // 4. Cinematic contrast pivot around 0.5
                if (abs(uContrast) > 0.005) {
                    float c = 1.0 + uContrast * 0.55;
                    color = clamp((color - 0.5) * c + 0.5, 0.0, 1.0);
                }

                // 5. Saturation
                if (abs(uSaturation) > 0.005) {
                    float lumS = dot(color, vec3(0.2126, 0.7152, 0.0722));
                    float s = 1.0 + uSaturation;
                    color = clamp(mix(vec3(lumS), color, s), 0.0, 1.0);
                }

                // 6. Genuine 3D LUT trilinear lookup
                if (uHasLut == 1 && uLutIntensity > 0.005) {
                    vec3 domainSpan = max(vec3(0.0001), uLutDomainMax - uLutDomainMin);
                    vec3 normalized = clamp((color - uLutDomainMin) / domainSpan, 0.0, 1.0);
                    float scale = (uLutSize - 1.0) / uLutSize;
                    float offset = 0.5 / uLutSize;
                    vec3 lutCoord = normalized * scale + offset;
                    vec3 graded = texture(uLutTex, lutCoord).rgb;
                    color = mix(color, graded, uLutIntensity);
                }

                fragColor = vec4(clamp(color, 0.0, 1.0), 1.0);
            }
        """.trimIndent()
    }

    val FRAGMENT_OES: String = buildFragmentShader(useExternalOes = true, useSubjectMask = false)
    val FRAGMENT_2D_AI: String = buildFragmentShader(useExternalOes = false, useSubjectMask = true)

    fun compileProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linkStatus, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (linkStatus[0] == 0) {
            val info = GLES30.glGetProgramInfoLog(program)
            GLES30.glDeleteProgram(program)
            error("GL Program link error: $info")
        }
        return program
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            Log.e("CinematicShaders", "Shader compile error:\n$log\n$src")
            GLES30.glDeleteShader(shader)
            error("GL Shader compile failed: $log")
        }
        return shader
    }
}

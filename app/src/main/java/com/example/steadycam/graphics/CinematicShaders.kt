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
        out vec2 vBackgroundTexCoord;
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

            // Preserve the unwarped camera image as a background source. When
            // stabilization rotates the foreground beyond the source rectangle,
            // the fragment shader uses a blurred version of this frame to fill
            // the newly exposed corners without zooming the sharp foreground.
            vec4 backgroundUv = uTexMatrix * vec4(outputUv, 0.0, 1.0);
            vBackgroundTexCoord = backgroundUv.xy;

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
            float aiClarity = uAiEnhance * subjectMask * 0.10;
            // Use only detail actually produced by the current processing pass.
            // The former implementation referenced a removed blur temporary,
            // which made the 2D AI shader fail compilation.
            vec3 detailSignal = color - orig;
            color += detailSignal * aiClarity;
            color = mix(color, color * 1.02 - 0.008, uAiEnhance * subjectMask * 0.20);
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
            // When Horizon Lock is active, fill exposed corners by mirroring
            // the transformed source itself. This keeps one coherent moving
            // image and avoids both digital zoom and a stationary backdrop.
            uniform int uHorizonLockEdgeFill;

            in vec2 vTexCoord;
            in vec2 vBackgroundTexCoord;
            in vec2 vScreenUv;
            out vec4 fragColor;

            vec3 sampleSource(vec2 uv) {
                return texture(uSourceTex, clamp(uv, 0.001, 0.999)).rgb;
            }

            // Mirror-repeat extension is continuous at the image boundary and
            // uses the same rotated frame. Unlike an unrotated blurred backdrop,
            // it cannot create a second stationary copy of the scene.
            vec2 mirrorRepeatUv(vec2 uv) {
                vec2 repeated = mod(uv, 2.0);
                return 1.0 - abs(repeated - 1.0);
            }

            // CAS-compatible transfer functions. Camera textures are gamma encoded;
            // adaptive sharpening is performed in linear light to avoid exaggerated
            // halos in midtones and highlights.
            vec3 srgbToLinear(vec3 value) {
                vec3 low = value / 12.92;
                vec3 high = pow((value + 0.055) / 1.055, vec3(2.4));
                return mix(low, high, step(vec3(0.04045), value));
            }

            vec3 linearToSrgb(vec3 value) {
                value = max(value, vec3(0.0));
                vec3 low = value * 12.92;
                vec3 high = 1.055 * pow(value, vec3(1.0 / 2.4)) - 0.055;
                return clamp(mix(low, high, step(vec3(0.0031308), value)), 0.0, 1.0);
            }

            // A gentle luminance-only shoulder/toe approximates a natural
            // photographic tone curve. It cannot recover clipped sensor data,
            // but it avoids hard clipping after small exposure/grade adjustments.
            vec3 applyNaturalToneCurve(vec3 inputColor) {
                const vec3 lumaWeights = vec3(0.2126, 0.7152, 0.0722);
                float luma = dot(inputColor, lumaWeights);
                float shadowMask = pow(1.0 - clamp(luma, 0.0, 1.0), 3.0);
                float highlightMask = pow(clamp(luma, 0.0, 1.0), 4.0);
                float adjustedLuma = clamp(
                    luma + 0.010 * shadowMask - 0.025 * highlightMask,
                    0.0,
                    1.0
                );
                float ratio = adjustedLuma / max(luma, 0.015);
                return clamp(inputColor * ratio, 0.0, 1.0);
            }

            // AMD FidelityFX CAS sharpen-only kernel (3x3 neighbourhood, no upscaling).
            // The original MIT-licensed reference and attribution are recorded in
            // THIRD_PARTY_NOTICES.md. This GLES 3.0 port uses the five axial samples
            // from the reference's no-scaling path.
            vec3 casSharpenLinear(
                vec3 center,
                vec3 north,
                vec3 south,
                vec3 east,
                vec3 west,
                float sharpness
            ) {
                vec3 minimumValue = min(center, min(min(north, south), min(east, west)));
                vec3 maximumValue = max(center, max(max(north, south), max(east, west)));

                // Contrast-adaptive negative-lobe amplitude. Flat regions receive
                // controlled sharpening; high-contrast edges automatically receive less.
                vec3 amplitude = clamp(
                    min(minimumValue, vec3(1.0) - maximumValue) /
                        max(maximumValue, vec3(0.0001)),
                    0.0,
                    1.0
                );
                amplitude = sqrt(amplitude);

                // Map the 0..1 UI control onto the CAS negative-lobe range.
                float peak = -1.0 / mix(8.0, 5.0, clamp(sharpness, 0.0, 1.0));
                float weight = amplitude.g * peak;
                float reciprocalWeight = 1.0 / (1.0 + 4.0 * weight);

                vec3 sharpened = (
                    (north + south + east + west) * weight + center
                ) * reciprocalWeight;
                return clamp(sharpened, 0.0, 1.0);
            }

            void main() {
                // Horizon Lock and EIS can expose pixels outside the rotated
                // source rectangle. Fill those areas from the unwarped frame
                // instead of forcing a larger digital crop. The sharp foreground
                // remains at native scale; only the uncovered background is soft.
                vec2 edgeDistance = min(vTexCoord, vec2(1.0) - vTexCoord);
                float signedInsideDistance = min(edgeDistance.x, edgeDistance.y);
                // Fully preserve valid source pixels at the frame boundary. Blend to
                // the soft backdrop only after the transformed UV leaves the source.
                float foregroundWeight = smoothstep(-0.012, 0.0, signedInsideDistance);

                vec3 orig = sampleSource(vTexCoord);
                // Avoid the nine-tap backdrop blur on pixels fully covered by
                // the transformed image. Most pixels take this fast path during
                // ordinary preview and stabilization, which keeps GPU cost low.
                if (foregroundWeight < 0.999) {
                    if (uHorizonLockEdgeFill == 1) {
                        // No zoom: reflect only the pixels needed beyond the
                        // rotated source bounds. The reflection follows the same
                        // stabilization matrix, so the whole frame rotates as one.
                        vec3 edgeFill = sampleSource(mirrorRepeatUv(vTexCoord));
                        orig = mix(edgeFill, orig, foregroundWeight);
                    } else {
                        vec2 backgroundUv = clamp(vBackgroundTexCoord, vec2(0.001), vec2(0.999));
                        vec2 blurStep = max(uTexelSize, vec2(1.0 / 4096.0)) * 3.0;
                        vec3 backdrop =
                            sampleSource(backgroundUv) +
                            sampleSource(backgroundUv + vec2(blurStep.x, 0.0)) +
                            sampleSource(backgroundUv - vec2(blurStep.x, 0.0)) +
                            sampleSource(backgroundUv + vec2(0.0, blurStep.y)) +
                            sampleSource(backgroundUv - vec2(0.0, blurStep.y)) +
                            sampleSource(backgroundUv + blurStep) +
                            sampleSource(backgroundUv - blurStep) +
                            sampleSource(backgroundUv + vec2(blurStep.x, -blurStep.y)) +
                            sampleSource(backgroundUv + vec2(-blurStep.x, blurStep.y));
                        backdrop = backdrop / 9.0;
                        orig = mix(backdrop, orig, foregroundWeight);
                    }
                }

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

                // 1. Contrast-adaptive sharpening (CAS) and optional edge-aware NR.
                // Reuse the same four axial texture reads for both operations.
                if (uNoiseReduction > 0.01 || uSharpness > 0.01) {
                    vec3 north = sampleSource(vTexCoord + vec2(0.0, uTexelSize.y));
                    vec3 south = sampleSource(vTexCoord - vec2(0.0, uTexelSize.y));
                    vec3 east = sampleSource(vTexCoord + vec2(uTexelSize.x, 0.0));
                    vec3 west = sampleSource(vTexCoord - vec2(uTexelSize.x, 0.0));

                    vec3 linearCenter = srgbToLinear(orig);
                    vec3 linearNorth = srgbToLinear(north);
                    vec3 linearSouth = srgbToLinear(south);
                    vec3 linearEast = srgbToLinear(east);
                    vec3 linearWest = srgbToLinear(west);

                    vec3 linearFiltered = linearCenter;
                    if (uSharpness > 0.01) {
                        linearFiltered = casSharpenLinear(
                            linearCenter,
                            linearNorth,
                            linearSouth,
                            linearEast,
                            linearWest,
                            uSharpness
                        );
                    }

                    if (uNoiseReduction > 0.01) {
                        vec3 linearBlurred = (
                            linearCenter + linearNorth + linearSouth +
                            linearEast + linearWest
                        ) * 0.2;
                        float localDifference = length(linearCenter - linearBlurred);
                        float edgeWeight = 1.0 - smoothstep(0.018, 0.12, localDifference);
                        linearFiltered = mix(
                            linearFiltered,
                            linearBlurred,
                            clamp(uNoiseReduction * 0.55 * edgeWeight, 0.0, 0.8)
                        );
                    }

                    color = linearToSrgb(linearFiltered);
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

                // Subtle natural roll-off is applied after all user grades.
                // Keep it luminance-preserving so skin hue and white balance stay stable.
                color = applyNaturalToneCurve(color);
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

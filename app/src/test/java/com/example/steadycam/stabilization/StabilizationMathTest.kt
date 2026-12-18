package com.example.steadycam.stabilization

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class StabilizationMathTest {

    @Test
    fun uprightPortraitGravityProducesZeroRoll() {
        val (_, roll) = HorizonLockEngine.computeAccelPitchRoll(0f, 9.81f, 0f)
        assertEquals(0f, roll, 0.01f)
    }

    @Test
    fun cropScaleIncreasesFor45DegreeHorizonLock() {
        val scale0 = StabilizationEngine.computeCropScaleForTransform(0f, 0f, 0f, 9f / 16f)
        val scale45 = StabilizationEngine.computeCropScaleForTransform((PI / 4.0).toFloat(), 0f, 0f, 9f / 16f)
        assertEquals(1.0f, scale0, 0.001f)
        assertTrue("Expected crop scale > 1.5 for 45 deg 9:16 rotation, got $scale45", scale45 > 1.5f)
    }

    @Test
    fun rotationAndTranslationCropAreCombinedForHorizonStabilization() {
        val rotation = (PI / 4.0).toFloat()
        val aspect = 9f / 16f
        val shiftX = 0.05f
        val shiftY = -0.04f

        val rotationOnly = StabilizationEngine.computeCropScaleForTransform(
            rotation, 0f, 0f, aspect
        )
        val translationOnly = StabilizationEngine.computeCropScaleForTransform(
            0f, shiftX, shiftY, aspect
        )
        val combined = StabilizationEngine.computeCropScaleForTransform(
            rotation, shiftX, shiftY, aspect
        )

        // The combined transform needs more crop than either operation alone.
        assertTrue(
            "Combined rotation + translation must exceed each individual crop",
            combined > maxOf(rotationOnly, translationOnly)
        )

        // Verify the combined scale satisfies the exact horizontal and vertical
        // source-bound constraints used by the aspect-correct shader coordinates.
        val sx = 1f
        val sy = 1f / aspect
        val c = kotlin.math.abs(kotlin.math.cos(rotation))
        val s = kotlin.math.abs(kotlin.math.sin(rotation))
        val requiredX = (c + s * (sy / sx)) / (1f - 2f * kotlin.math.abs(shiftX) / sx)
        val requiredY = (c + s * (sx / sy)) / (1f - 2f * kotlin.math.abs(shiftY) / sy)

        assertTrue("Horizontal crop is insufficient", combined + 0.001f >= requiredX)
        assertTrue("Vertical crop is insufficient", combined + 0.001f >= requiredY)
    }

    @Test
    fun horizonLockUsesNativeScaleToAvoidDigitalZoom() {
        assertEquals(
            "Horizon Lock must not digitally crop the source image",
            1f,
            StabilizationEngine.HORIZON_LOCK_NATIVE_SCALE,
            0f
        )
    }

    @Test
    fun horizonLockBlurFillCoversDiagonalCornersWithoutScalingForeground() {
        for (aspect in listOf(9f / 16f, 16f / 9f, 1f)) {
            val scaleX = if (aspect >= 1f) aspect else 1f
            val scaleY = if (aspect >= 1f) 1f else 1f / aspect
            val requiredX = kotlin.math.sqrt(1f + (scaleY / scaleX) * (scaleY / scaleX))
            val requiredY = kotlin.math.sqrt(1f + (scaleX / scaleY) * (scaleX / scaleY))
            val backgroundScale =
                StabilizationEngine.computeHorizonLockBackgroundScale(aspect)

            val requiredScale = maxOf(requiredX, requiredY)
            assertTrue(
                "Blurred background UV scale must stay within source bounds for aspect $aspect",
                backgroundScale > 0f && backgroundScale * requiredScale <= 1f
            )
            assertEquals(
                "Background fill must not alter the native-scale foreground",
                1f,
                StabilizationEngine.HORIZON_LOCK_NATIVE_SCALE,
                0f
            )
        }
    }

    @Test
    fun fusedWorldUpVectorProducesCounterRotationAngle() {
        val thirtyDegrees = Math.toRadians(30.0).toFloat()
        val upX = kotlin.math.sin(thirtyDegrees)
        val upY = kotlin.math.cos(thirtyDegrees)

        val roll = HorizonLockEngine.rollRadiansFromWorldUp(upX, upY)

        // HorizonCam's convention: camera image rotation is the negative
        // of the phone's clockwise roll for the standard back-camera mapping.
        assertEquals(-thirtyDegrees, roll, 0.001f)
    }

    @Test
    fun cameraImageRollSignFollowsSurfaceTextureOrientation() {
        val backCameraSt = floatArrayOf(
            0f, -1f, 0f, 0f,
            -1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            1f, 1f, 0f, 1f
        )
        val frontMirroredSt = floatArrayOf(
            0f, -1f, 0f, 0f,
            1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f
        )
        val frontUnmirroredSt = backCameraSt.copyOf()

        assertEquals(
            1f,
            HorizonLockEngine.cameraImageRollSign(false, backCameraSt),
            0f
        )
        assertEquals(
            1f,
            HorizonLockEngine.cameraImageRollSign(true, frontMirroredSt),
            0f
        )
        assertEquals(
            -1f,
            HorizonLockEngine.cameraImageRollSign(true, frontUnmirroredSt),
            0f
        )
    }

    @Test
    fun horizonLevelRollFilterSmoothsSuddenSensorChanges() {
        val filtered = StabilizationEngine.smoothHorizonLevelRoll(
            currentRoll = 0f,
            targetRoll = Math.toRadians(30.0).toFloat(),
            dtSeconds = 1f / 30f
        )

        assertTrue("Horizon Level should not snap directly to a noisy target", filtered > 0f)
        assertTrue(
            "Horizon Level should move only partway toward the target",
            filtered < Math.toRadians(30.0).toFloat()
        )
    }

    @Test
    fun horizonLevelRollFilterUsesShortestPathAcrossAngleWrap() {
        val current = Math.toRadians(179.0).toFloat()
        val target = Math.toRadians(-179.0).toFloat()
        val filtered = StabilizationEngine.smoothHorizonLevelRoll(
            currentRoll = current,
            targetRoll = target,
            dtSeconds = 1f / 30f
        )

        assertTrue(
            "Wrapped-angle smoothing should stay near 180 degrees, not rotate through zero",
            kotlin.math.abs(filtered) > Math.toRadians(170.0).toFloat()
        )
    }

    @Test
    fun gyroIntegrationUsesRealSampleTimestamps() {
        val samples = (0..4).map { index ->
            MotionSample(
                timestampNs = index * 10_000_000L,
                x = 1f,
                y = 2f,
                z = -0.5f
            )
        }

        val delta = GyroscopeMath.integrate(
            samples = samples,
            fromNs = 5_000_000L,
            toNs = 35_000_000L
        )

        assertEquals(0.03f, delta.x, 0.0001f)
        assertEquals(0.06f, delta.y, 0.0001f)
        assertEquals(-0.015f, delta.z, 0.0001f)
    }

    @Test
    fun gyroIntegrationRejectsLongSensorGapsInsteadOfInventingMotion() {
        val samples = listOf(
            MotionSample(0L, 3f, 3f, 3f),
            MotionSample(80_000_000L, 3f, 3f, 3f)
        )

        val delta = GyroscopeMath.integrate(
            samples = samples,
            fromNs = 0L,
            toNs = 80_000_000L
        )

        assertEquals(0f, delta.x, 0f)
        assertEquals(0f, delta.y, 0f)
        assertEquals(0f, delta.z, 0f)
    }

    @Test
    fun gyroIntegrationRejectsDroppedFrameWindows() {
        val samples = listOf(
            MotionSample(0L, 5f, 5f, 5f),
            MotionSample(20_000_000L, 5f, 5f, 5f),
            MotionSample(40_000_000L, 5f, 5f, 5f),
            MotionSample(160_000_000L, 5f, 5f, 5f)
        )

        val delta = GyroscopeMath.integrate(
            samples = samples,
            fromNs = 0L,
            toNs = 160_000_000L
        )

        assertEquals(0f, delta.x, 0f)
        assertEquals(0f, delta.y, 0f)
        assertEquals(0f, delta.z, 0f)
    }

    @Test
    fun gyroAxesMapThroughIdentityCameraTextureTransform() {
        val identity = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val out = FloatArray(2)

        val mapped = StabilizationEngine.mapGyroMotionToImageAxes(
            deviceYaw = 0.4f,
            devicePitch = -0.2f,
            textureMatrix = identity,
            out = out
        )

        assertTrue(mapped)
        assertEquals(0.4f, out[0], 0.0001f)
        assertEquals(-0.2f, out[1], 0.0001f)
    }

    @Test
    fun gyroAxesSwapAndChangeSignForRotatedCameraTexture() {
        // A 90-degree rotation in the 2D camera texture transform.
        val rotated = floatArrayOf(
            0f, 1f, 0f, 0f,
            -1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
        val out = FloatArray(2)

        val mapped = StabilizationEngine.mapGyroMotionToImageAxes(
            deviceYaw = 1f,
            devicePitch = 0f,
            textureMatrix = rotated,
            out = out
        )

        assertTrue(mapped)
        assertEquals(0f, out[0], 0.0001f)
        assertEquals(-1f, out[1], 0.0001f)
    }

    @Test
    fun gyroRollCorrectionFollowsCameraImageOrientation() {
        assertEquals(
            0.12f,
            StabilizationEngine.mapRollCorrectionToCameraImage(0.12f, 1f),
            0.0001f
        )
        assertEquals(
            -0.12f,
            StabilizationEngine.mapRollCorrectionToCameraImage(0.12f, -1f),
            0.0001f
        )
        assertEquals(
            0.12f,
            StabilizationEngine.mapRollCorrectionToCameraImage(0.12f, 0f),
            0.0001f
        )
    }

    @Test
    fun gyroStabilizationDeadbandRemovesTinyAngularNoise() {
        assertEquals(
            0f,
            StabilizationEngine.applyAngularDeadband(0.002f, 0.0035f),
            0f
        )
        assertEquals(
            0.0065f,
            StabilizationEngine.applyAngularDeadband(0.01f, 0.0035f),
            0.00001f
        )
    }

    @Test
    fun angleNormalizationWrapsWithinMinusPiToPi() {
        val wrapped = HorizonLockEngine.normalizeAngleRad((3.0 * PI).toFloat())
        assertTrue(wrapped <= PI.toFloat() + 0.001f && wrapped >= -PI.toFloat() - 0.001f)
    }
    @Test
    fun angleAwareHorizonCropKeepsTheWholeImageInsideForEveryRollAngle() {
        val aspect = 9f / 16f
        val aspectScaleX = 1f
        val aspectScaleY = 1f / aspect

        val levelScale = StabilizationEngine.computeCropScaleForTransform(
            rotationRad = 0f,
            shiftX = 0f,
            shiftY = 0f,
            aspectRatio = aspect
        )
        assertEquals("A level horizon should not add digital zoom", 1f, levelScale, 0.001f)

        for (degrees in 0..360) {
            val angle = Math.toRadians(degrees.toDouble()).toFloat()
            val cosA = kotlin.math.abs(kotlin.math.cos(angle))
            val sinA = kotlin.math.abs(kotlin.math.sin(angle))
            val minimumHorizontalScale =
                cosA + sinA * (aspectScaleY / aspectScaleX)
            val minimumVerticalScale =
                cosA + sinA * (aspectScaleX / aspectScaleY)

            val actualScale = StabilizationEngine.computeCropScaleForTransform(
                rotationRad = angle,
                shiftX = 0f,
                shiftY = 0f,
                aspectRatio = aspect
            )

            assertTrue(
                "Horizon crop is too small at $degrees degrees: $actualScale < $minimumHorizontalScale",
                actualScale + 0.001f >= minimumHorizontalScale
            )
            assertTrue(
                "Horizon crop is too small at $degrees degrees: $actualScale < $minimumVerticalScale",
                actualScale + 0.001f >= minimumVerticalScale
            )
        }
    }

}

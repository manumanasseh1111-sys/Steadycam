package com.example.steadycam.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubjectTrackingEngineTest {

    @Test
    fun tapSelectionLocksOntoContainingSubjectAndTracksAcrossFrames() {
        val engine = SubjectTrackingEngine()
        val person = DetectedSubject(42, SubjectKind.PERSON, "Person", NormRect(0.2f, 0.2f, 0.5f, 0.8f), 0.9f)
        val chair = DetectedSubject(99, SubjectKind.OBJECT, "Chair", NormRect(0.6f, 0.5f, 0.9f, 0.9f), 0.8f)

        engine.selectTargetAt(0.7f, 0.7f)
        val (frame1, focus1) = engine.updateFrame(listOf(person, chair), nowMs = 1000L)
        val locked1 = frame1.firstOrNull { it.isLockedTarget }
        assertNotNull(locked1)
        assertEquals(99, locked1?.trackingId)
        assertNotNull(focus1)

        // Frame 2: trackingId lost (null), slightly shifted box -> IOU fallback keeps lock
        val shiftedChair = DetectedSubject(null, SubjectKind.OBJECT, "Chair", NormRect(0.62f, 0.52f, 0.92f, 0.90f), 0.82f)
        val (frame2, _) = engine.updateFrame(listOf(person, shiftedChair), nowMs = 1150L)
        val locked2 = frame2.firstOrNull { it.isLockedTarget }
        assertEquals("Chair", locked2?.label)
        assertTrue(SubjectTrackingEngine.computeIou(chair.normalizedBox, shiftedChair.normalizedBox) > 0.5f)
    }
}

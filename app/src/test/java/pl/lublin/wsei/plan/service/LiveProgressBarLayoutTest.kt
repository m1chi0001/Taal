package pl.lublin.wsei.plan.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.lublin.wsei.plan.domain.model.ClassEvent
import pl.lublin.wsei.plan.domain.model.ClassType
import pl.lublin.wsei.plan.domain.model.DataSourceOrigin
import pl.lublin.wsei.plan.domain.model.DeliveryMode
import pl.lublin.wsei.plan.domain.model.Lecturer
import pl.lublin.wsei.plan.domain.model.Room
import pl.lublin.wsei.plan.domain.model.Subject
import pl.lublin.wsei.plan.domain.model.TimeSlot

class LiveProgressBarLayoutTest {

    private val minute = 60_000L
    private val base = 1_764_496_500_000L // arbitrary anchor

    private fun event(id: String, startMin: Int, endMin: Int) = ClassEvent(
        id = id,
        dateIso = "2026-11-30",
        subject = Subject(id, "Przedmiot $id", id, 5),
        classType = ClassType.PROJECT,
        lecturer = Lecturer("l1", "dr", "Jan", "Kowalski"),
        room = Room("408A", "Projektowa 4"),
        timeSlot = TimeSlot(base + startMin * minute, base + endMin * minute, "10:00", "11:30"),
        groupCode = "LAB-1",
        deliveryMode = DeliveryMode.ON_SITE,
        origin = DataSourceOrigin.APR_WD_API
    )

    @Test
    fun `ongoing class receives dominant visual width while past and upcoming segments stay compact`() {
        // 4 classes + 3 breaks (exact structure from demo day)
        val day = listOf(
            event("c1", 0, 90),
            event("c2", 105, 195),
            event("c3", 210, 300),
            event("c4", 310, 400)
        )
        val segments = LiveProgressBarLayout.buildDaySegments(day)
        assertEquals(7, segments.size) // C1, B1, C2, B2, C3, B3, C4

        // 38 minutes into C2 (105 + 38 = 143)
        val now = base + 143 * minute
        val focusIdx = LiveProgressBarLayout.focusedSegmentIndex(segments, now)
        assertEquals(2, focusIdx)

        val lengths = LiveProgressBarLayout.computeSegmentLengths(segments, now)
        assertEquals(LiveProgressBarLayout.TOTAL_UNITS, lengths.sum())
        // Active class C2 gets > 70% of the bar; inactive classes & breaks stay compact (< 8% each)
        assertTrue("Expected active segment >= 700 units, got ${lengths[2]}", lengths[2] >= 700)
        lengths.forEachIndexed { idx, len ->
            if (idx != 2) assertTrue("Expected inactive segment < 80, got $len", len < 80)
        }

        // Visual progress sits past C1 + B1 and ~42% inside C2
        val progress = LiveProgressBarLayout.computeVisualProgress(segments, lengths, now)
        val beforeActive = lengths[0] + lengths[1]
        assertTrue(progress > beforeActive + lengths[2] / 3)
        assertTrue(progress < beforeActive + lengths[2] / 2)
    }

    @Test
    fun `active break becomes the focused wide segment during break between classes`() {
        val day = listOf(
            event("c1", 0, 90),
            event("c2", 105, 195)
        )
        val segments = LiveProgressBarLayout.buildDaySegments(day)
        assertEquals(3, segments.size)

        val midBreak = base + 97 * minute
        assertEquals(1, LiveProgressBarLayout.focusedSegmentIndex(segments, midBreak))
        val lengths = LiveProgressBarLayout.computeSegmentLengths(segments, midBreak)
        assertEquals(LiveProgressBarLayout.TOTAL_UNITS, lengths.sum())
        assertTrue(lengths[1] >= 800)
    }

    @Test
    fun `single class day uses full 1000 units`() {
        val segments = LiveProgressBarLayout.buildDaySegments(listOf(event("only", 0, 90)))
        val lengths = LiveProgressBarLayout.computeSegmentLengths(segments, base + 45 * minute)
        assertEquals(listOf(1000), lengths)
        assertEquals(500, LiveProgressBarLayout.computeVisualProgress(segments, lengths, base + 45 * minute))
    }
}

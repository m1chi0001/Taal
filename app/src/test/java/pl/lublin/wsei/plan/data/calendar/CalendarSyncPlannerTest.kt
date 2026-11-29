package pl.lublin.wsei.plan.data.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarSyncPlannerTest {

    private fun desired(
        eventId: String,
        title: String = "Kryptografia (Laboratorium)",
        location: String = "Sala 312C, Projektowa 4",
        startMillis: Long = 1_764_500_000_000L,
        endMillis: Long = 1_764_505_400_000L
    ): DesiredCalendarEvent {
        val key = CalendarSyncPlanner.syncKey(eventId)
        return DesiredCalendarEvent(
            key = key,
            title = title,
            location = location,
            description = "Grupa: LAB-1\n\nWyeksportowano z Taal [taal:$key]",
            startMillis = startMillis,
            endMillis = endMillis,
            timeZone = "Europe/Warsaw"
        )
    }

    @Test
    fun `extractKey reads from custom app uri or falls back to description marker`() {
        val key = CalendarSyncPlanner.syncKey("wd_101_2026-12-05_09:45")
        assertEquals(20, key.length)
        assertEquals(key, CalendarSyncPlanner.extractKey("taal://class/$key", ""))
        // When Google Calendar strips CUSTOM_APP_URI after cloud sync:
        assertEquals(key, CalendarSyncPlanner.extractKey(null, "Grupa: LAB-1\n[taal:$key]\n"))
        assertNull(CalendarSyncPlanner.extractKey(null, "Prywatne spotkanie użytkownika"))
    }

    @Test
    fun `re-sync is idempotent with zero updates even when provider dropped custom app columns or added trailing newline`() {
        val item = desired("wd_101_2026-12-05_09:45")
        val existingFromCloud = ExistingCalendarEvent(
            id = 42L,
            key = item.key,
            title = item.title,
            location = item.location + " ",
            description = item.description + "\n",
            startMillis = item.startMillis,
            endMillis = item.endMillis,
            timeZone = "" // provider cleared timezone string
        )
        val plan = CalendarSyncPlanner.plan(
            existing = listOf(existingFromCloud),
            desired = listOf(item),
            orphanWindowStartMillis = item.startMillis - 86_400_000L,
            orphanWindowEndMillis = item.endMillis + 86_400_000L
        )
        assertTrue(plan.toInsert.isEmpty())
        assertTrue(plan.toUpdate.isEmpty())
        assertTrue(plan.toDeleteIds.isEmpty())
    }

    @Test
    fun `updates changed room, deletes duplicates, and deletes cancelled edge-of-semester class inside window`() {
        val keptChanged = desired("wd_1", location = "Sala 408A, Projektowa 4", startMillis = 2_000L, endMillis = 3_000L)
        val addedNew = desired("wd_2", startMillis = 4_000L, endMillis = 5_000L)
        val cancelledEdgeKey = CalendarSyncPlanner.syncKey("wd_cancelled_last_zjazd")

        val existing = listOf(
            // Old room -> should update
            ExistingCalendarEvent(10L, keptChanged.key, keptChanged.title, "Sala 101", keptChanged.description, 2_000L, 3_000L, "Europe/Warsaw"),
            // Duplicate of keptChanged -> should delete
            ExistingCalendarEvent(11L, keptChanged.key, keptChanged.title, keptChanged.location, keptChanged.description, 2_000L, 3_000L, "Europe/Warsaw"),
            // Cancelled class AFTER max(desired), but inside the 4-month sync window -> should delete!
            ExistingCalendarEvent(12L, cancelledEdgeKey, "Odwołane", "Sala 202", "[taal:$cancelledEdgeKey]", 9_000L, 9_500L, "Europe/Warsaw"),
            // Historical Taal event outside sync window -> preserved!
            ExistingCalendarEvent(13L, CalendarSyncPlanner.syncKey("old_sem"), "Stare", "Sala 1", "[taal:x]", 100L, 200L, "Europe/Warsaw")
        )

        val plan = CalendarSyncPlanner.plan(
            existing = existing,
            desired = listOf(keptChanged, addedNew),
            orphanWindowStartMillis = 1_000L,
            orphanWindowEndMillis = 10_000L
        )

        assertEquals(listOf(addedNew), plan.toInsert)
        assertEquals(listOf(10L to keptChanged), plan.toUpdate)
        assertEquals(listOf(11L, 12L), plan.toDeleteIds)
    }
}

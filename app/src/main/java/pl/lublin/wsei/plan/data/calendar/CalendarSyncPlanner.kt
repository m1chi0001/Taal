package pl.lublin.wsei.plan.data.calendar

import java.security.MessageDigest

/** Desired calendar representation of a single [pl.lublin.wsei.plan.domain.model.ClassEvent]. */
data class DesiredCalendarEvent(
    val key: String,
    val title: String,
    val location: String,
    val description: String,
    val startMillis: Long,
    val endMillis: Long,
    val timeZone: String
)

/** Existing Taal-owned row read back from `CalendarContract.Events`. */
data class ExistingCalendarEvent(
    val id: Long,
    val key: String,
    val title: String,
    val location: String,
    val description: String,
    val startMillis: Long,
    val endMillis: Long,
    val timeZone: String
) {
    /**
     * Semantic equality against [desired].
     *
     * Intentionally ignores `CUSTOM_APP_PACKAGE` / `CUSTOM_APP_URI` and trims trailing whitespace:
     * cloud sync adapters (Google Calendar, Exchange) frequently drop custom-app columns or trim
     * descriptions on server round-trips, which previously caused every event to be re-updated on
     * every sync even when nothing changed.
     */
    fun matchesSemantic(desired: DesiredCalendarEvent): Boolean =
        title.trim() == desired.title.trim() &&
            location.trim() == desired.location.trim() &&
            description.trim() == desired.description.trim() &&
            startMillis == desired.startMillis &&
            endMillis == desired.endMillis &&
            (timeZone.isBlank() || timeZone == desired.timeZone)
}

/** Pure diff output computed by [CalendarSyncPlanner.plan]. */
data class CalendarSyncPlan(
    val toInsert: List<DesiredCalendarEvent>,
    val toUpdate: List<Pair<Long, DesiredCalendarEvent>>,
    val toDeleteIds: List<Long>
)

/**
 * Pure, Android-free reconciliation planner for exporting the schedule into a device calendar.
 */
object CalendarSyncPlanner {
    const val APP_URI_PREFIX = "taal://class/"
    const val MARKER_PREFIX = "[taal:"
    private val KEY_REGEX = Regex("[0-9a-f]{20}")
    private val MARKER_REGEX = Regex("\\[taal:([0-9a-f]{20})]")

    /** Deterministic 20-hex-char sync key compatible with all previous Taal versions. */
    fun syncKey(eventId: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(eventId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(20)

    /** Extracts a Taal sync key from either `CUSTOM_APP_URI` or the `[taal:<key>]` description footer. */
    fun extractKey(appUri: String?, description: String?): String? =
        appUri?.takeIf { it.startsWith(APP_URI_PREFIX) }
            ?.removePrefix(APP_URI_PREFIX)
            ?.takeIf { KEY_REGEX.matches(it) }
            ?: description?.let { MARKER_REGEX.find(it)?.groupValues?.get(1) }

    /**
     * Reconciles [existing] Taal events in the target calendar against [desired] events:
     * - Matching keys are kept if semantically identical, or updated if changed; duplicate rows
     *   sharing the same key are deleted.
     * - Orphaned Taal events whose `startMillis` falls inside `[orphanWindowStartMillis..orphanWindowEndMillis]`
     *   are deleted — including cancelled classes at the start or end of the semester that would
     *   fall outside `min(desired)..max(desired)`.
     */
    fun plan(
        existing: List<ExistingCalendarEvent>,
        desired: List<DesiredCalendarEvent>,
        orphanWindowStartMillis: Long,
        orphanWindowEndMillis: Long
    ): CalendarSyncPlan {
        // Keep the first occurrence per key (deterministic order).
        val desiredByKey = LinkedHashMap<String, DesiredCalendarEvent>(desired.size)
        for (item in desired) {
            desiredByKey.putIfAbsent(item.key, item)
        }

        val effectiveStart = desired.minOfOrNull { it.startMillis }
            ?.let { minOf(orphanWindowStartMillis, it) }
            ?: orphanWindowStartMillis
        val effectiveEnd = desired.maxOfOrNull { it.endMillis }
            ?.let { maxOf(orphanWindowEndMillis, it) }
            ?: orphanWindowEndMillis

        val toUpdate = ArrayList<Pair<Long, DesiredCalendarEvent>>()
        val toDeleteIds = ArrayList<Long>()
        val matchedKeys = HashSet<String>(desiredByKey.size)

        for (row in existing) {
            val target = desiredByKey[row.key]
            when {
                target != null && matchedKeys.add(row.key) -> {
                    if (!row.matchesSemantic(target)) {
                        toUpdate += row.id to target
                    }
                }
                // Duplicate row of an already-matched key, or cancelled class inside the sync window.
                target != null || row.startMillis in effectiveStart..effectiveEnd -> {
                    toDeleteIds += row.id
                }
            }
        }

        val toInsert = desiredByKey.values.filterNot { it.key in matchedKeys }
        return CalendarSyncPlan(
            toInsert = toInsert,
            toUpdate = toUpdate,
            toDeleteIds = toDeleteIds
        )
    }
}

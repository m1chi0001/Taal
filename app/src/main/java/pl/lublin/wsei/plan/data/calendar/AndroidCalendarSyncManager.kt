package pl.lublin.wsei.plan.data.calendar

import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pl.lublin.wsei.plan.R
import pl.lublin.wsei.plan.data.local.LocalizedStrings
import pl.lublin.wsei.plan.domain.calendar.CalendarSyncManager
import pl.lublin.wsei.plan.domain.calendar.CalendarSyncResult
import pl.lublin.wsei.plan.domain.calendar.DeviceCalendar
import pl.lublin.wsei.plan.domain.model.ClassEvent
import pl.lublin.wsei.plan.l10n.labelRes
import pl.lublin.wsei.plan.l10n.localizedLabel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

/** Failure of a calendar operation with a localized user-facing [message]. */
class CalendarSyncException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * [CalendarSyncManager] backed by Android `CalendarContract`.
 *
 * ### How Taal recognises its own events
 * Every exported class carries a deterministic 20-hex-char SHA-256 key stored in both:
 * 1. `CUSTOM_APP_PACKAGE` + `CUSTOM_APP_URI` (`taal://class/<key>`), and
 * 2. a `[taal:<key>]` footer line in `DESCRIPTION` (fallback for cloud sync adapters such as Google
 *    Calendar or Exchange that drop custom-app columns on server round-trips).
 *
 * User events without a Taal marker are never modified or deleted.
 */
@Singleton
class AndroidCalendarSyncManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val strings: LocalizedStrings
) : CalendarSyncManager {

    private val resolver get() = context.contentResolver

    override suspend fun listWritableCalendars(): Result<List<DeviceCalendar>> = calendarCall {
        val projection = arrayOf(
            Calendars._ID,
            Calendars.CALENDAR_DISPLAY_NAME,
            Calendars.ACCOUNT_NAME,
            Calendars.OWNER_ACCOUNT,
            Calendars.CALENDAR_COLOR,
            Calendars.IS_PRIMARY,
            Calendars.VISIBLE
        )
        // Include secondary user calendars (e.g. a dedicated "Studia / WSEI" calendar) even when
        // currently unchecked in the device Calendar app's visibility toggle; skip deleted rows.
        val selection = "${Calendars.DELETED} = 0 AND ${Calendars.CALENDAR_ACCESS_LEVEL} >= ?"
        val args = arrayOf(Calendars.CAL_ACCESS_CONTRIBUTOR.toString())
        data class RawCalendar(val calendar: DeviceCalendar, val visible: Boolean)
        val raw = mutableListOf<RawCalendar>()
        resolver.query(Calendars.CONTENT_URI, projection, selection, args, null)?.use { c ->
            val idCol = c.getColumnIndexOrThrow(Calendars._ID)
            val nameCol = c.getColumnIndexOrThrow(Calendars.CALENDAR_DISPLAY_NAME)
            val accountCol = c.getColumnIndexOrThrow(Calendars.ACCOUNT_NAME)
            val ownerCol = c.getColumnIndexOrThrow(Calendars.OWNER_ACCOUNT)
            val colorCol = c.getColumnIndexOrThrow(Calendars.CALENDAR_COLOR)
            val primaryCol = c.getColumnIndexOrThrow(Calendars.IS_PRIMARY)
            val visibleCol = c.getColumnIndexOrThrow(Calendars.VISIBLE)
            while (c.moveToNext()) {
                val account = c.stringOrEmpty(accountCol)
                val owner = c.stringOrEmpty(ownerCol)
                val isVisible = !c.isNull(visibleCol) && c.getInt(visibleCol) == 1
                raw += RawCalendar(
                    calendar = DeviceCalendar(
                        id = c.getLong(idCol),
                        displayName = c.stringOrEmpty(nameCol)
                            .ifBlank { account.ifBlank { strings.get(R.string.calendar_unnamed) } },
                        accountName = account,
                        colorArgb = if (c.isNull(colorCol)) null else c.getInt(colorCol),
                        isPrimary = (!c.isNull(primaryCol) && c.getInt(primaryCol) == 1) ||
                            (account.isNotBlank() && account.equals(owner, ignoreCase = true))
                    ),
                    visible = isVisible
                )
            }
        }
        raw.sortedWith(
            compareByDescending<RawCalendar> { it.calendar.isPrimary }
                .thenByDescending { it.visible }
                .thenBy { it.calendar.accountName.lowercase() }
                .thenBy { it.calendar.displayName.lowercase() }
        ).map { it.calendar }
    }

    override suspend fun syncEvents(
        calendarId: Long,
        events: List<ClassEvent>,
        hideLecturer: Boolean
    ): Result<CalendarSyncResult> = calendarCall {
        val wasVisible = requireWritableCalendar(calendarId)
        if (!wasVisible) {
            // Ensure the target calendar is marked visible so exported classes appear in the Calendar app.
            runCatching {
                val cv = ContentValues().apply { put(Calendars.VISIBLE, 1) }
                resolver.update(ContentUris.withAppendedId(Calendars.CONTENT_URI, calendarId), cv, null, null)
            }
        }

        val desired = events
            .filter { it.timeSlot.endEpochMillis > it.timeSlot.startEpochMillis }
            .sortedBy { it.timeSlot.startEpochMillis }
            .map { event -> toDesiredEvent(event, hideLecturer) }

        val todayWarsaw = LocalDate.now(WARSAW)
        val defaultWindowStart = todayWarsaw.minusMonths(1).atStartOfDay(WARSAW).toInstant().toEpochMilli()
        val defaultWindowEnd = todayWarsaw.plusMonths(3).atStartOfDay(WARSAW).toInstant().toEpochMilli() - 1L
        val rangeStart = desired.minOfOrNull { startOfDay(it.startMillis) }
            ?.let { minOf(defaultWindowStart, it) }
            ?: defaultWindowStart
        val rangeEnd = desired.maxOfOrNull { endOfDay(it.endMillis) }
            ?.let { maxOf(defaultWindowEnd, it) }
            ?: defaultWindowEnd

        val existing = queryTaalEvents(calendarId)
        val plan = CalendarSyncPlanner.plan(
            existing = existing,
            desired = desired,
            orphanWindowStartMillis = rangeStart,
            orphanWindowEndMillis = rangeEnd
        )

        val ops = ArrayList<ContentProviderOperation>(
            plan.toInsert.size + plan.toUpdate.size + plan.toDeleteIds.size
        )
        for (id in plan.toDeleteIds) {
            ops += ContentProviderOperation.newDelete(eventUri(id)).build()
        }
        for ((id, item) in plan.toUpdate) {
            ops += ContentProviderOperation.newUpdate(eventUri(id))
                .withValues(eventValues(calendarId, item))
                .build()
        }
        for (item in plan.toInsert) {
            ops += ContentProviderOperation.newInsert(Events.CONTENT_URI)
                .withValues(eventValues(calendarId, item))
                .build()
        }
        applyInBatches(ops)
        CalendarSyncResult(
            inserted = plan.toInsert.size,
            updated = plan.toUpdate.size,
            deleted = plan.toDeleteIds.size
        )
    }

    override suspend fun removeSyncedEvents(calendarId: Long): Result<Int> = calendarCall {
        requireWritableCalendar(calendarId)
        val ops = queryTaalEvents(calendarId).map {
            ContentProviderOperation.newDelete(eventUri(it.id)).build()
        }
        applyInBatches(ops)
        ops.size
    }

    // ---------------------------------------------------------------------------------------------

    /** Validates calendar write access and returns whether `Calendars.VISIBLE == 1`. */
    private fun requireWritableCalendar(calendarId: Long): Boolean {
        var writable = false
        var visible = true
        resolver.query(
            ContentUris.withAppendedId(Calendars.CONTENT_URI, calendarId),
            arrayOf(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.VISIBLE),
            null,
            null,
            null
        )?.use { c ->
            if (c.moveToFirst()) {
                writable = c.getInt(0) >= Calendars.CAL_ACCESS_CONTRIBUTOR
                visible = !c.isNull(1) && c.getInt(1) == 1
            }
        }
        if (!writable) throw CalendarSyncException(strings.get(R.string.calendar_error_unavailable))
        return visible
    }

    private fun queryTaalEvents(calendarId: Long): List<ExistingCalendarEvent> {
        val projection = arrayOf(
            Events._ID,
            Events.TITLE,
            Events.EVENT_LOCATION,
            Events.DESCRIPTION,
            Events.DTSTART,
            Events.DTEND,
            Events.EVENT_TIMEZONE,
            Events.CUSTOM_APP_URI
        )
        val selection = "${Events.CALENDAR_ID} = ? AND ${Events.DELETED} = 0 AND " +
            "(${Events.CUSTOM_APP_PACKAGE} = ? OR ${Events.DESCRIPTION} LIKE ?)"
        val args = arrayOf(calendarId.toString(), context.packageName, "%${CalendarSyncPlanner.MARKER_PREFIX}%")
        val result = mutableListOf<ExistingCalendarEvent>()
        resolver.query(Events.CONTENT_URI, projection, selection, args, "${Events.DTSTART} ASC")?.use { c ->
            while (c.moveToNext()) {
                val description = c.stringOrEmpty(3)
                val appUri = c.stringOrEmpty(7)
                val key = CalendarSyncPlanner.extractKey(appUri, description) ?: continue
                val dtStart = c.getLong(4)
                result += ExistingCalendarEvent(
                    id = c.getLong(0),
                    key = key,
                    title = c.stringOrEmpty(1),
                    location = c.stringOrEmpty(2),
                    description = description,
                    startMillis = dtStart,
                    endMillis = if (c.isNull(5)) dtStart else c.getLong(5),
                    timeZone = c.stringOrEmpty(6)
                )
            }
        }
        return result
    }

    private fun toDesiredEvent(event: ClassEvent, hideLecturer: Boolean): DesiredCalendarEvent {
        val key = CalendarSyncPlanner.syncKey(event.id)
        return DesiredCalendarEvent(
            key = key,
            title = strings.get(
                R.string.calendar_event_title,
                event.subject.name,
                strings.get(event.classType.labelRes)
            ),
            location = location(event),
            description = description(key, event, hideLecturer),
            startMillis = event.timeSlot.startEpochMillis,
            endMillis = event.timeSlot.endEpochMillis,
            timeZone = TIME_ZONE
        )
    }

    private fun eventValues(calendarId: Long, item: DesiredCalendarEvent): ContentValues = ContentValues().apply {
        put(Events.CALENDAR_ID, calendarId)
        put(Events.TITLE, item.title)
        put(Events.EVENT_LOCATION, item.location)
        put(Events.DESCRIPTION, item.description)
        put(Events.DTSTART, item.startMillis)
        put(Events.DTEND, item.endMillis)
        put(Events.EVENT_TIMEZONE, item.timeZone)
        put(Events.EVENT_END_TIMEZONE, item.timeZone)
        put(Events.ALL_DAY, 0)
        put(Events.AVAILABILITY, Events.AVAILABILITY_BUSY)
        put(Events.STATUS, Events.STATUS_CONFIRMED)
        put(Events.CUSTOM_APP_PACKAGE, context.packageName)
        put(Events.CUSTOM_APP_URI, CalendarSyncPlanner.APP_URI_PREFIX + item.key)
    }

    private fun location(event: ClassEvent): String =
        listOfNotNull(event.room.localizedLabel(strings.context()), event.room.addressLabel)
            .filter { it.isNotBlank() }
            .joinToString(", ")

    private fun description(key: String, event: ClassEvent, hideLecturer: Boolean): String {
        val lines = mutableListOf<String>()
        if (!hideLecturer && event.lecturer.hasName) {
            lines += strings.get(R.string.calendar_event_lecturer, event.lecturer.fullDisplayName)
        }
        if (event.groupCode.isNotBlank()) {
            lines += strings.get(R.string.calendar_event_group, event.groupCode)
        }
        lines += strings.get(R.string.calendar_event_mode, strings.get(event.deliveryMode.labelRes))
        event.passingForm?.takeIf { it.isNotBlank() }?.let {
            lines += strings.get(R.string.calendar_event_passing_form, it)
        }
        event.notes?.takeIf { it.isNotBlank() }?.let {
            lines += it
        }
        event.incidentAlert?.takeIf { it.isNotBlank() }?.let {
            lines += strings.get(R.string.calendar_event_alert, it)
        }
        lines += ""
        lines += strings.get(R.string.calendar_event_footer) + " ${CalendarSyncPlanner.MARKER_PREFIX}$key]"
        return lines.joinToString("\n")
    }

    private fun applyInBatches(ops: List<ContentProviderOperation>) {
        if (ops.isEmpty()) return
        ops.chunked(BATCH_SIZE).forEach { chunk ->
            resolver.applyBatch(CalendarContract.AUTHORITY, ArrayList(chunk))
        }
    }

    private suspend fun <T> calendarCall(block: suspend () -> T): Result<T> = withContext(Dispatchers.IO) {
        try {
            Result.success(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: CalendarSyncException) {
            Result.failure(e)
        } catch (e: SecurityException) {
            Result.failure(CalendarSyncException(strings.get(R.string.calendar_error_permission), e))
        } catch (e: Exception) {
            Result.failure(CalendarSyncException(strings.get(R.string.calendar_error_generic), e))
        }
    }

    private fun eventUri(id: Long) = ContentUris.withAppendedId(Events.CONTENT_URI, id)

    private fun startOfDay(epochMillis: Long): Long =
        Instant.ofEpochMilli(epochMillis).atZone(WARSAW).toLocalDate().atStartOfDay(WARSAW).toInstant().toEpochMilli()

    private fun endOfDay(epochMillis: Long): Long =
        Instant.ofEpochMilli(epochMillis).atZone(WARSAW).toLocalDate().plusDays(1)
            .atStartOfDay(WARSAW).toInstant().toEpochMilli() - 1L

    private fun Cursor.stringOrEmpty(index: Int): String = if (isNull(index)) "" else getString(index).orEmpty()

    private companion object {
        const val TIME_ZONE = "Europe/Warsaw"
        val WARSAW: ZoneId = ZoneId.of(TIME_ZONE)
        const val BATCH_SIZE = 100
    }
}

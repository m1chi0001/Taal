package pl.lublin.wsei.plan.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import androidx.annotation.ColorRes
import androidx.annotation.RequiresApi
import dagger.hilt.android.qualifiers.ApplicationContext
import pl.lublin.wsei.plan.MainActivity
import pl.lublin.wsei.plan.R
import pl.lublin.wsei.plan.data.local.LocalizedStrings
import pl.lublin.wsei.plan.domain.model.ClassEvent
import pl.lublin.wsei.plan.domain.model.DeliveryMode
import pl.lublin.wsei.plan.domain.model.NextClassPreview
import pl.lublin.wsei.plan.l10n.labelRes
import pl.lublin.wsei.plan.ui.icons.WseiIcons
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * A chronological segment of the student's academic day (`Zajęcia` or `Przerwa`) for the
 * segmented Live Notification progress bar.
 */
sealed class DayTimelineSegment(
    val startMillis: Long,
    val endMillis: Long
) {
    val durationMinutes: Int
        get() = ((endMillis - startMillis) / 60_000L).toInt().coerceAtLeast(1)

    fun progressAt(nowMillis: Long): Float {
        val total = (endMillis - startMillis).coerceAtLeast(1L)
        val elapsed = (nowMillis - startMillis).coerceIn(0L, total)
        return (elapsed.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    }

    fun isOngoing(nowMillis: Long): Boolean = nowMillis in startMillis until endMillis

    class ClassSegment(val event: ClassEvent) : DayTimelineSegment(
        startMillis = event.timeSlot.startEpochMillis,
        endMillis = event.timeSlot.endEpochMillis
    )

    class BreakSegment(startMillis: Long, endMillis: Long, val nextEvent: ClassEvent) :
        DayTimelineSegment(startMillis = startMillis, endMillis = endMillis)
}

/**
 * Pure, unit-testable layout math for the focus-weighted segmented Live Update progress bar.
 *
 * The currently active segment (ongoing class or active break) receives the dominant share of the
 * bar (~72%–92%) so its real-time progress is effortless to read at a glance on the lock screen,
 * notification shade, and Wear OS 7 watch, while past and upcoming classes/breaks are rendered as
 * compact context pills on the left and right.
 */
object LiveProgressBarLayout {
    const val TOTAL_UNITS = 1000
    private const val MAX_INACTIVE_TOTAL_UNITS = 280
    private const val MAX_INACTIVE_CLASS_UNITS = 72
    private const val MAX_INACTIVE_BREAK_UNITS = 40
    private const val INACTIVE_CLASS_WEIGHT = 3
    private const val INACTIVE_BREAK_WEIGHT = 2

    /** Builds chronological `Class – Break – Class` segments from a day's events. */
    fun buildDaySegments(dayEvents: List<ClassEvent>): List<DayTimelineSegment> {
        val sorted = dayEvents.sortedBy { it.timeSlot.startEpochMillis }
        val segments = ArrayList<DayTimelineSegment>(sorted.size * 2)
        sorted.forEachIndexed { idx, event ->
            segments += DayTimelineSegment.ClassSegment(event)
            val next = sorted.getOrNull(idx + 1)
            if (next != null && next.timeSlot.startEpochMillis > event.timeSlot.endEpochMillis) {
                segments += DayTimelineSegment.BreakSegment(
                    startMillis = event.timeSlot.endEpochMillis,
                    endMillis = next.timeSlot.startEpochMillis,
                    nextEvent = next
                )
            }
        }
        return segments
    }

    /** Index of the segment emphasized as the wide hero segment at [nowMillis]. */
    fun focusedSegmentIndex(segments: List<DayTimelineSegment>, nowMillis: Long): Int {
        if (segments.isEmpty()) return -1
        val ongoingIdx = segments.indexOfFirst { it.isOngoing(nowMillis) }
        if (ongoingIdx >= 0) return ongoingIdx
        return if (nowMillis < segments.first().startMillis) 0 else segments.lastIndex
    }

    /** Visual length units (summing to [TOTAL_UNITS]) giving dominant width to the active segment. */
    fun computeSegmentLengths(segments: List<DayTimelineSegment>, nowMillis: Long): List<Int> {
        if (segments.isEmpty()) return emptyList()
        if (segments.size == 1) return listOf(TOTAL_UNITS)

        val focusIdx = focusedSegmentIndex(segments, nowMillis)
        val totalWeight = segments.indices.sumOf { idx ->
            if (idx == focusIdx) {
                0
            } else if (segments[idx] is DayTimelineSegment.ClassSegment) {
                INACTIVE_CLASS_WEIGHT
            } else {
                INACTIVE_BREAK_WEIGHT
            }
        }.coerceAtLeast(1)

        val lengths = IntArray(segments.size)
        var inactiveSum = 0
        for (idx in segments.indices) {
            if (idx == focusIdx) continue
            val isClass = segments[idx] is DayTimelineSegment.ClassSegment
            val weight = if (isClass) INACTIVE_CLASS_WEIGHT else INACTIVE_BREAK_WEIGHT
            val cap = if (isClass) MAX_INACTIVE_CLASS_UNITS else MAX_INACTIVE_BREAK_UNITS
            val raw = ((MAX_INACTIVE_TOTAL_UNITS.toFloat() * weight) / totalWeight).roundToInt()
            val units = raw.coerceIn(18, cap)
            lengths[idx] = units
            inactiveSum += units
        }
        lengths[focusIdx] = (TOTAL_UNITS - inactiveSum).coerceAtLeast(400)
        return lengths.toList()
    }

    /** Cumulative progress position across [lengths] at [nowMillis]. */
    fun computeVisualProgress(
        segments: List<DayTimelineSegment>,
        lengths: List<Int>,
        nowMillis: Long
    ): Int {
        var accumulated = 0
        for (i in segments.indices) {
            val seg = segments[i]
            val len = lengths.getOrElse(i) { 0 }
            when {
                nowMillis >= seg.endMillis -> accumulated += len
                nowMillis > seg.startMillis ->
                    return accumulated + (len * seg.progressAt(nowMillis)).roundToInt()
                else -> return accumulated
            }
        }
        return accumulated
    }
}

/**
 * Builds the Live Update Notification of the current class day using standard Android 16/17
 * templates (`Notification.ProgressStyle`) with full **Wear OS 7 Bridged Live Updates** support:
 *
 * - **Header** (`subText` + live count-down `Chronometer`): status („Trwa teraz · do 13:00” or
 *   „Przerwa do 13:15”) plus a system-rendered countdown timer that also drives Status Chips on
 *   Android 16+ status bars and paired Wear OS 7 watch faces without per-second app wakeups.
 * - **Title**: subject of the current (or next) class, given full width without a trailing largeIcon
 *   on API 36+ Live Updates.
 * - **Text**: class type · room · lecturer (lecturer omitted when „Ukryj dane” is on, and always on
 *   the lock-screen public version).
 * - **Progress**: focus-weighted `Notification.ProgressStyle` where the ongoing segment spans ~72%+
 *   of the bar while past/upcoming classes and breaks appear as compact context pills.
 * - **Wear OS 7 Bridging**: `setLocalOnly(false)`, `setColorized(false)`, `setRequestPromotedOngoing(true)`,
 *   and `Notification.WearableExtender` bridge tag & dismissal sync.
 */
@Singleton
class NotificationHelper @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val strings: LocalizedStrings
) {
    companion object {
        private const val LEGACY_CHANNEL_ID = "wsei_live_class_progress_channel"
        private const val LEGACY_CHANNEL_ID_V3 = "wsei_live_day_progress_lockscreen_v3"
        const val LIVE_CLASS_CHANNEL_ID = "taal_live_progress_style_v4"
        const val LIVE_CLASS_NOTIFICATION_ID = 4010
        const val WEAR_BRIDGE_TAG = "taal_live_class"

        private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

        private const val SEPARATOR = " · "
        private const val PROGRESS_MAX = 1000
        private const val BADGE_SIZE_PX = 128
        private const val TRACKER_SIZE_PX = 64
    }

    private val notificationManager: NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    init {
        ensureChannelCreated()
    }

    fun ensureChannelCreated() {
        runCatching {
            notificationManager.deleteNotificationChannel(LEGACY_CHANNEL_ID)
            notificationManager.deleteNotificationChannel(LEGACY_CHANNEL_ID_V3)
        }
        val channel = NotificationChannel(
            LIVE_CLASS_CHANNEL_ID,
            strings.get(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = strings.get(R.string.notif_channel_description)
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        notificationManager.createNotificationChannel(channel)
    }

    /** Builds the chronological `Zajęcia – Przerwa – Zajęcia` segments of the day. */
    fun buildDaySegments(dayEvents: List<ClassEvent>): List<DayTimelineSegment> =
        LiveProgressBarLayout.buildDaySegments(dayEvents)

    /** Minimal notification for the immediate `startForeground()`, before class data is loaded. */
    fun buildPlaceholderNotification(): Notification {
        val palette = Palette.resolve(context)
        val builder = Notification.Builder(context, LIVE_CLASS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_taal_notification)
            .setColor(palette.accent)
            .setColorized(false)
            .setLocalOnly(false)
            .setContentTitle(strings.get(R.string.app_name))
            .setContentText(strings.get(R.string.notif_loading))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setContentIntent(contentIntent(null, null))
        if (Build.VERSION.SDK_INT >= 36) {
            applyPromotedOngoingApi36(builder)
        }
        return builder.build()
    }

    /**
     * @param activeClass class the service tracks (ongoing, or the next one during a break).
     * @param hideLecturer true when „Ukryj dane” is on — lecturer names are left out entirely.
     */
    fun buildLiveClassNotification(
        activeClass: ClassEvent,
        nextClassPreview: NextClassPreview?,
        dayEvents: List<ClassEvent> = listOf(activeClass),
        nowEpochMillis: Long = System.currentTimeMillis(),
        hideLecturer: Boolean = false
    ): Notification {
        val palette = Palette.resolve(context)
        val day = dayEvents.ifEmpty { listOf(activeClass) }.sortedBy { it.timeSlot.startEpochMillis }
        val state = LiveState.of(day, activeClass, nextClassPreview, nowEpochMillis)

        val publicVersion = buildNotification(state, day, palette, nowEpochMillis, showLecturer = false, publicVersion = null)
        return buildNotification(state, day, palette, nowEpochMillis, showLecturer = !hideLecturer, publicVersion = publicVersion)
    }

    fun publishLiveNotification(notification: Notification) {
        notificationManager.notify(LIVE_CLASS_NOTIFICATION_ID, notification)
    }

    fun cancelLiveNotification() {
        notificationManager.cancel(LIVE_CLASS_NOTIFICATION_ID)
    }

    fun cancelLiveClassNotification() = cancelLiveNotification()

    // ---------------------------------------------------------------------------------------------

    /** What the notification shows at a given moment. */
    private class LiveState(
        val focused: ClassEvent,
        val isOngoing: Boolean,
        val breakStartMillis: Long?,
        val next: ClassEvent?
    ) {
        val targetMillis: Long
            get() = if (isOngoing) focused.timeSlot.endEpochMillis else focused.timeSlot.startEpochMillis

        fun minutesToTarget(now: Long): Int =
            ceil((targetMillis - now).coerceAtLeast(0L) / 60_000.0).toInt()

        fun segmentProgress(now: Long): Float? = when {
            isOngoing -> focused.progressFraction(now)
            breakStartMillis != null -> {
                val total = (focused.timeSlot.startEpochMillis - breakStartMillis).coerceAtLeast(1L)
                ((now - breakStartMillis).toFloat() / total).coerceIn(0f, 1f)
            }
            else -> null
        }

        companion object {
            fun of(day: List<ClassEvent>, active: ClassEvent, preview: NextClassPreview?, now: Long): LiveState {
                val focused = day.firstOrNull { it.isOngoing(now) }
                    ?: day.firstOrNull { it.timeSlot.startEpochMillis > now }
                    ?: active
                val isOngoing = focused.isOngoing(now)
                val breakStart = if (isOngoing) {
                    null
                } else {
                    day.filter {
                        it.timeSlot.endEpochMillis <= now &&
                            it.timeSlot.endEpochMillis <= focused.timeSlot.startEpochMillis
                    }.maxOfOrNull { it.timeSlot.endEpochMillis }
                }
                val next = if (!isOngoing) {
                    null
                } else {
                    preview?.nextEvent?.takeIf {
                        it.id != focused.id && it.timeSlot.startEpochMillis >= focused.timeSlot.endEpochMillis
                    } ?: day.firstOrNull {
                        it.id != focused.id && it.timeSlot.startEpochMillis >= focused.timeSlot.endEpochMillis
                    }
                }
                return LiveState(focused, isOngoing, breakStart, next)
            }
        }
    }

    private fun buildNotification(
        state: LiveState,
        day: List<ClassEvent>,
        palette: Palette,
        now: Long,
        showLecturer: Boolean,
        publicVersion: Notification?
    ): Notification {
        val event = state.focused
        val minutes = state.minutesToTarget(now)
        // Static subText during breaks on API 36+ avoids unnecessary 1-minute text churn when
        // bridging Live Updates over Bluetooth to Wear OS 7 watches (Chronometer ticks live).
        val status = when {
            state.isOngoing -> strings.get(R.string.notif_status_ongoing, event.timeSlot.endFormatted)
            minutes <= 0 -> strings.get(R.string.notif_status_starting, event.timeSlot.startFormatted)
            state.breakStartMillis != null && Build.VERSION.SDK_INT >= 36 ->
                strings.get(R.string.notif_break_until, event.timeSlot.startFormatted)
            else -> strings.get(R.string.notif_status_upcoming, formatDuration(minutes), event.timeSlot.startFormatted)
        }
        val lecturer = event.lecturer.fullDisplayName.takeIf { showLecturer && it.isNotBlank() }
        val details = listOfNotNull(strings.get(event.classType.labelRes), roomLabel(event), lecturer).joinToString(SEPARATOR)

        val expandedLines = buildList {
            add(details)
            when {
                state.isOngoing -> add(strings.get(R.string.notif_remaining, formatDuration(minutes)))
                state.breakStartMillis != null -> add(strings.get(R.string.notif_break_until, event.timeSlot.startFormatted))
            }
            state.next?.let { add(strings.get(R.string.notif_next, it.subject.name, it.timeSlot.startFormatted)) }
        }

        val builder = Notification.Builder(context, LIVE_CLASS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_taal_notification)
            .setColor(palette.accent)
            .setColorized(false)
            .setLocalOnly(false) // Required so Wear OS 7 bridges this Live Update to paired watches.
            .setContentTitle(event.subject.name)
            .setContentText(details)
            .setSubText(status)
            .setShowWhen(true)
            .setWhen(state.targetMillis)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(contentIntent(event.id, event.dateIso))
            .addExtras(
                Bundle().apply {
                    putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                }
            )
            .extend(
                Notification.WearableExtender()
                    .setBridgeTag(WEAR_BRIDGE_TAG)
                    .setDismissalId("taal_live_${event.dateIso}")
            )
        publicVersion?.let(builder::setPublicVersion)

        if (Build.VERSION.SDK_INT >= 36) {
            applyPromotedOngoingApi36(builder)
            builder.setStyle(dayProgressStyle(day, now, palette))
        } else {
            val isBreak = !state.isOngoing
            val badge = WseiIcons.renderSubjectBadgeBitmap(
                subjectName = event.subject.name,
                classType = event.classType,
                sizePx = BADGE_SIZE_PX,
                containerColorArgb = if (isBreak) palette.breakSegment else palette.accent,
                iconColorArgb = if (isBreak) 0xFFFFFFFF.toInt() else palette.onAccent
            )
            builder.setLargeIcon(Icon.createWithBitmap(badge))
            builder.setStyle(Notification.BigTextStyle().bigText(expandedLines.joinToString("\n")))
            state.segmentProgress(now)?.let { fraction ->
                builder.setProgress(PROGRESS_MAX, (fraction * PROGRESS_MAX).toInt(), false)
            }
        }
        return builder.build()
    }

    @RequiresApi(36)
    private fun applyPromotedOngoingApi36(builder: Notification.Builder) {
        if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
            applyPromotedOngoingApi361(builder)
        } else {
            builder.addExtras(Bundle().apply { putBoolean("android.requestPromotedOngoing", true) })
        }
    }

    @RequiresApi(Build.VERSION_CODES_FULL.BAKLAVA_1)
    private fun applyPromotedOngoingApi361(builder: Notification.Builder) {
        builder.setRequestPromotedOngoing(true)
    }

    /**
     * Android 16+ focus-weighted segmented bar: the currently active segment (ongoing class or
     * active break) gets ~72%+ of the visual width while past/upcoming classes and breaks appear
     * as compact context pills on the sides.
     */
    @RequiresApi(36)
    private fun dayProgressStyle(day: List<ClassEvent>, now: Long, palette: Palette): Notification.ProgressStyle {
        val segments = LiveProgressBarLayout.buildDaySegments(day)
        val focusIdx = LiveProgressBarLayout.focusedSegmentIndex(segments, now)
        val lengths = LiveProgressBarLayout.computeSegmentLengths(segments, now)
        val platformSegments = segments.mapIndexed { idx, seg ->
            val segLength = lengths.getOrElse(idx) { 50 }
            Notification.ProgressStyle.Segment(segLength).apply {
                setColor(
                    when {
                        idx == focusIdx && seg.isOngoing(now) -> palette.accent
                        seg is DayTimelineSegment.BreakSegment -> palette.breakSegment
                        else -> palette.classSegment
                    }
                )
            }
        }
        return Notification.ProgressStyle().apply {
            setStyledByProgress(true)
            setProgressSegments(platformSegments)
            setProgress(LiveProgressBarLayout.computeVisualProgress(segments, lengths, now))
            setProgressTrackerIcon(Icon.createWithBitmap(renderTrackerThumb(palette)))
        }
    }

    /** Round tracker thumb: accent dot with a ring in the shade's surface colour. */
    private fun renderTrackerThumb(palette: Palette): Bitmap {
        val bmp = Bitmap.createBitmap(TRACKER_SIZE_PX, TRACKER_SIZE_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val center = TRACKER_SIZE_PX / 2f
        paint.color = palette.trackerRing
        canvas.drawCircle(center, center, TRACKER_SIZE_PX * 0.48f, paint)
        paint.color = palette.accent
        canvas.drawCircle(center, center, TRACKER_SIZE_PX * 0.34f, paint)
        return bmp
    }

    private fun roomLabel(event: ClassEvent): String = when {
        event.deliveryMode == DeliveryMode.ELEARNING -> strings.get(R.string.notif_room_elearning)
        event.deliveryMode == DeliveryMode.REMOTE || event.room.isRemoteTeams -> strings.get(R.string.notif_room_streaming)
        event.room.number.isBlank() -> strings.get(R.string.notif_room_tbd)
        else -> strings.get(R.string.notif_room, event.room.number)
    }

    private fun formatDuration(minutes: Int): String {
        val hours = minutes / 60
        val rest = minutes % 60
        return when {
            hours == 0 -> strings.get(R.string.notif_duration_min, minutes)
            rest == 0 -> strings.get(R.string.notif_duration_hours, hours)
            else -> strings.get(R.string.notif_duration_hours_min, hours, rest)
        }
    }

    private fun contentIntent(eventId: String?, dateIso: String?): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("open_tab", "schedule")
            if (eventId != null) putExtra("focused_event_id", eventId)
            if (dateIso != null) putExtra("open_date_iso", dateIso)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    /** Notification colours resolved for the system (shade) light/dark mode. */
    private class Palette(
        val accent: Int,
        val onAccent: Int,
        val classSegment: Int,
        val breakSegment: Int,
        val trackerRing: Int
    ) {
        companion object {
            fun resolve(context: Context): Palette {
                val systemNight = Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                val config = Configuration(context.resources.configuration).apply {
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or systemNight
                }
                val themed = context.createConfigurationContext(config)
                fun color(@ColorRes id: Int) = themed.getColor(id)
                return Palette(
                    accent = color(R.color.notif_accent),
                    onAccent = color(R.color.notif_on_accent),
                    classSegment = color(R.color.notif_segment_class),
                    breakSegment = color(R.color.notif_segment_break),
                    trackerRing = color(R.color.notif_tracker_ring)
                )
            }
        }
    }
}

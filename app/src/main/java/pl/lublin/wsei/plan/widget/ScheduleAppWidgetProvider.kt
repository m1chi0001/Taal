package pl.lublin.wsei.plan.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.graphics.toArgb
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import pl.lublin.wsei.plan.MainActivity
import pl.lublin.wsei.plan.R
import pl.lublin.wsei.plan.data.local.AppPreferencesStore
import pl.lublin.wsei.plan.data.local.EncryptedCredentialStore
import pl.lublin.wsei.plan.data.local.LocalizedStrings
import pl.lublin.wsei.plan.data.local.ScheduleDao
import pl.lublin.wsei.plan.domain.model.AppColorPalette
import pl.lublin.wsei.plan.domain.model.AppSettings
import pl.lublin.wsei.plan.domain.model.AppThemeMode
import pl.lublin.wsei.plan.domain.model.ClassEvent
import pl.lublin.wsei.plan.domain.schedule.ScheduleFocus
import pl.lublin.wsei.plan.domain.schedule.ScheduleFocusKind
import pl.lublin.wsei.plan.domain.schedule.ScheduleFocusResolver
import pl.lublin.wsei.plan.l10n.labelRes
import pl.lublin.wsei.plan.l10n.localizedLabel
import pl.lublin.wsei.plan.service.ScheduleSyncScheduler
import pl.lublin.wsei.plan.ui.theme.ensureContrast
import pl.lublin.wsei.plan.ui.theme.wseiStaticColorScheme
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

@EntryPoint
@InstallIn(SingletonComponent::class)
interface ScheduleWidgetEntryPoint {
    fun scheduleDao(): ScheduleDao
    fun credentialStore(): EncryptedCredentialStore
    fun preferencesStore(): AppPreferencesStore
    fun localizedStrings(): LocalizedStrings
    fun syncScheduler(): ScheduleSyncScheduler
}

/**
 * Home-screen Material 3 Expressive widget displaying today's ongoing/upcoming classes or the
 * student's next scheduled session (`zjazd`), honouring the selected [AppColorPalette], theme mode,
 * per-app language (PL/EN/UK), and „Ukryj dane” privacy setting.
 */
class ScheduleAppWidgetProvider : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action ?: return
        if (action == ACTION_REFRESH_WIDGET ||
            action == Intent.ACTION_LOCALE_CHANGED ||
            action == Intent.ACTION_TIMEZONE_CHANGED ||
            action == Intent.ACTION_DATE_CHANGED
        ) {
            val appContext = context.applicationContext
            val pendingResult = goAsync()
            widgetScope.launch {
                try {
                    withTimeoutOrNull(8_000L) {
                        val entryPoint = entryPoint(appContext)
                        if (action == ACTION_REFRESH_WIDGET) {
                            runCatching { entryPoint.syncScheduler().syncNow() }
                        }
                        updateAllWidgetsSuspend(appContext, entryPoint)
                    }
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val appContext = context.applicationContext
        val pendingResult = goAsync()
        widgetScope.launch {
            try {
                withTimeoutOrNull(8_000L) {
                    val entryPoint = entryPoint(appContext)
                    renderWidgets(appContext, appWidgetManager, appWidgetIds, entryPoint)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        val appContext = context.applicationContext
        val pendingResult = goAsync()
        widgetScope.launch {
            try {
                withTimeoutOrNull(8_000L) {
                    val entryPoint = entryPoint(appContext)
                    renderWidgets(appContext, appWidgetManager, intArrayOf(appWidgetId), entryPoint)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_REFRESH_WIDGET = "pl.lublin.wsei.plan.action.REFRESH_SCHEDULE_WIDGET"

        private val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        private val ROW_IDS = intArrayOf(
            R.id.widget_row_1,
            R.id.widget_row_2,
            R.id.widget_row_3,
            R.id.widget_row_4
        )
        private val ROW_TIME_IDS = intArrayOf(
            R.id.widget_row_1_time,
            R.id.widget_row_2_time,
            R.id.widget_row_3_time,
            R.id.widget_row_4_time
        )
        private val ROW_TITLE_IDS = intArrayOf(
            R.id.widget_row_1_title,
            R.id.widget_row_2_title,
            R.id.widget_row_3_title,
            R.id.widget_row_4_title
        )
        private val ROW_META_IDS = intArrayOf(
            R.id.widget_row_1_meta,
            R.id.widget_row_2_meta,
            R.id.widget_row_3_meta,
            R.id.widget_row_4_meta
        )
        private val ROW_LIVE_IDS = intArrayOf(
            R.id.widget_row_1_live,
            R.id.widget_row_2_live,
            R.id.widget_row_3_live,
            R.id.widget_row_4_live
        )

        /** Triggers an immediate asynchronous refresh of all placed schedule widgets. */
        fun requestUpdate(context: Context) {
            val appContext = context.applicationContext
            val manager = AppWidgetManager.getInstance(appContext) ?: return
            val ids = runCatching {
                manager.getAppWidgetIds(ComponentName(appContext, ScheduleAppWidgetProvider::class.java))
            }.getOrNull() ?: return
            if (ids.isEmpty()) return
            widgetScope.launch {
                withTimeoutOrNull(8_000L) {
                    runCatching {
                        renderWidgets(appContext, manager, ids, entryPoint(appContext))
                    }
                }
            }
        }

        private fun entryPoint(appContext: Context): ScheduleWidgetEntryPoint =
            EntryPointAccessors.fromApplication(appContext, ScheduleWidgetEntryPoint::class.java)

        private suspend fun updateAllWidgetsSuspend(
            appContext: Context,
            entryPoint: ScheduleWidgetEntryPoint
        ) {
            val manager = AppWidgetManager.getInstance(appContext) ?: return
            val ids = manager.getAppWidgetIds(ComponentName(appContext, ScheduleAppWidgetProvider::class.java))
            if (ids.isNotEmpty()) {
                renderWidgets(appContext, manager, ids, entryPoint)
            }
        }

        private suspend fun renderWidgets(
            appContext: Context,
            manager: AppWidgetManager,
            widgetIds: IntArray,
            entryPoint: ScheduleWidgetEntryPoint
        ) {
            val now = System.currentTimeMillis()
            val today = Instant.ofEpochMilli(now).atZone(ScheduleFocusResolver.WARSAW).toLocalDate()
            val todayIso = today.toString()

            val settings = entryPoint.preferencesStore().current
            val strings = entryPoint.localizedStrings()
            val events = runCatching {
                entryPoint.scheduleDao().getEventsFromDate(todayIso).map { it.toDomain() }
            }.getOrDefault(emptyList())
            val hasAccount = events.isNotEmpty() ||
                runCatching { entryPoint.credentialStore().loadDecryptedCredentials() != null }.getOrDefault(false)

            val focus = ScheduleFocusResolver.resolve(events, now)
            val scheme = resolveWidgetColorScheme(appContext, settings)

            for (widgetId in widgetIds) {
                val options = runCatching { manager.getAppWidgetOptions(widgetId) }.getOrNull()
                val maxHeightDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 140) ?: 140
                val maxRows = when {
                    maxHeightDp >= 235 -> 4
                    maxHeightDp >= 165 -> 3
                    else -> 2
                }
                val views = buildWidgetRemoteViews(
                    context = appContext,
                    widgetId = widgetId,
                    maxRows = maxRows,
                    now = now,
                    today = today,
                    hasAccount = hasAccount,
                    focus = focus,
                    settings = settings,
                    strings = strings,
                    scheme = scheme
                )
                runCatching { manager.updateAppWidget(widgetId, views) }
            }
        }

        private fun buildWidgetRemoteViews(
            context: Context,
            widgetId: Int,
            maxRows: Int,
            now: Long,
            today: LocalDate,
            hasAccount: Boolean,
            focus: ScheduleFocus,
            settings: AppSettings,
            strings: LocalizedStrings,
            scheme: ColorScheme
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_schedule)
            val locale = strings.context().resources.configuration.locales[0] ?: Locale.forLanguageTag("pl")

            // Apply Material 3 Expressive palette colors
            val surfaceArgb = scheme.surfaceContainer.toArgb()
            val onSurfaceArgb = scheme.onSurface.toArgb()
            val onSurfaceVariantArgb = scheme.onSurfaceVariant.toArgb()
            val primaryContainerArgb = scheme.primaryContainer.toArgb()
            val onPrimaryContainerArgb = scheme.onPrimaryContainer.toArgb()
            val secondaryContainerArgb = scheme.secondaryContainer.toArgb()
            val onSecondaryContainerArgb = scheme.onSecondaryContainer.toArgb()
            val rowSurfaceArgb = scheme.surfaceContainerHigh.toArgb()

            tintBackground(views, R.id.widget_root, surfaceArgb)
            tintBackground(views, R.id.widget_logo_badge, primaryContainerArgb)
            views.setInt(R.id.widget_logo_icon, "setColorFilter", onPrimaryContainerArgb)
            tintBackground(views, R.id.widget_refresh_btn, secondaryContainerArgb)
            views.setInt(R.id.widget_refresh_icon, "setColorFilter", onSecondaryContainerArgb)

            views.setTextViewText(R.id.widget_title, strings.get(R.string.widget_schedule_name))
            views.setTextColor(R.id.widget_title, onSurfaceArgb)
            views.setTextColor(R.id.widget_subtitle, onSurfaceVariantArgb)
            views.setContentDescription(R.id.widget_refresh_btn, strings.get(R.string.widget_schedule_refresh_cd))

            val refreshIntent = PendingIntent.getBroadcast(
                context,
                widgetId,
                Intent(context, ScheduleAppWidgetProvider::class.java).apply {
                    action = ACTION_REFRESH_WIDGET
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_refresh_btn, refreshIntent)

            val targetDateIso = focus.dateIso
            val headerSubtitle = formatHeaderSubtitle(focus, today, locale, strings)
            views.setTextViewText(R.id.widget_subtitle, headerSubtitle)

            val openScheduleIntent = openAppPendingIntent(
                context = context,
                requestCode = widgetId * 10,
                openTab = if (hasAccount) "schedule" else null,
                dateIso = targetDateIso
            )
            views.setOnClickPendingIntent(R.id.widget_header, openScheduleIntent)
            views.setOnClickPendingIntent(R.id.widget_root, openScheduleIntent)

            // Hide all rows by default
            for (i in ROW_IDS.indices) {
                views.setViewVisibility(ROW_IDS[i], View.GONE)
            }
            views.setViewVisibility(R.id.widget_more_footer, View.GONE)

            val shownEvents: List<ClassEvent> = when (focus.kind) {
                ScheduleFocusKind.TODAY -> {
                    // Show ongoing + upcoming classes of today (not already finished blocks)
                    focus.events.filter { it.timeSlot.endEpochMillis > now }
                }
                ScheduleFocusKind.TOMORROW,
                ScheduleFocusKind.LATER_THIS_ZJAZD,
                ScheduleFocusKind.NEXT_ZJAZD -> focus.events
                ScheduleFocusKind.NONE -> emptyList()
            }

            if (!hasAccount || shownEvents.isEmpty()) {
                views.setViewVisibility(R.id.widget_rows_container, View.GONE)
                views.setViewVisibility(R.id.widget_empty_text, View.VISIBLE)
                views.setTextColor(R.id.widget_empty_text, onSurfaceVariantArgb)
                views.setTextViewText(
                    R.id.widget_empty_text,
                    strings.get(
                        if (!hasAccount) R.string.widget_schedule_login_required
                        else R.string.widget_schedule_empty
                    )
                )
                views.setOnClickPendingIntent(R.id.widget_empty_text, openScheduleIntent)
                return views
            }

            views.setViewVisibility(R.id.widget_empty_text, View.GONE)
            views.setViewVisibility(R.id.widget_rows_container, View.VISIBLE)

            val visibleSlice = shownEvents.take(maxRows)
            val count = visibleSlice.size
            visibleSlice.forEachIndexed { idx, event ->
                val rowId = ROW_IDS[idx]
                val timeId = ROW_TIME_IDS[idx]
                val titleId = ROW_TITLE_IDS[idx]
                val metaId = ROW_META_IDS[idx]
                val liveId = ROW_LIVE_IDS[idx]

                val shapeRes = when {
                    count == 1 -> R.drawable.widget_row_single
                    idx == 0 -> R.drawable.widget_row_top
                    idx == count - 1 -> R.drawable.widget_row_bottom
                    else -> R.drawable.widget_row_middle
                }
                views.setInt(rowId, "setBackgroundResource", shapeRes)

                val ongoing = event.isOngoing(now)
                val rowBg = if (ongoing) primaryContainerArgb else rowSurfaceArgb
                val rowTitleColor = if (ongoing) onPrimaryContainerArgb else onSurfaceArgb
                val rowMetaColor = if (ongoing) onPrimaryContainerArgb else onSurfaceVariantArgb
                tintBackground(views, rowId, rowBg)

                views.setViewVisibility(rowId, View.VISIBLE)
                views.setTextViewText(timeId, event.timeSlot.startFormatted)
                views.setTextColor(timeId, rowTitleColor)
                views.setTextViewText(titleId, event.subject.name)
                views.setTextColor(titleId, rowTitleColor)

                val roomText = event.room.localizedLabel(strings.context())
                val formText = strings.get(event.classType.labelRes)
                val lecturerText = event.lecturer.fullDisplayName
                    .takeIf { !settings.hideSensitiveData && it.isNotBlank() }
                val metaText = listOfNotNull(formText, roomText, lecturerText).joinToString(" • ")
                views.setTextViewText(metaId, metaText)
                views.setTextColor(metaId, rowMetaColor)

                if (ongoing) {
                    views.setViewVisibility(liveId, View.VISIBLE)
                    views.setTextViewText(liveId, strings.get(R.string.widget_schedule_live_badge))
                    tintBackground(views, liveId, secondaryContainerArgb)
                    views.setTextColor(liveId, onSecondaryContainerArgb)
                } else {
                    views.setViewVisibility(liveId, View.GONE)
                }

                views.setOnClickPendingIntent(
                    rowId,
                    openAppPendingIntent(
                        context = context,
                        requestCode = widgetId * 10 + idx + 1,
                        openTab = "schedule",
                        dateIso = event.dateIso
                    )
                )
            }

            val remaining = shownEvents.size - visibleSlice.size
            if (remaining > 0) {
                views.setViewVisibility(R.id.widget_more_footer, View.VISIBLE)
                views.setTextColor(R.id.widget_more_footer, onSurfaceVariantArgb)
                views.setTextViewText(
                    R.id.widget_more_footer,
                    strings.get(R.string.widget_schedule_more_count, remaining)
                )
            }

            return views
        }

        private fun formatHeaderSubtitle(
            focus: ScheduleFocus,
            today: LocalDate,
            locale: Locale,
            strings: LocalizedStrings
        ): String {
            val fmt = DateTimeFormatter.ofPattern("EEE, d MMM", locale)
            return when (focus.kind) {
                ScheduleFocusKind.TODAY -> strings.get(R.string.widget_schedule_today, today.format(fmt))
                ScheduleFocusKind.TOMORROW -> {
                    val date = focus.dateIso?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: today.plusDays(1)
                    strings.get(R.string.widget_schedule_tomorrow, date.format(fmt))
                }
                ScheduleFocusKind.LATER_THIS_ZJAZD,
                ScheduleFocusKind.NEXT_ZJAZD -> {
                    val date = focus.dateIso?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: today
                    strings.get(R.string.widget_schedule_next_session, date.format(fmt))
                }
                ScheduleFocusKind.NONE -> today.format(fmt)
            }
        }

        private fun resolveWidgetColorScheme(context: Context, settings: AppSettings): ColorScheme {
            val systemDark = (Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val isDark = when (settings.themeMode) {
                AppThemeMode.DARK -> true
                AppThemeMode.LIGHT -> false
                AppThemeMode.SYSTEM -> systemDark
            }
            return if (settings.colorPalette == AppColorPalette.DYNAMIC && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ensureContrast(
                    if (isDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
                )
            } else {
                wseiStaticColorScheme(settings.colorPalette, isDark)
            }
        }

        private fun tintBackground(views: RemoteViews, viewId: Int, argb: Int) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                views.setColorStateList(viewId, "setBackgroundTintList", ColorStateList.valueOf(argb))
            }
        }

        private fun openAppPendingIntent(
            context: Context,
            requestCode: Int,
            openTab: String?,
            dateIso: String?
        ): PendingIntent = PendingIntent.getActivity(
            context,
            requestCode,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                if (openTab != null) putExtra("open_tab", openTab)
                if (dateIso != null) putExtra("open_date_iso", dateIso)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}

package pl.lublin.wsei.plan

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.datetime.LocalDate
import pl.lublin.wsei.plan.service.LiveClassNotificationService
import pl.lublin.wsei.plan.ui.navigation.WseiAppShell
import pl.lublin.wsei.plan.ui.schedule.ScheduleViewModel
import pl.lublin.wsei.plan.ui.theme.WseiExpressiveTheme

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    private val scheduleViewModel: ScheduleViewModel by viewModels()
    private var openScheduleSignal by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Rysowanie pod paskami systemowymi i wycięciem aparatu od pierwszej klatki; style pasków
        // dopasowuje potem motyw aplikacji (WseiExpressiveTheme).
        enableEdgeToEdge()
        consumeNavigationIntent(intent)

        setContent {
            val uiState by scheduleViewModel.uiState.collectAsStateWithLifecycle()

            // Od Androida 13 powiadomienia wymagają zgody użytkownika. Bez niej usługa działa, ale nic nie widać.
            var notificationsGranted by remember { mutableStateOf(hasNotificationPermission()) }
            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted -> notificationsGranted = granted }
            // Zgodę można też nadać (lub cofnąć) w ustawieniach systemu — sprawdzamy ją po powrocie.
            LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                notificationsGranted = hasNotificationPermission()
            }
            LaunchedEffect(uiState.currentSession?.studId, uiState.isLiveNotificationEnabled) {
                if (uiState.currentSession != null &&
                    uiState.isLiveNotificationEnabled &&
                    !notificationsGranted &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ) {
                    permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }

            WseiExpressiveTheme(themeMode = uiState.themeMode, colorPalette = uiState.colorPalette) {
                // Powiadomienie działa dla zalogowanego studenta, gdy funkcja jest włączona i mamy zgodę.
                // Zatrzymujemy je dopiero, gdy nie ma już zajęć do śledzenia (także po wylogowaniu).
                LaunchedEffect(
                    uiState.currentSession?.studId,
                    uiState.liveTrackingEventId,
                    uiState.isLiveNotificationEnabled,
                    notificationsGranted
                ) {
                    val eventId = uiState.liveTrackingEventId
                    if (uiState.currentSession != null &&
                        uiState.isLiveNotificationEnabled &&
                        notificationsGranted &&
                        eventId != null
                    ) {
                        LiveClassNotificationService.startForClass(
                            context = this@MainActivity,
                            eventId = eventId
                        )
                    } else {
                        LiveClassNotificationService.stop(this@MainActivity)
                    }
                }

                WseiAppShell(
                    scheduleUiState = uiState,
                    onLoginSubmit = scheduleViewModel::login,
                    onQuickDebugLogin = scheduleViewModel::loginDebug,
                    onLogout = scheduleViewModel::logout,
                    onChangePassword = scheduleViewModel::changePassword,
                    onSelectDay = scheduleViewModel::selectDay,
                    onSelectDate = scheduleViewModel::selectDate,
                    onToggleCalendarExpanded = scheduleViewModel::toggleCalendarExpanded,
                    onPreviousCalendarPeriod = scheduleViewModel::navigatePreviousCalendarPeriod,
                    onNextCalendarPeriod = scheduleViewModel::navigateNextCalendarPeriod,
                    onSelectScheduleFilter = scheduleViewModel::selectScheduleFilter,
                    onToggleHeroExpanded = scheduleViewModel::toggleHeroExpanded,
                    onRefreshSchedule = scheduleViewModel::refreshSchedule,
                    onInitiateOnlinePayment = scheduleViewModel::initiateOnlinePayment,
                    onDismissPaymentExperimentalNotice = scheduleViewModel::dismissPaymentExperimentalNotice,
                    onMarkAnnouncementRead = scheduleViewModel::markAnnouncementRead,
                    onDownloadAttachment = scheduleViewModel::openAttachment,
                    onDismissStatusBanner = scheduleViewModel::dismissStatusBanner,
                    onSelectThemeMode = scheduleViewModel::selectThemeMode,
                    onSelectColorPalette = scheduleViewModel::selectColorPalette,
                    onLoadDeviceCalendars = scheduleViewModel::loadDeviceCalendars,
                    onSyncToCalendar = scheduleViewModel::syncScheduleToCalendar,
                    onRemoveSyncedFromCalendar = scheduleViewModel::removeSyncedScheduleFromCalendar,
                    onDismissCalendarSyncStatus = scheduleViewModel::dismissCalendarSyncStatus,
                    onToggleLiveNotification = scheduleViewModel::setLiveNotificationEnabled,
                    onToggleHideSensitiveData = scheduleViewModel::setHideSensitiveData,
                    openScheduleSignal = openScheduleSignal
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeNavigationIntent(intent)
    }

    private fun consumeNavigationIntent(incoming: Intent?) {
        if (incoming == null) return
        val openTab = incoming.getStringExtra("open_tab")
        val openDateIso = incoming.getStringExtra("open_date_iso")
        incoming.removeExtra("open_tab")
        incoming.removeExtra("open_date_iso")
        incoming.removeExtra("focused_event_id")

        if (!openDateIso.isNullOrBlank()) {
            runCatching { LocalDate.parse(openDateIso) }
                .getOrNull()
                ?.let(scheduleViewModel::openExternalScheduleDate)
        }
        if (openTab == "schedule") {
            openScheduleSignal += 1
        }
    }

    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
}

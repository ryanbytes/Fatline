package dev.scanrelay.app.ui

import android.app.Activity
import android.app.DatePickerDialog
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.graphics.Typeface
import android.util.TypedValue
import android.widget.TextClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.scanrelay.app.AccountLoginPolicy
import dev.scanrelay.app.R
import dev.scanrelay.app.ScannerViewModel
import dev.scanrelay.app.alerts.AlertSoundPreferences
import dev.scanrelay.app.alerts.ServerAlertSounds
import dev.scanrelay.app.model.ChannelKey
import dev.scanrelay.app.model.ConnectionStatus
import dev.scanrelay.app.model.FavoriteTagKey
import dev.scanrelay.app.model.RadioCall
import dev.scanrelay.app.model.ScannerAlert
import dev.scanrelay.app.model.ScannerState
import dev.scanrelay.app.model.ServerProfile
import dev.scanrelay.app.model.ServerScannerState
import dev.scanrelay.app.playback.QueuedCall
import dev.scanrelay.app.playback.PlaybackDeliveryTrace
import dev.scanrelay.app.playback.GitHubDiagnosticsCredentials
import dev.scanrelay.app.playback.ScannerService
import kotlinx.coroutines.flow.collect
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

private enum class AppTab(val label: String, val glyph: String) {
    Scanner("Scanner", "●"),
    Channels("Channels", "≡"),
    History("History", "H"),
    Alerts("Alerts", "!"),
    Weather("Weather", "☼"),
    Transcripts("Transcripts", "T"),
    Settings("Settings", "S")
}

// Navigation never changes at runtime. Keep its immutable collections shared
// rather than rebuilding both lists on each scanner-state recomposition.
private val PRIMARY_NAVIGATION_TABS = listOf(
    AppTab.Scanner, AppTab.Channels, AppTab.History, AppTab.Transcripts
)
private val MORE_NAVIGATION_TABS = AppTab.entries.filterNot { it in PRIMARY_NAVIGATION_TABS }

private const val COMPACT_UI_DENSITY_SCALE = 0.90f

@Composable
fun FatLineApp(viewModel: ScannerViewModel) {
    val profiles by viewModel.profiles.collectAsStateWithLifecycle()
    val scanner by viewModel.scannerState.collectAsStateWithLifecycle()
    val queuedCallCount by ScannerService.queuedCallCount.collectAsStateWithLifecycle()
    val queuedCalls by ScannerService.queuedCalls.collectAsStateWithLifecycle()
    val currentlyPlayingCall by ScannerService.currentlyPlayingCall.collectAsStateWithLifecycle()
    var selectedProfileId by remember { mutableStateOf<String?>(null) }
    var tab by remember { mutableStateOf(AppTab.Scanner) }
    var moreMenuExpanded by remember { mutableStateOf(false) }
    val primaryNavigationTabs = PRIMARY_NAVIGATION_TABS
    // More contains Alerts. Surface a visible dot for alerts received since the
    // current app session first loaded them or the user last opened Alerts.
    var seenAlertKeys by remember { mutableStateOf<Map<String, Set<String>>>(emptyMap()) }
    val alertKeysCache = remember { AlertKeySnapshotCache() }
    val currentAlertKeys = alertKeysCache.snapshot(scanner.servers)
    LaunchedEffect(currentAlertKeys, tab) {
        val next = AlertDotPolicy.markViewedOrBaseline(
            seenAlertKeys, currentAlertKeys, viewingAlerts = tab == AppTab.Alerts
        )
        if (next != seenAlertKeys) seenAlertKeys = next
    }
    val hasNewAlerts = AlertDotPolicy.hasNewAlerts(seenAlertKeys, currentAlertKeys)
    val moreNavigationTabs = MORE_NAVIGATION_TABS
    val systemDensity = LocalDensity.current
    val compactDensity = remember(systemDensity) {
        Density(
            density = systemDensity.density * COMPACT_UI_DENSITY_SCALE,
            fontScale = systemDensity.fontScale
        )
    }

    LaunchedEffect(profiles, scanner.servers.keys) {
        val selectionValid = selectedProfileId != null && profiles.any { it.id == selectedProfileId }
        if (!selectionValid) {
            selectedProfileId = scanner.servers.values
                .firstOrNull { it.status == ConnectionStatus.CONNECTED }
                ?.profile
                ?.id
                ?: profiles.firstOrNull()?.id
        }
    }

    val selectedServer = selectedProfileId?.let { scanner.servers[it] }
    // Live call/history/listener changes replace ServerScannerState frequently,
    // but should not reparse an unchanged UI accent or allocate ColorScheme.
    // Only the actual accent inputs (and resolved color) invalidate these values.
    val accent = remember(selectedServer?.uiAccentColor, selectedServer?.userUiAccentColor) {
        selectedServer
            ?.let { server -> resolvedUiAccentColor(server.uiAccentColor, server.userUiAccentColor) }
            ?.let(::uiAccentRgb)
    }
    val colorScheme = remember(accent) {
        if (accent != null) {
            val color = Color(accent.red, accent.green, accent.blue)
            darkColorScheme(primary = color, secondary = color, tertiary = color)
        } else {
            darkColorScheme()
        }
    }

    CompositionLocalProvider(LocalDensity provides compactDensity) {
        MaterialTheme(colorScheme = colorScheme) {
            Surface(Modifier.fillMaxSize()) {
                Scaffold(
                    bottomBar = {
                        NavigationBar {
                            primaryNavigationTabs.forEach { item ->
                                NavigationBarItem(
                                    selected = tab == item,
                                    onClick = {
                                        moreMenuExpanded = false
                                        tab = item
                                    },
                                    icon = {
                                        if (item == AppTab.Scanner && tab != AppTab.Scanner && queuedCallCount > 0) {
                                            BadgedBox(
                                                badge = {
                                                    Badge {
                                                        Text(if (queuedCallCount > 99) "99+" else queuedCallCount.toString())
                                                    }
                                                }
                                            ) {
                                                Text(item.glyph)
                                            }
                                        } else {
                                            Text(item.glyph)
                                        }
                                    },
                                    label = { Text(item.label, maxLines = 1, softWrap = false) }
                                )
                            }
                            Box(Modifier.weight(1f)) {
                                Row(Modifier.fillMaxWidth()) {
                                    NavigationBarItem(
                                        modifier = Modifier.fillMaxWidth(),
                                        selected = tab in moreNavigationTabs,
                                        onClick = { moreMenuExpanded = true },
                                        icon = {
                                            if (hasNewAlerts && tab != AppTab.Alerts) {
                                                BadgedBox(badge = { Badge() }) { Text("⋯") }
                                            } else {
                                                Text("⋯")
                                            }
                                        },
                                        label = { Text("More", maxLines = 1, softWrap = false) }
                                    )
                                }
                                DropdownMenu(
                                    expanded = moreMenuExpanded,
                                    onDismissRequest = { moreMenuExpanded = false }
                                ) {
                                    moreNavigationTabs.forEach { item ->
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    item.label + if (item == AppTab.Alerts && hasNewAlerts) " · New" else "",
                                                    fontWeight = if (tab == item) FontWeight.Bold else FontWeight.Normal
                                                )
                                            },
                                            onClick = {
                                                tab = item
                                                moreMenuExpanded = false
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                ) { padding ->
                    when (tab) {
                        AppTab.Scanner -> ScannerScreen(
                            scanner = scanner,
                            profiles = profiles,
                            selectedProfileId = selectedProfileId,
                            onSelectProfile = { selectedProfileId = it },
                            queuedCallCount = queuedCallCount,
                            queuedCalls = queuedCalls,
                            currentlyPlayingCall = currentlyPlayingCall,
                            viewModel = viewModel,
                            modifier = Modifier.fillMaxSize().padding(padding)
                        )
                        AppTab.Channels -> ChannelsScreen(
                            scanner = scanner,
                            profiles = profiles,
                            selectedProfileId = selectedProfileId,
                            onSelectProfile = { selectedProfileId = it },
                            viewModel = viewModel,
                            modifier = Modifier.fillMaxSize().padding(padding)
                        )
                        AppTab.History -> HistoryScreen(
                            scanner = scanner,
                            profiles = profiles,
                            selectedProfileId = selectedProfileId,
                            onSelectProfile = { selectedProfileId = it },
                            currentlyPlayingCall = currentlyPlayingCall,
                            viewModel = viewModel,
                            modifier = Modifier.fillMaxSize().padding(padding)
                        )
                        AppTab.Alerts -> AlertsScreen(
                            scanner = scanner,
                            profiles = profiles,
                            selectedProfileId = selectedProfileId,
                            onSelectProfile = { selectedProfileId = it },
                            viewModel = viewModel,
                            modifier = Modifier.fillMaxSize().padding(padding)
                        )
                        AppTab.Weather -> WeatherScreen(
                            modifier = Modifier.fillMaxSize().padding(padding)
                        )
                        AppTab.Transcripts -> TranscriptsScreen(
                            scanner = scanner,
                            profiles = profiles,
                            selectedProfileId = selectedProfileId,
                            onSelectProfile = { selectedProfileId = it },
                            viewModel = viewModel,
                            modifier = Modifier.fillMaxSize().padding(padding)
                        )
                        AppTab.Settings -> SettingsScreen(
                            scanner = scanner,
                            profiles = profiles,
                            selectedProfileId = selectedProfileId,
                            onSelectProfile = { selectedProfileId = it },
                            viewModel = viewModel,
                            modifier = Modifier.fillMaxSize().padding(padding)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Android TextClock runs only while attached and automatically follows system
 * 12/24-hour format, clock ticks, timezone changes and locale updates.
 * No background polling timer or extra notification is required.
 */
@Composable
private fun ScannerClock() {
    val clockColor = MaterialTheme.colorScheme.onSurface
    AndroidView(
        factory = { context ->
            TextClock(context).apply {
                format12Hour = "h:mm a"
                format24Hour = "HH:mm"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setSingleLine(true)
            }
        },
        update = { clock -> clock.setTextColor(clockColor.toArgb()) }
    )
}

@Composable
private fun ScannerScreen(
    scanner: ScannerState,
    profiles: List<ServerProfile>,
    selectedProfileId: String?,
    onSelectProfile: (String) -> Unit,
    queuedCallCount: Int,
    queuedCalls: List<QueuedCall>,
    currentlyPlayingCall: RadioCall?,
    viewModel: ScannerViewModel,
    modifier: Modifier
) {
    val profile = profiles.firstOrNull { it.id == selectedProfileId }
    val server = selectedProfileId?.let { scanner.servers[it] }
    val playingCall = currentlyPlayingCall?.takeIf { it.profileId == server?.profile?.id }
    LazyColumn(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // No separate scanner chip above the card. The scanner title itself
        // opens the profile chooser when more than one server is configured.
        if (profile == null) {
            item {
                Card(Modifier.padding(horizontal = 16.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("No scanner configured", style = MaterialTheme.typography.titleLarge)
                            ScannerClock()
                        }
                        Text("Add a scanner under Settings.")
                    }
                }
            }
        } else if (server == null) {
            item {
                Card(Modifier.padding(horizontal = 16.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(Modifier.weight(1f)) {
                                ScannerProfileTitle(profile, profiles, onSelectProfile)
                                Text("Disconnected")
                            }
                            ScannerClock()
                        }
                        Button(onClick = { viewModel.connect(profile) }) { Text("Connect") }
                    }
                }
            }
        } else {
            item { ScannerStatusCard(server, profiles, onSelectProfile, queuedCallCount, queuedCalls, playingCall, viewModel) }

            if (server.alerts.isNotEmpty()) {
                item {
                    Text(
                        "Alerts",
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                itemsIndexed(server.alerts.take(3), key = { index, alert -> "preview-alert-" + index + "-" + alert.stableKey }) { _, alert ->
                    AlertCard(
                        alert,
                        mappingEnabled = server.incidentMappingEnabled,
                        time12hFormat = server.time12hFormat,
                        onReplay = alert.callId?.takeIf { it > 0 }?.let { callId ->
                            { viewModel.playNow(alert.profileId, callId) }
                        },
                        onDelete = { viewModel.dismissAlert(alert) }
                    )
                }
            }

            // Incoming or queued traffic is not Recent until playback has ended.
            // Hide the whole section until there is a completed live call.
            val recent = server.recentCalls
            if (recent.isNotEmpty()) {
                item {
                    Text(
                        "Recent live calls",
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                items(recent, key = { call -> "recent-" + call.profileId + "-" + call.id }) { call ->
                    RecentLiveCallRow(
                        call = call,
                        time12hFormat = server.time12hFormat,
                        onPlay = { viewModel.playNow(call.profileId, call.id) }
                    )
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

/**
 * Scanner switching is attached to its existing status-card title, not a
 * separate chip or row that wastes vertical space on the main screen.
 */
@Composable
private fun ScannerProfileTitle(
    profile: ServerProfile,
    profiles: List<ServerProfile>,
    onSelectProfile: (String) -> Unit
) {
    var expanded by remember(profile.id) { mutableStateOf(false) }
    Box {
        Text(
            profile.name + if (profiles.size > 1) " ▾" else "",
            modifier = if (profiles.size > 1) {
                Modifier.clickable(
                    role = Role.Button,
                    onClickLabel = "Switch scanner",
                    onClick = { expanded = true }
                )
            } else Modifier,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (profiles.size > 1) {
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                profiles.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option.name) },
                        onClick = {
                            expanded = false
                            onSelectProfile(option.id)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun ScannerStatusCard(
    server: ServerScannerState,
    profiles: List<ServerProfile>,
    onSelectProfile: (String) -> Unit,
    queuedCallCount: Int,
    queuedCalls: List<QueuedCall>,
    currentlyPlayingCall: RadioCall?,
    viewModel: ScannerViewModel
) {
    var queueExpanded by remember { mutableStateOf(false) }
    val audioEnabled by ScannerService.audioEnabled.collectAsStateWithLifecycle()
    val outputVolumePercent by ScannerService.outputVolumePercent.collectAsStateWithLifecycle()
    val outputRoute by ScannerService.outputRoute.collectAsStateWithLifecycle()
    var pendingVolume by remember { mutableStateOf(outputVolumePercent) }
    LaunchedEffect(outputVolumePercent) { pendingVolume = outputVolumePercent }
    val tagRgb = TagColors.playingCallColor(currentlyPlayingCall, server)
    val baseColor = MaterialTheme.colorScheme.surfaceContainerLow
    // The entire player card follows the active talkgroup tag. Use a subtle
    // blend to keep all labels and controls readable in the dark theme.
    val cardColor = tagRgb?.let {
        lerp(baseColor, Color(it.red, it.green, it.blue), 0.16f)
    } ?: baseColor
    Card(
        Modifier.padding(horizontal = 16.dp),
        colors = CardDefaults.cardColors(containerColor = cardColor)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    ScannerProfileTitle(server.profile, profiles, onSelectProfile)
                    Text(server.statusText)
                }
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    ScannerClock()
                    if (server.status == ConnectionStatus.CONNECTED) {
                        OutlinedButton(onClick = { viewModel.disconnect(server.profile.id) }) { Text("Disconnect") }
                    } else {
                        Button(onClick = { viewModel.connect(server.profile) }) { Text("Reconnect") }
                    }
                }
            }

            server.error?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }

            val enabled = server.systems.sumOf { system -> system.talkgroups.count { it.enabled } }
            val total = server.systems.sumOf { it.talkgroups.size }
            Text(
                enabled.toString() + "/" + total + " channels enabled" +
                    if (server.serverVersion.isNullOrBlank()) "" else " · Server " + server.serverVersion,
                style = MaterialTheme.typography.bodySmall
            )

            ScannerHudPanel(server, currentlyPlayingCall)

            // Reserve the Call actions row even during silence. Calls no longer
            // change the scanner card height whenever the button appears.
            Box(Modifier.fillMaxWidth().height(48.dp)) {
              currentlyPlayingCall?.takeIf { it.profileId == server.profile.id }?.let { call ->
                val key = ChannelKey(call.systemRef, call.talkgroupRef)
                var callMenuExpanded by remember(server.profile.id, call.id) { mutableStateOf(false) }
                Box {
                    OutlinedButton(onClick = { callMenuExpanded = true }) { Text("Call actions") }
                    DropdownMenu(
                        expanded = callMenuExpanded,
                        onDismissRequest = { callMenuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(if (server.hold == key) "Release TG hold" else "Hold TG") },
                            onClick = {
                                callMenuExpanded = false
                                if (server.hold == key) viewModel.clearHold(server.profile.id)
                                else viewModel.setHold(server.profile.id, call.systemRef, call.talkgroupRef)
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(if (server.holdSystemRef == call.systemRef) "Release system hold" else "Hold system") },
                            onClick = {
                                callMenuExpanded = false
                                viewModel.setSystemHold(
                                    server.profile.id,
                                    if (server.holdSystemRef == call.systemRef) null else call.systemRef
                                )
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(if (key in server.avoided) "Unavoid channel" else "Avoid channel") },
                            onClick = {
                                callMenuExpanded = false
                                viewModel.avoid(server.profile.id, call.systemRef, call.talkgroupRef, key !in server.avoided)
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Replay call") },
                            onClick = {
                                callMenuExpanded = false
                                viewModel.replay(call.profileId, call.id)
                            }
                        )
                    }
                }
              }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Queue · $queuedCallCount waiting" +
                        if (queuedCallCount > 0) " (all scanners)" else "",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
                if (queuedCalls.isNotEmpty()) {
                    OutlinedButton(onClick = { queueExpanded = !queueExpanded }) {
                        Text(if (queueExpanded) "Hide" else "Show")
                    }
                }
            }
            if (queueExpanded && queuedCalls.isNotEmpty()) {
                OutlinedButton(onClick = viewModel::clearPlaybackQueue) { Text("Clear queue") }
                queuedCalls.take(5).forEachIndexed { index, entry ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "${index + 1}. ${entry.call.talkgroupLabel}",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            "${if (entry.liveFeed) "Live" else "Replay"} · ${entry.call.serverName} · ${entry.call.systemLabel}",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                if (queuedCalls.size > 5) {
                    Text("+ ${queuedCalls.size - 5} more calls", style = MaterialTheme.typography.bodySmall)
                }
            }

            if (server.showListenersCount && server.status == ConnectionStatus.CONNECTED) {
                Text(
                    "Listeners " + server.listenerCount,
                    style = MaterialTheme.typography.bodySmall
                )
            }

            if (server.audioEncryptionEnabled) {
                Text(
                    if (server.encryptionReady) "Encrypted audio ready" else "Encrypted audio key exchange pending",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            // Four standard icon-only playback controls fit on one row.
            // A Resume-only recovery control appears solely for profiles that
            // were paused in an older version, so no saved pause can strand audio.
            // TalkBack descriptions remain available without visible labels.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilledIconButton(
                    modifier = Modifier.weight(1f).semantics {
                        contentDescription = if (audioEnabled) "Stop scanner audio" else "Play scanner audio"
                    },
                    onClick = {
                        // Record the actual Compose callback independently of the
                        // service's origin label; it is not proof of a physical tap.
                        PlaybackDeliveryTrace.record(
                            "scanner_audio_button_click",
                            "before=$audioEnabled requested=${!audioEnabled}"
                        )
                        if (audioEnabled) {
                            viewModel.confirmStopAudio()
                        } else {
                            viewModel.setAudioEnabled(true)
                        }
                    }
                ) {
                    Icon(
                        painter = painterResource(if (audioEnabled) R.drawable.ic_fatline_stop else R.drawable.ic_fatline_play),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                }
                // Previous app versions saved per-server Pause. Offer a one-way
                // Resume only when needed, never a Pause button in normal use.
                if (server.paused) {
                    OutlinedIconButton(
                        modifier = Modifier.weight(1f).semantics {
                            contentDescription = "Resume previously paused scanner"
                        },
                        onClick = { viewModel.setPaused(server.profile.id, false) }
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_fatline_play),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                OutlinedIconButton(
                    modifier = Modifier.weight(1f).semantics { contentDescription = "Replay last call" },
                    onClick = { viewModel.replayLast(server.profile.id) },
                    enabled = server.recentCalls.isNotEmpty()
                ) {
                    Icon(painterResource(R.drawable.ic_fatline_replay), null, Modifier.size(20.dp))
                }
                OutlinedIconButton(
                    modifier = Modifier.weight(1f).semantics { contentDescription = "Skip current call" },
                    onClick = viewModel::skip
                ) {
                    Icon(painterResource(R.drawable.ic_fatline_skip), null, Modifier.size(20.dp))
                }
                OutlinedIconButton(
                    modifier = Modifier.weight(1f).semantics { contentDescription = "Clear scanner hold" },
                    onClick = { viewModel.clearHold(server.profile.id) },
                    enabled = server.hold != null || server.holdSystemRef != null
                ) {
                    Icon(painterResource(R.drawable.ic_fatline_clear), null, Modifier.size(20.dp))
                }
            }

            if (!audioEnabled) {
                Text(
                    "Audio stopped · Alerts monitor while connected",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Text(
                "Scanner output · $pendingVolume% · Route (expected): $outputRoute",
                style = MaterialTheme.typography.bodySmall
            )
            Slider(
                value = pendingVolume / 100f,
                onValueChange = { pendingVolume = (it * 100).toInt().coerceIn(0, 100) },
                onValueChangeFinished = { viewModel.setOutputVolume(pendingVolume) },
                modifier = Modifier.fillMaxWidth()
            )
            TextButton(onClick = viewModel::resetAudioEngine) {
                Text("Reset audio engine")
            }
        }
    }

}

@Composable
private fun ScannerHudPanel(server: ServerScannerState, currentlyPlayingCall: RadioCall?) {
    val call = currentlyPlayingCall?.takeIf { it.profileId == server.profile.id }
    val talkgroup = call?.let { current ->
        server.systems.firstOrNull { it.systemRef == current.systemRef }
            ?.talkgroups?.firstOrNull { it.talkgroupRef == current.talkgroupRef }
    }
    val tag = talkgroup?.tag?.takeIf(String::isNotBlank)
    val tagRgb = TagColors.playingCallColor(call, server)
    val tagBacklight = tagRgb?.let { Color(it.red, it.green, it.blue) }
        ?: MaterialTheme.colorScheme.primary
    val flags = ScannerHudPolicy.flags(
        connection = server.status,
        paused = server.paused,
        isPlaying = call != null,
        holdSystem = server.holdSystemRef != null,
        holdTalkgroup = server.hold != null
    )
    val annunciators = listOf(
        "LIVE" to flags.live,
        "SCAN" to flags.scan,
        "RX" to flags.rx,
        "HOLD SYS" to flags.holdSystem,
        "HOLD TG" to flags.holdTalkgroup,
        "PAUSE" to flags.pause
    )
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = tagBacklight.copy(alpha = 0.14f),
        shape = RoundedCornerShape(8.dp)
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                items(annunciators) { (label, active) ->
                    Surface(
                        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(4.dp)
                    ) {
                        Text(
                            label,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 3.dp),
                            color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal
                        )
                    }
                }
            }
            Text(flags.headline, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            // Fix the HUD's three call-detail rows in a stable footprint;
            // show nothing stale between calls, but preserve their space.
            Box(Modifier.fillMaxWidth().heightIn(min = 76.dp)) {
              if (call != null) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    call.talkgroupLabel,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "SYS ${call.systemLabel}" +
                        (tag?.let { " · TAG $it" } ?: "") +
                        " · TGID ${call.talkgroupRef}",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                call.sourceDisplay?.takeIf(String::isNotBlank)?.let { source ->
                    Text(
                        "${if (call.sources.size > 1) "UNITS" else "UNIT"} $source",
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                }
              }
            }
        }
    }
}

@Composable
private fun ChannelsScreen(
    scanner: ScannerState,
    profiles: List<ServerProfile>,
    selectedProfileId: String?,
    onSelectProfile: (String) -> Unit,
    viewModel: ScannerViewModel,
    modifier: Modifier
) {
    val server = selectedProfileId?.let { scanner.servers[it] }
    var channelQuery by remember(selectedProfileId) { mutableStateOf("") }
    var favoritesOnly by remember(selectedProfileId) { mutableStateOf(false) }
    var expandedSystems by remember(selectedProfileId) { mutableStateOf<Set<Long>>(emptySet()) }
    var expandedTags by remember(selectedProfileId) { mutableStateOf<Set<FavoriteTagKey>>(emptySet()) }
    var newScanListName by remember(selectedProfileId) { mutableStateOf("") }
    var editingScanListId by remember(selectedProfileId) { mutableStateOf<String?>(null) }
    val editingScanList = server?.scanLists?.firstOrNull { it.id == editingScanListId }
    val normalizedQuery = channelQuery.trim().lowercase()
    // Call arrivals update scanner state frequently. Recompute channel
    // filtering only for changes to channel configuration or search controls.
    val visibleSystems = remember(selectedProfileId, server?.systems, server?.hiddenSystemRefs, normalizedQuery, favoritesOnly) {
        server?.systems.orEmpty()
            .filterNot { it.systemRef in server?.hiddenSystemRefs.orEmpty() }
            .mapNotNull { system ->
                val systemMatches = normalizedQuery.isNotEmpty() && system.label.lowercase().contains(normalizedQuery)
                val visibleTalkgroups = system.talkgroups.filter { talkgroup ->
                    val favoriteMatches = !favoritesOnly || talkgroup.favorite
                    val queryMatches = normalizedQuery.isEmpty() || systemMatches ||
                        talkgroup.displayName.lowercase().contains(normalizedQuery) ||
                        talkgroup.tag.lowercase().contains(normalizedQuery) ||
                        talkgroup.talkgroupRef.toString().contains(normalizedQuery)
                    favoriteMatches && queryMatches
                }
                system.copy(talkgroups = visibleTalkgroups).takeIf { visibleTalkgroups.isNotEmpty() }
            }
    }
    val favoriteKeys = remember(selectedProfileId, server?.systems) {
        server?.systems.orEmpty()
            .flatMap { it.talkgroups }
            .filter { it.favorite }
            .map { it.key }
            .toSet()
    }

    LazyColumn(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item {
            Column(Modifier.padding(top = 16.dp)) {
                Text(
                    "Channels",
                    modifier = Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
                ProfileStrip(profiles, selectedProfileId, onSelectProfile)
            }
        }

        if (server == null) {
            item {
                Text(
                    "Connect the selected scanner to load systems and talkgroups.",
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else {
            item {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (favoritesOnly) {
                        Button(
                            onClick = { viewModel.setChannels(server.profile.id, favoriteKeys, true) },
                            enabled = favoriteKeys.isNotEmpty()
                        ) { Text("Enable favorites") }
                        OutlinedButton(
                            onClick = { viewModel.setChannels(server.profile.id, favoriteKeys, false) },
                            enabled = favoriteKeys.isNotEmpty()
                        ) { Text("Disable favorites") }
                    } else {
                        Button(onClick = { viewModel.setAllTalkgroups(server.profile.id, true) }) { Text("Enable all") }
                        OutlinedButton(onClick = { viewModel.setAllTalkgroups(server.profile.id, false) }) { Text("Disable all") }
                    }
                    OutlinedButton(
                        onClick = { viewModel.clearAvoids(server.profile.id) },
                        enabled = server.avoided.isNotEmpty()
                    ) { Text("Clear avoids") }
                }
            }

            item {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedTextField(
                        value = channelQuery,
                        onValueChange = { channelQuery = it },
                        label = { Text("Search channels") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(onClick = { favoritesOnly = !favoritesOnly }) {
                            Text(if (favoritesOnly) "★ Favorites only" else "☆ Favorites only")
                        }
                        if (channelQuery.isNotBlank()) {
                            OutlinedButton(onClick = { channelQuery = "" }) { Text("Clear") }
                        }
                        Text(
                            visibleSystems.sumOf { it.talkgroups.size }.toString() + " shown",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            item {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        "Scan Lists",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = newScanListName,
                            onValueChange = { newScanListName = it },
                            label = { Text("New list name") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = {
                                viewModel.createScanList(server.profile.id, newScanListName)
                                newScanListName = ""
                            },
                            enabled = newScanListName.isNotBlank()
                        ) { Text("Create") }
                    }
                    if (server.scanListSyncing) {
                        Text("Saving Scan Lists…", style = MaterialTheme.typography.bodySmall)
                    }
                    server.scanListError?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                    editingScanList?.let {
                        Text(
                            "Editing membership: " + it.name + " — use + List / ✓ List on channels below.",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            itemsIndexed(
                server.scanLists,
                key = { index, scanList -> "scan-list-" + server.profile.id + "-" + index + "-" + scanList.id }
            ) { scanListIndex, scanList ->
                val enabledKeys = server.systems
                    .flatMap { it.talkgroups }
                    .filter { it.enabled }
                    .map { it.key }
                    .toSet()
                val enabledCount = scanList.channels.count { it in enabledKeys }
                var editName by remember(scanList.id, scanList.name) { mutableStateOf(scanList.name) }
                val editing = editingScanListId == scanList.id

                Card(Modifier.padding(horizontal = 16.dp)) {
                    Column(
                        Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (editing) {
                            OutlinedTextField(
                                value = editName,
                                onValueChange = { editName = it },
                                label = { Text("List name") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            Text(scanList.name, fontWeight = FontWeight.SemiBold)
                        }
                        Text(
                            enabledCount.toString() + "/" + scanList.channels.size + " enabled · " +
                                scanList.channels.size + " members",
                            style = MaterialTheme.typography.bodySmall
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            item {
                                OutlinedButton(
                                    onClick = {
                                        viewModel.reorderScanList(
                                            server.profile.id,
                                            scanListIndex,
                                            scanListIndex - 1
                                        )
                                    },
                                    enabled = scanListIndex > 0 && !server.scanListSyncing
                                ) { Text("↑ Move") }
                            }
                            item {
                                OutlinedButton(
                                    onClick = {
                                        viewModel.reorderScanList(
                                            server.profile.id,
                                            scanListIndex,
                                            scanListIndex + 1
                                        )
                                    },
                                    enabled = scanListIndex < server.scanLists.lastIndex && !server.scanListSyncing
                                ) { Text("↓ Move") }
                            }
                            item {
                                OutlinedButton(
                                    onClick = { viewModel.setChannels(server.profile.id, scanList.channels, true) },
                                    enabled = scanList.channels.isNotEmpty()
                                ) { Text("Enable") }
                            }
                            item {
                                OutlinedButton(
                                    onClick = { viewModel.setChannels(server.profile.id, scanList.channels, false) },
                                    enabled = scanList.channels.isNotEmpty()
                                ) { Text("Disable") }
                            }
                            item {
                                OutlinedButton(
                                    onClick = {
                                        editingScanListId = if (editing) null else scanList.id
                                    }
                                ) { Text(if (editing) "Done" else "Edit members") }
                            }
                            if (editing) {
                                item {
                                    OutlinedButton(
                                        onClick = {
                                            viewModel.renameScanList(server.profile.id, scanList.id, editName)
                                        },
                                        enabled = editName.isNotBlank() && editName.trim() != scanList.name
                                    ) { Text("Save name") }
                                }
                                item {
                                    OutlinedButton(
                                        onClick = {
                                            viewModel.deleteScanList(server.profile.id, scanList.id)
                                            editingScanListId = null
                                        }
                                    ) { Text("Delete") }
                                }
                            }
                        }
                    }
                }
            }
            item { HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) }

            if (server.hiddenSystemRefs.isNotEmpty()) {
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("Hidden systems", fontWeight = FontWeight.SemiBold)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(
                                server.systems.filter { it.systemRef in server.hiddenSystemRefs },
                                key = { "hidden-system-" + it.systemRef }
                            ) { hiddenSystem ->
                                OutlinedButton(
                                    onClick = {
                                        viewModel.setSystemHidden(
                                            server.profile.id,
                                            hiddenSystem.systemRef,
                                            false
                                        )
                                    }
                                ) { Text("Show " + hiddenSystem.label) }
                            }
                        }
                    }
                }
            }

            if (visibleSystems.isEmpty()) {
                item {
                    Text("No channels match the current filter.", modifier = Modifier.padding(16.dp))
                }
            }

            visibleSystems.forEachIndexed { systemIndex, system ->
                val fullSystem = server.systems.firstOrNull { it.systemRef == system.systemRef } ?: system
                val systemFavorite = system.systemRef in server.favoriteSystemRefs
                val systemExpanded = normalizedQuery.isNotEmpty() ||
                    system.systemRef in expandedSystems
                item(key = "system-" + server.profile.id + "-" + systemIndex + "-" + system.systemRef) {
                    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth()
                                    .clickable(
                                        onClickLabel = if (systemExpanded) "Collapse system" else "Expand system",
                                        enabled = normalizedQuery.isEmpty(),
                                        role = Role.Button,
                                        onClick = {
                                            expandedSystems = if (system.systemRef in expandedSystems) {
                                                expandedSystems - system.systemRef
                                            } else {
                                                expandedSystems + system.systemRef
                                            }
                                        }
                                    )
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(if (systemExpanded) "▾" else "▸", style = MaterialTheme.typography.titleMedium)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        "SYSTEM",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        system.label,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        system.talkgroups.count { it.enabled }.toString() + "/" +
                                            system.talkgroups.size + " enabled · " + system.talkgroups.size + " shown",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                            LazyRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                item {
                                    OutlinedButton(
                                        onClick = {
                                            viewModel.setSystemFavorite(
                                                server.profile.id,
                                                system.systemRef,
                                                !systemFavorite
                                            )
                                        },
                                        enabled = fullSystem.talkgroups.isNotEmpty()
                                    ) { Text(if (systemFavorite) "★" else "☆") }
                                }
                                item {
                                    OutlinedButton(
                                        onClick = {
                                            viewModel.setSystemHold(
                                                server.profile.id,
                                                if (server.holdSystemRef == system.systemRef) null else system.systemRef
                                            )
                                        }
                                    ) { Text(if (server.holdSystemRef == system.systemRef) "Held" else "Hold") }
                                }
                                item {
                                    OutlinedButton(
                                        onClick = { viewModel.setSystemTalkgroups(server.profile.id, system.systemRef, true) }
                                    ) { Text("All") }
                                }
                                item {
                                    OutlinedButton(
                                        onClick = { viewModel.setSystemTalkgroups(server.profile.id, system.systemRef, false) }
                                    ) { Text("None") }
                                }
                                item {
                                    OutlinedButton(
                                        onClick = {
                                            viewModel.setSystemHidden(
                                                server.profile.id,
                                                system.systemRef,
                                                true
                                            )
                                        }
                                    ) { Text("Hide") }
                                }
                            }
                        }
                    }
                }

                if (systemExpanded) {
                groupTalkgroupsByTag(system.talkgroups).forEachIndexed { tagIndex, tagGroup ->
                    val tagKey = FavoriteTagKey(system.systemRef, tagGroup.tag)
                    val tagFavorite = tagKey in server.favoriteTags
                    val tagExpanded = normalizedQuery.isNotEmpty() || tagKey in expandedTags
                    val tagRgb = TagColors.rgb(tagGroup.tag, server.tagColors)
                    item(key = "tag-" + server.profile.id + "-" + systemIndex + "-" + tagIndex + "-" + tagGroup.tag) {
                        Column(
                            Modifier.fillMaxWidth().padding(start = 28.dp, end = 16.dp, top = 6.dp, bottom = 2.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth()
                                    .clickable(
                                        onClickLabel = if (tagExpanded) "Collapse tag" else "Expand tag",
                                        enabled = normalizedQuery.isEmpty(),
                                        role = Role.Button,
                                        onClick = {
                                            expandedTags = if (tagKey in expandedTags) {
                                                expandedTags - tagKey
                                            } else {
                                                expandedTags + tagKey
                                            }
                                        }
                                    )
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(if (tagExpanded) "▾" else "▸", style = MaterialTheme.typography.titleMedium)
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        tagGroup.tag,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(tagRgb.red, tagRgb.green, tagRgb.blue),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        tagGroup.talkgroups.count { it.enabled }.toString() + "/" +
                                            tagGroup.talkgroups.size + " enabled",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                            LazyRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                item {
                                    OutlinedButton(
                                        onClick = {
                                            viewModel.setTagFavorite(
                                                server.profile.id,
                                                system.systemRef,
                                                tagGroup.tag,
                                                !tagFavorite
                                            )
                                        },
                                        enabled = tagGroup.talkgroups.isNotEmpty()
                                    ) { Text(if (tagFavorite) "★" else "☆") }
                                }
                                item {
                                    OutlinedButton(
                                        onClick = {
                                            viewModel.setChannels(
                                                server.profile.id,
                                                tagGroup.talkgroups.map { it.key },
                                                true
                                            )
                                        }
                                    ) { Text("All") }
                                }
                                item {
                                    OutlinedButton(
                                        onClick = {
                                            viewModel.setChannels(
                                                server.profile.id,
                                                tagGroup.talkgroups.map { it.key },
                                                false
                                            )
                                        }
                                    ) { Text("None") }
                                }
                            }
                        }
                    }

                    if (tagExpanded) {
                    itemsIndexed(
                        tagGroup.talkgroups,
                        key = { talkgroupIndex, tg ->
                            "tg-" + server.profile.id + "-" + systemIndex + "-" + tagIndex + "-" +
                                talkgroupIndex + "-" + tg.systemRef + "-" + tg.talkgroupRef
                        }
                    ) { _, tg ->
                        Card(Modifier.fillMaxWidth().padding(start = 44.dp, end = 16.dp, top = 3.dp, bottom = 3.dp)) {
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    "CHANNEL",
                                    modifier = Modifier.padding(start = 12.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary,
                                    fontWeight = FontWeight.Bold
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(
                                        checked = tg.enabled,
                                        onCheckedChange = { enabled ->
                                            viewModel.setTalkgroup(server.profile.id, tg.systemRef, tg.talkgroupRef, enabled)
                                        }
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            tg.displayName,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            "TG " + tg.talkgroupRef +
                                                if (tg.tag.isBlank()) "" else " · " + tg.tag,
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                LazyRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    item {
                                        OutlinedButton(
                                            onClick = {
                                                viewModel.setFavorite(
                                                    server.profile.id,
                                                    tg.systemRef,
                                                    tg.talkgroupRef,
                                                    !tg.favorite
                                                )
                                            }
                                        ) { Text(if (tg.favorite) "★" else "☆") }
                                    }
                                    editingScanList?.let { list ->
                                        item {
                                            val inList = tg.key in list.channels
                                            OutlinedButton(
                                                onClick = {
                                                    viewModel.setScanListChannel(
                                                        server.profile.id,
                                                        list.id,
                                                        tg.key,
                                                        !inList
                                                    )
                                                }
                                            ) { Text(if (inList) "✓ List" else "+ List") }
                                        }
                                    }
                                    item {
                                        OutlinedButton(onClick = {
                                            if (server.hold == tg.key) viewModel.clearHold(server.profile.id)
                                            else viewModel.setHold(server.profile.id, tg.systemRef, tg.talkgroupRef)
                                        }) { Text(if (server.hold == tg.key) "Held" else "Hold") }
                                    }
                                }
                            }
                        }
                    }
                    } // tag-expanded channel children
                }
                } // system-expanded tag children
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

private data class ArchiveMenuChoice(
    val key: String,
    val label: String
)

@Composable
private fun ArchiveMenuButton(
    title: String,
    icon: Int,
    selectedKey: String,
    choices: List<ArchiveMenuChoice>,
    enabled: Boolean = true,
    onSelect: (String) -> Unit
) {
    var expanded by remember(title, selectedKey) { mutableStateOf(false) }
    val selectedLabel = choices.firstOrNull { it.key == selectedKey }?.label
        ?: choices.firstOrNull()?.label
        ?: "All"

    Column {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = enabled && choices.isNotEmpty(),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
            modifier = Modifier.height(40.dp).semantics { contentDescription = "$title: $selectedLabel" }
        ) {
            if (selectedKey.isNotBlank() && !(title == "Sort" && selectedKey == "-1")) {
                BadgedBox(badge = { Badge() }) {
                    Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(20.dp))
                }
            } else {
                Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(6.dp))
            Text(title, style = MaterialTheme.typography.labelMedium)
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            choices.forEach { choice ->
                DropdownMenuItem(
                    text = { Text(choice.label) },
                    onClick = {
                        expanded = false
                        onSelect(choice.key)
                    }
                )
            }
        }
    }
}

/** Compact archive actions keep full descriptive TalkBack labels, without button text. */
@Composable
private fun HistoryIconAction(
    icon: Int,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    primary: Boolean = false
) {
    val modifier = Modifier.semantics { contentDescription = label }
    if (primary) {
        FilledIconButton(onClick = onClick, enabled = enabled, modifier = modifier) {
            Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(20.dp))
        }
    } else {
        OutlinedIconButton(onClick = onClick, enabled = enabled, modifier = modifier) {
            Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun HistoryScreen(
    scanner: ScannerState,
    profiles: List<ServerProfile>,
    selectedProfileId: String?,
    onSelectProfile: (String) -> Unit,
    currentlyPlayingCall: RadioCall?,
    viewModel: ScannerViewModel,
    modifier: Modifier
) {
    val server = selectedProfileId?.let { scanner.servers[it] }
    val context = LocalContext.current
    val historyListState = remember(selectedProfileId) { LazyListState() }
    // HistoryScreen leaves composition when another tab is selected. This refreshes once
    // on every entry, and once after a disconnected scanner becomes connected.
    LaunchedEffect(server?.profile?.id, server?.status == ConnectionStatus.CONNECTED) {
        if (server?.status == ConnectionStatus.CONNECTED) {
            viewModel.refreshHistory(server.profile.id)
        }
    }
    var historyQuery by remember(selectedProfileId) { mutableStateOf("") }
    var archiveSystemRef by remember(selectedProfileId, server?.historySystemRef) {
        mutableStateOf(server?.historySystemRef)
    }
    var archiveTalkgroupRefs by remember(selectedProfileId, server?.historyTalkgroupRef, server?.historyTalkgroupRefs) {
        mutableStateOf(
            (server?.historyTalkgroupRefs.orEmpty() + listOfNotNull(server?.historyTalkgroupRef)).toSet()
        )
    }
    var archiveTalkgroupMenuExpanded by remember(selectedProfileId) { mutableStateOf(false) }
    var archiveGroup by remember(selectedProfileId, server?.historyGroup) {
        mutableStateOf(server?.historyGroup)
    }
    var archiveTag by remember(selectedProfileId, server?.historyTag) {
        mutableStateOf(server?.historyTag)
    }
    var archiveDate by remember(selectedProfileId, server?.historyDate) {
        mutableStateOf(
            server?.historyDate
                ?.let { runCatching { Instant.parse(it).atZone(ZoneId.systemDefault()).toLocalDate() }.getOrNull() }
                ?.toString()
                .orEmpty()
        )
    }
    var archiveTime by remember(selectedProfileId, server?.historyDate) {
        mutableStateOf(
            server?.historyDate
                ?.let { runCatching { Instant.parse(it).atZone(ZoneId.systemDefault()).toLocalTime() }.getOrNull() }
                ?.format(DateTimeFormatter.ofPattern("HH:mm"))
                .orEmpty()
        )
    }
    var archiveSort by remember(selectedProfileId, server?.historySort) {
        mutableStateOf(server?.historySort ?: -1)
    }

    val archiveDateIso = archiveDateTimeIso(archiveDate, archiveTime)
    val archiveDateValid =
        (archiveDate.isBlank() && archiveTime.isBlank()) ||
            (archiveDate.isNotBlank() && archiveDateIso != null)

    val allSystems = server?.systems.orEmpty()
    // ScannerState changes during live playback, but filter choices and channel
    // membership only change with scanner configuration. Keep these derived
    // collections stable across unrelated History-screen recompositions.
    val archiveGroups = remember(allSystems) {
        allSystems.flatMap { it.talkgroups }
            .flatMap { it.groups }
            .map(String::trim)
            .filter(String::isNotBlank)
            .distinctBy { it.lowercase() }
            .sortedBy { it.lowercase() }
    }
    val archiveTags = remember(allSystems) {
        allSystems.flatMap { it.talkgroups }
            .map { it.tag.trim() }
            .filter(String::isNotBlank)
            .distinctBy { it.lowercase() }
            .sortedBy { it.lowercase() }
    }
    val filteredSystems = remember(allSystems, archiveGroup, archiveTag) {
        allSystems.filter { system ->
            val groupMatches = archiveGroup == null ||
                system.talkgroups.any { talkgroup ->
                    talkgroup.groups.any { it.equals(archiveGroup, ignoreCase = true) }
                }
            val tagMatches = archiveTag == null ||
                system.talkgroups.any { it.tag.equals(archiveTag, ignoreCase = true) }
            groupMatches && tagMatches
        }
    }
    val selectedArchiveSystem = remember(allSystems, archiveSystemRef) {
        allSystems.firstOrNull { it.systemRef == archiveSystemRef }
    }
    val filteredTalkgroups = remember(selectedArchiveSystem, archiveGroup, archiveTag) {
        selectedArchiveSystem?.talkgroups.orEmpty().filter { talkgroup ->
            val groupMatches = archiveGroup == null ||
                talkgroup.groups.any { it.equals(archiveGroup, ignoreCase = true) }
            val tagMatches = archiveTag == null ||
                talkgroup.tag.equals(archiveTag, ignoreCase = true)
            groupMatches && tagMatches
        }
    }
    val favoriteArchiveChannels = remember(allSystems) {
        allSystems.flatMap { system ->
            system.talkgroups.filter { it.favorite }.map { talkgroup -> system to talkgroup }
        }
    }

    val normalizedHistoryQuery = historyQuery.trim().lowercase()
    // Playback position and other screen state must not repeatedly scan the
    // loaded archive. Refresh this filter only when calls or the query change.
    val visibleHistory = remember(selectedProfileId, server?.history, normalizedHistoryQuery) {
        server?.history.orEmpty().filter { call ->
            normalizedHistoryQuery.isEmpty() ||
                call.systemLabel.lowercase().contains(normalizedHistoryQuery) ||
                call.talkgroupLabel.lowercase().contains(normalizedHistoryQuery) ||
                call.talkgroupRef.toString().contains(normalizedHistoryQuery) ||
                call.id.toString().contains(normalizedHistoryQuery) ||
                call.dateTime.lowercase().contains(normalizedHistoryQuery) ||
                call.sourceDisplay?.lowercase()?.contains(normalizedHistoryQuery) == true ||
                call.transcript?.lowercase()?.contains(normalizedHistoryQuery) == true
        }
    }
    val playingCall = currentlyPlayingCall?.takeIf { it.profileId == server?.profile?.id }
    val archiveFilterLabel = server?.let { current ->
        val parts = buildList {
            current.historyGroup?.let { add("group $it") }
            current.historyTag?.let { add("tag $it") }
            current.historySystemRef?.let { systemRef ->
                val system = current.systems.firstOrNull { it.systemRef == systemRef }
                add(system?.label ?: "system $systemRef")
            }
            current.historyTalkgroupRef?.let { tgRef ->
                val system = current.systems.firstOrNull { it.systemRef == current.historySystemRef }
                val talkgroup = system?.talkgroups?.firstOrNull { it.talkgroupRef == tgRef }
                add(talkgroup?.displayName ?: "TG $tgRef")
            }
            if (current.historyTalkgroupRefs.size > 1) add("${current.historyTalkgroupRefs.size} talkgroups")
            current.historyDate?.let { add("from $it") }
            if (current.historySort > 0) add("oldest first")
        }
        if (parts.isEmpty()) null else "Server filter: " + parts.joinToString(" · ")
    }

    LaunchedEffect(
        historyListState, selectedProfileId, server?.history?.size,
        server?.historyHasMore, server?.historyLoading, server?.status,
        normalizedHistoryQuery
    ) {
        val current = server ?: return@LaunchedEffect
        snapshotFlow {
            val info = historyListState.layoutInfo
            info.visibleItemsInfo.lastOrNull()?.index to info.totalItemsCount
        }.collect { (last, total) ->
            if (normalizedHistoryQuery.isBlank() &&
                InfiniteScrollPolicy.shouldLoad(
                    lastVisibleIndex = last, totalItems = total,
                    loadedRows = current.history.size,
                    hasMore = current.historyHasMore,
                    loading = current.historyLoading,
                    connected = current.status == ConnectionStatus.CONNECTED
                )
            ) viewModel.requestHistory(current.profile.id, reset = false)
        }
    }

    LazyColumn(
        modifier = modifier, state = historyListState,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Column(Modifier.padding(top = 16.dp)) {
                Text(
                    "History",
                    modifier = Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
                ProfileStrip(profiles, selectedProfileId, onSelectProfile)
            }
        }

        if (server == null) {
            item { Text("Connect the selected scanner to retrieve history.", modifier = Modifier.padding(16.dp)) }
        } else {
            item {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    HistoryIconAction(
                        icon = R.drawable.ic_fatline_refresh,
                        label = if (archiveFilterLabel == null) "Refresh all archive" else "All archive",
                        onClick = {
                            archiveSystemRef = null
                            archiveTalkgroupRefs = emptySet()
                            archiveGroup = null
                            archiveTag = null
                            archiveDate = ""
                            archiveTime = ""
                            archiveSort = -1
                            viewModel.requestHistory(server.profile.id, true)
                        },
                        enabled = server.status == ConnectionStatus.CONNECTED,
                        primary = true
                    )
                    playingCall?.let { call ->
                        HistoryIconAction(
                            icon = R.drawable.ic_fatline_talkgroup,
                            label = "Current TG",
                            onClick = {
                                archiveSystemRef = call.systemRef
                                archiveTalkgroupRefs = setOf(call.talkgroupRef)
                                archiveGroup = null
                                archiveTag = null
                                archiveDate = ""
                                archiveTime = ""
                                archiveSort = -1
                                viewModel.requestHistory(
                                    server.profile.id,
                                    true,
                                    call.systemRef,
                                    call.talkgroupRef
                                )
                            },
                            enabled = server.status == ConnectionStatus.CONNECTED
                        )
                        HistoryIconAction(
                            icon = R.drawable.ic_fatline_system,
                            label = "Current SYS",
                            onClick = {
                                archiveSystemRef = call.systemRef
                                archiveTalkgroupRefs = emptySet()
                                archiveGroup = null
                                archiveTag = null
                                archiveDate = ""
                                archiveTime = ""
                                archiveSort = -1
                                viewModel.requestHistory(
                                    server.profile.id,
                                    true,
                                    call.systemRef,
                                    null
                                )
                            },
                            enabled = server.status == ConnectionStatus.CONNECTED
                        )
                    }
                }
            }

            archiveFilterLabel?.let { label ->
                item {
                    Text(
                        label,
                        modifier = Modifier.padding(horizontal = 16.dp),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            item {
                Card(Modifier.padding(horizontal = 16.dp)) {
                    Column(
                        Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "Archive search",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                ArchiveMenuButton(
                                    title = "Group",
                                    icon = R.drawable.ic_fatline_group,
                                    selectedKey = archiveGroup.orEmpty(),
                                    choices = listOf(ArchiveMenuChoice("", "All groups")) +
                                        archiveGroups.map { ArchiveMenuChoice(it, it) },
                                    onSelect = { key ->
                                        archiveGroup = key.takeIf { it.isNotBlank() }
                                        archiveSystemRef = null
                                        archiveTalkgroupRefs = emptySet()
                                    }
                                )
                                ArchiveMenuButton(
                                    title = "Tag",
                                    icon = R.drawable.ic_fatline_tag,
                                    selectedKey = archiveTag.orEmpty(),
                                    choices = listOf(ArchiveMenuChoice("", "All tags")) +
                                        archiveTags.map { ArchiveMenuChoice(it, it) },
                                    onSelect = { key ->
                                        archiveTag = key.takeIf { it.isNotBlank() }
                                        archiveSystemRef = null
                                        archiveTalkgroupRefs = emptySet()
                                    }
                                )
                                ArchiveMenuButton(
                                    title = "System",
                                    icon = R.drawable.ic_fatline_system,
                                    selectedKey = archiveSystemRef?.toString().orEmpty(),
                                    choices = listOf(ArchiveMenuChoice("", "All systems")) +
                                        filteredSystems.map {
                                            ArchiveMenuChoice(it.systemRef.toString(), it.label)
                                        },
                                    onSelect = { key ->
                                        archiveSystemRef = key.toLongOrNull()
                                        archiveTalkgroupRefs = emptySet()
                                    }
                                )
                                Column {
                                    OutlinedButton(
                                        onClick = { archiveTalkgroupMenuExpanded = true },
                                        enabled = archiveSystemRef != null,
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                        modifier = Modifier.height(40.dp).semantics {
                                            contentDescription = if (archiveTalkgroupRefs.isEmpty()) {
                                                "Talkgroups: All"
                                            } else {
                                                "${archiveTalkgroupRefs.size} talkgroups selected"
                                            }
                                        }
                                    ) {
                                        if (archiveTalkgroupRefs.isNotEmpty()) {
                                            BadgedBox(badge = {
                                                Badge { Text(archiveTalkgroupRefs.size.toString()) }
                                            }) {
                                                Icon(
                                                    painterResource(R.drawable.ic_fatline_talkgroup),
                                                    null,
                                                    Modifier.size(20.dp)
                                                )
                                            }
                                        } else {
                                            Icon(
                                                painterResource(R.drawable.ic_fatline_talkgroup),
                                                null,
                                                Modifier.size(20.dp)
                                            )
                                        }
                                        Spacer(Modifier.width(6.dp))
                                        Text("Talkgroups", style = MaterialTheme.typography.labelMedium)
                                    }
                                    DropdownMenu(
                                        expanded = archiveTalkgroupMenuExpanded,
                                        onDismissRequest = { archiveTalkgroupMenuExpanded = false }
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text("All talkgroups") },
                                            onClick = { archiveTalkgroupRefs = emptySet() }
                                        )
                                        filteredTalkgroups.forEach { talkgroup ->
                                            val ref = talkgroup.talkgroupRef
                                            DropdownMenuItem(
                                                text = {
                                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                                        Checkbox(
                                                            checked = ref in archiveTalkgroupRefs,
                                                            onCheckedChange = null
                                                        )
                                                        Text(talkgroup.displayName)
                                                    }
                                                },
                                                onClick = {
                                                    archiveTalkgroupRefs = if (ref in archiveTalkgroupRefs) {
                                                        archiveTalkgroupRefs - ref
                                                    } else {
                                                        archiveTalkgroupRefs + ref
                                                    }
                                                }
                                            )
                                        }
                                        DropdownMenuItem(
                                            text = { Text("Done") },
                                            onClick = { archiveTalkgroupMenuExpanded = false }
                                        )
                                    }
                                }
                            if (favoriteArchiveChannels.isNotEmpty()) {
                                    ArchiveMenuButton(
                                        title = "Favorites",
                                    icon = R.drawable.ic_fatline_favorite,
                                        selectedKey = "",
                                        choices = listOf(ArchiveMenuChoice("", "Choose favorite")) +
                                            favoriteArchiveChannels.map { (system, talkgroup) ->
                                                ArchiveMenuChoice(
                                                    system.systemRef.toString() + ":" +
                                                        talkgroup.talkgroupRef,
                                                    system.label + " · " + talkgroup.displayName
                                                )
                                            },
                                        onSelect = { key ->
                                            val refs = key.split(":", limit = 2)
                                            if (refs.size == 2) {
                                                archiveSystemRef = refs[0].toLongOrNull()
                                                archiveTalkgroupRefs = refs[1].toLongOrNull()?.let { setOf(it) } ?: emptySet()
                                            }
                                        }
                                    )
                            }
                                ArchiveMenuButton(
                                    title = "Sort",
                                    icon = R.drawable.ic_fatline_sort,
                                    selectedKey = archiveSort.toString(),
                                    choices = listOf(
                                        ArchiveMenuChoice("-1", "Newest"),
                                        ArchiveMenuChoice("1", "Oldest")
                                    ),
                                    onSelect = { key ->
                                        archiveSort = key.toIntOrNull()?.let { if (it < 0) -1 else 1 } ?: -1
                                    }
                                )
                        }
                        OutlinedTextField(
                            value = archiveDate,
                            onValueChange = { archiveDate = it },
                            label = { Text("From date (YYYY-MM-DD, optional)") },
                            trailingIcon = {
                                TextButton(onClick = {
                                    val initialDate = runCatching { LocalDate.parse(archiveDate.trim()) }
                                        .getOrNull() ?: LocalDate.now()
                                    DatePickerDialog(
                                        context,
                                        { _, year, month, day ->
                                            archiveDate = LocalDate.of(year, month + 1, day).toString()
                                        },
                                        initialDate.year,
                                        initialDate.monthValue - 1,
                                        initialDate.dayOfMonth
                                    ).show()
                                }) { Text("Pick") }
                            },
                            isError = archiveDate.isNotBlank() &&
                                runCatching { LocalDate.parse(archiveDate.trim()) }.isFailure,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = archiveTime,
                            onValueChange = { archiveTime = it },
                            label = { Text("From time (HH:MM, optional)") },
                            isError = archiveTime.isNotBlank() && archiveDateIso == null,
                            singleLine = true,
                            enabled = archiveDate.isNotBlank(),
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (!archiveDateValid) {
                            Text(
                                "Invalid date or time. Use Pick, or clear both fields to search all dates.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    viewModel.requestHistoryFiltered(
                                        profileId = server.profile.id,
                                        systemRef = archiveSystemRef,
                                        talkgroupRef = archiveTalkgroupRefs.singleOrNull(),
                                        talkgroupRefs = archiveTalkgroupRefs.toList(),
                                        date = archiveDateIso,
                                        group = archiveGroup,
                                        tag = archiveTag,
                                        sort = archiveSort
                                    )
                                },
                                enabled = server.status == ConnectionStatus.CONNECTED && archiveDateValid
                            ) {
                                Icon(
                                    painterResource(R.drawable.ic_fatline_search),
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Search archive")
                            }
                            OutlinedButton(onClick = {
                                archiveSystemRef = null
                                archiveTalkgroupRefs = emptySet()
                                archiveGroup = null
                                archiveTag = null
                                archiveDate = ""
                                archiveTime = ""
                                archiveSort = -1
                            }) { Text("Clear") }
                        }
                        if (server.status != ConnectionStatus.CONNECTED) {
                            Text(
                                "Connect to the scanner to search the server archive.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Text(
                            "Older archive calls load automatically as you scroll.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            item {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedTextField(
                        value = historyQuery,
                        onValueChange = { historyQuery = it },
                        label = { Text("Filter loaded calls (not the full archive)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            visibleHistory.size.toString() + "/" + server.history.size + " shown",
                            style = MaterialTheme.typography.bodySmall
                        )
                        if (historyQuery.isNotBlank()) {
                            HistoryIconAction(
                                icon = R.drawable.ic_fatline_clear,
                                label = "Clear loaded history search",
                                onClick = { historyQuery = "" }
                            )
                        }
                    }
                }
            }

            if (server.history.isEmpty()) {
                item { Text("No calls loaded.", modifier = Modifier.padding(16.dp)) }
            } else if (visibleHistory.isEmpty()) {
                item { Text("No loaded calls match the search.", modifier = Modifier.padding(16.dp)) }
            } else {
                items(visibleHistory, key = { call -> "history-" + call.profileId + "-" + call.id }) { call ->
                    CallRow(
                        call,
                        time12hFormat = server.time12hFormat,
                        onContinue = { viewModel.continueHistory(call.profileId, call.id) },
                        onReplay = { viewModel.replay(call.profileId, call.id) },
                        onDownload = { viewModel.downloadCall(call.profileId, call.id) }
                    )
                }
            }
            if (server.historyLoading) {
                item { Text("Loading older calls…", modifier = Modifier.padding(16.dp)) }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

private data class TranscriptPageFilters(
    val systemId: Long? = null,
    val talkgroupId: Long? = null,
    val dateFrom: Long? = null,
    val dateTo: Long? = null,
    val search: String = ""
)

@Composable
private fun TranscriptsScreen(
    scanner: ScannerState,
    profiles: List<ServerProfile>,
    selectedProfileId: String?,
    onSelectProfile: (String) -> Unit,
    viewModel: ScannerViewModel,
    modifier: Modifier
) {
    val server = selectedProfileId?.let { scanner.servers[it] }
    val transcriptListState = remember(selectedProfileId) { LazyListState() }
    var search by remember(selectedProfileId) { mutableStateOf("") }
    var systemId by remember(selectedProfileId) { mutableStateOf<Long?>(null) }
    var talkgroupId by remember(selectedProfileId) { mutableStateOf<Long?>(null) }
    var dateFrom by remember(selectedProfileId) { mutableStateOf("") }
    var dateTo by remember(selectedProfileId) { mutableStateOf("") }
    // Editing the search form must not silently change the query for older
    // pages already on screen. Only Search commits a new paging filter.
    var activeFilters by remember(selectedProfileId) { mutableStateOf(TranscriptPageFilters()) }

    fun loadPage(offset: Int) {
        val current = server ?: return
        val filters = if (offset == 0) TranscriptPageFilters(
            systemId = systemId,
            talkgroupId = talkgroupId,
            dateFrom = transcriptDateBoundary(dateFrom, endOfDay = false),
            dateTo = transcriptDateBoundary(dateTo, endOfDay = true),
            search = search
        ).also { activeFilters = it } else activeFilters
        viewModel.refreshTranscripts(
            profileId = current.profile.id,
            offset = offset,
            append = offset > 0,
            systemId = filters.systemId,
            talkgroupId = filters.talkgroupId,
            dateFrom = filters.dateFrom,
            dateTo = filters.dateTo,
            search = filters.search
        )
    }

    LaunchedEffect(server?.profile?.id) {
        if (server != null && server.profile.pin.isNotBlank()) {
            loadPage(0)
        }
    }

    val availableSystems = remember(server?.systems) {
        server?.systems.orEmpty().filter { it.systemId != null }
    }
    val availableTalkgroups = remember(availableSystems, systemId) {
        availableSystems
            .filter { systemId == null || it.systemId == systemId }
            .flatMap { it.talkgroups }
            .filter { it.talkgroupId != null }
    }

    LaunchedEffect(
        transcriptListState, selectedProfileId, server?.transcripts?.size,
        server?.transcriptsOffset, server?.transcriptsHasMore, server?.transcriptsLoading
    ) {
        val current = server ?: return@LaunchedEffect
        snapshotFlow {
            val info = transcriptListState.layoutInfo
            info.visibleItemsInfo.lastOrNull()?.index to info.totalItemsCount
        }.collect { (last, total) ->
            if (InfiniteScrollPolicy.shouldLoad(
                    lastVisibleIndex = last, totalItems = total,
                    loadedRows = current.transcripts.size,
                    hasMore = current.transcriptsHasMore,
                    loading = current.transcriptsLoading,
                    connected = current.profile.pin.isNotBlank()
                )
            ) loadPage(current.transcriptsOffset + 50)
        }
    }

    LazyColumn(
        modifier = modifier, state = transcriptListState,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Column(Modifier.padding(top = 16.dp)) {
                Text(
                    "Transcripts",
                    modifier = Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
                ProfileStrip(profiles, selectedProfileId, onSelectProfile)
            }
        }

        if (server == null) {
            item { Text("Connect the selected scanner to load transcripts.", modifier = Modifier.padding(16.dp)) }
        } else if (server.profile.pin.isBlank()) {
            item { Text("Sign in to this scanner to load transcripts.", modifier = Modifier.padding(16.dp)) }
        } else {
            item {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    label = { Text("Search transcript text") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                )
            }
            item {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = dateFrom,
                        onValueChange = { dateFrom = it },
                        label = { Text("From YYYY-MM-DD") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = dateTo,
                        onValueChange = { dateTo = it },
                        label = { Text("To YYYY-MM-DD") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            if (availableSystems.isNotEmpty()) {
                item { Text("System", modifier = Modifier.padding(horizontal = 16.dp), fontWeight = FontWeight.SemiBold) }
                item {
                    LazyRow(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        item {
                            if (systemId == null) {
                                Button(onClick = { systemId = null; talkgroupId = null }) { Text("All") }
                            } else {
                                OutlinedButton(onClick = { systemId = null; talkgroupId = null }) { Text("All") }
                            }
                        }
                        items(availableSystems, key = { "transcript-system-" + (it.systemId ?: it.systemRef) }) { system ->
                            if (systemId == system.systemId) {
                                Button(onClick = { systemId = system.systemId; talkgroupId = null }) { Text(system.label) }
                            } else {
                                OutlinedButton(onClick = { systemId = system.systemId; talkgroupId = null }) { Text(system.label) }
                            }
                        }
                    }
                }
            }
            if (availableTalkgroups.isNotEmpty()) {
                item { Text("Talkgroup", modifier = Modifier.padding(horizontal = 16.dp), fontWeight = FontWeight.SemiBold) }
                item {
                    LazyRow(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        item {
                            if (talkgroupId == null) {
                                Button(onClick = { talkgroupId = null }) { Text("All") }
                            } else {
                                OutlinedButton(onClick = { talkgroupId = null }) { Text("All") }
                            }
                        }
                        items(availableTalkgroups, key = { "transcript-talkgroup-" + (it.talkgroupId ?: it.talkgroupRef) }) { talkgroup ->
                            if (talkgroupId == talkgroup.talkgroupId) {
                                Button(onClick = { talkgroupId = talkgroup.talkgroupId }) { Text(talkgroup.displayName) }
                            } else {
                                OutlinedButton(onClick = { talkgroupId = talkgroup.talkgroupId }) { Text(talkgroup.displayName) }
                            }
                        }
                    }
                }
            }
            item {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { loadPage(0) },
                        enabled = !server.transcriptsLoading
                    ) { Text(if (server.transcriptsLoading) "Loading…" else "Search") }
                    OutlinedButton(
                        onClick = {
                            search = ""
                            systemId = null
                            talkgroupId = null
                            dateFrom = ""
                            dateTo = ""
                            activeFilters = TranscriptPageFilters()
                            viewModel.refreshTranscripts(server.profile.id, offset = 0)
                        },
                        enabled = !server.transcriptsLoading
                    ) { Text("Clear") }
                }
            }

            server.transcriptsError?.let { error ->
                item { Text(error, modifier = Modifier.padding(horizontal = 16.dp)) }
            }

            if (!server.transcriptsLoading && server.transcripts.isEmpty()) {
                item { Text("No transcripts found.", modifier = Modifier.padding(horizontal = 16.dp)) }
            }

            items(server.transcripts, key = { "transcript-" + it.profileId + "-" + it.callId }) { transcript ->
                Card(
                    onClick = { viewModel.replay(server.profile.id, transcript.callId) },
                    modifier = Modifier.padding(horizontal = 16.dp)
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            transcript.talkgroupLabel ?: transcript.talkgroupName ?: "Call ${transcript.callId}",
                            fontWeight = FontWeight.SemiBold
                        )
                        transcript.systemLabel?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        transcript.timestamp?.let {
                            Text(
                                formatTranscriptTimestamp(it, server.time12hFormat),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        transcript.alertSummary?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        Text(
                            transcript.reviewedTranscript?.takeIf { it.isNotBlank() } ?: transcript.transcript,
                            style = MaterialTheme.typography.bodyMedium
                        )
                        transcript.transcriptionStatus?.let {
                            Text("Status: $it", style = MaterialTheme.typography.bodySmall)
                        }
                        Text("Tap to play", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            if (server.transcriptsLoading) {
                item { Text("Loading transcripts…", modifier = Modifier.padding(16.dp)) }
            } else if (server.transcripts.isNotEmpty() && !server.transcriptsHasMore) {
                item { Text("End of transcripts", modifier = Modifier.padding(16.dp)) }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun AlertsScreen(
    scanner: ScannerState,
    profiles: List<ServerProfile>,
    selectedProfileId: String?,
    onSelectProfile: (String) -> Unit,
    viewModel: ScannerViewModel,
    modifier: Modifier
) {
    val server = selectedProfileId?.let { scanner.servers[it] }
    var alertQuery by remember(selectedProfileId) { mutableStateOf("") }
    var preferenceQuery by remember(selectedProfileId) { mutableStateOf("") }
    var showAlertPreferences by remember(selectedProfileId) { mutableStateOf(false) }
    var keywordListEditorId by remember(selectedProfileId) { mutableStateOf<Long?>(null) }
    var keywordListEditorLabel by remember(selectedProfileId) { mutableStateOf("") }
    var keywordListEditorDescription by remember(selectedProfileId) { mutableStateOf("") }
    var keywordListEditorKeywords by remember(selectedProfileId) { mutableStateOf("") }
    var localTranscriptRules by remember(selectedProfileId) {
        mutableStateOf(selectedProfileId?.let(viewModel::localTranscriptRules).orEmpty())
    }
    var localTranscriptEnabled by remember(selectedProfileId) {
        mutableStateOf(selectedProfileId?.let(viewModel::localTranscriptAlertsEnabled) == true)
    }
    var localTranscriptBatterySaver by remember(selectedProfileId) {
        mutableStateOf(selectedProfileId?.let(viewModel::localTranscriptBatterySaver) ?: true)
    }
    var localTranscriptSaved by remember(selectedProfileId) { mutableStateOf(false) }
    val normalizedQuery = alertQuery.trim().lowercase()
    val normalizedPreferenceQuery = preferenceQuery.trim().lowercase()
    val visibleAlerts = remember(selectedProfileId, server?.alerts, normalizedQuery) {
        val alerts = server?.alerts.orEmpty()
        if (normalizedQuery.isEmpty()) alerts else alerts.filter { alert ->
            alert.title.lowercase().contains(normalizedQuery) ||
            alert.body.lowercase().contains(normalizedQuery) ||
            alert.systemLabel?.lowercase()?.contains(normalizedQuery) == true ||
            alert.talkgroupLabel?.lowercase()?.contains(normalizedQuery) == true ||
            alert.talkgroupName?.lowercase()?.contains(normalizedQuery) == true ||
            alert.alertType?.lowercase()?.contains(normalizedQuery) == true ||
            alert.matchedToneSets.any { it.lowercase().contains(normalizedQuery) } ||
            alert.keywords.any { it.lowercase().contains(normalizedQuery) } ||
            alert.transcript?.lowercase()?.contains(normalizedQuery) == true ||
            alert.summary?.lowercase()?.contains(normalizedQuery) == true ||
            alert.incidentAddress?.lowercase()?.contains(normalizedQuery) == true ||
            alert.incidentNature?.lowercase()?.contains(normalizedQuery) == true
        }
    }
    val visiblePreferenceChannels = remember(selectedProfileId, server?.systems, normalizedPreferenceQuery) {
        val channels = server?.systems.orEmpty().flatMap { system ->
            system.talkgroups.map { talkgroup -> system to talkgroup }
        }
        if (normalizedPreferenceQuery.isEmpty()) channels else channels.filter { (system, talkgroup) ->
            system.label.lowercase().contains(normalizedPreferenceQuery) ||
            talkgroup.displayName.lowercase().contains(normalizedPreferenceQuery) ||
            talkgroup.tag.lowercase().contains(normalizedPreferenceQuery) ||
            talkgroup.talkgroupRef.toString().contains(normalizedPreferenceQuery)
        }
    }

    LaunchedEffect(server?.profile?.id) {
        if (server != null && server.status == ConnectionStatus.CONNECTED && server.profile.pin.isNotBlank()) {
            viewModel.refreshAlerts(server.profile.id)
            viewModel.refreshSystemAlerts(server.profile.id)
            viewModel.refreshAlertPreferences(server.profile.id)
            viewModel.refreshAlertKeywordLists(server.profile.id)
        }
    }

    LazyColumn(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Column(Modifier.padding(top = 16.dp)) {
                Text(
                    "Alerts",
                    modifier = Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
                ProfileStrip(profiles, selectedProfileId, onSelectProfile)
            }
        }

        if (selectedProfileId != null) {
            item {
                Card(Modifier.padding(horizontal = 16.dp)) {
                    Column(
                        Modifier.fillMaxWidth().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("Local transcript alerts", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Match phrases on this phone. Live CALL transcripts are checked as received. " +
                                "Delayed transcripts are polled in the background even if audio is paused.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = localTranscriptEnabled,
                                onCheckedChange = {
                                    localTranscriptEnabled = it
                                    localTranscriptSaved = false
                                }
                            )
                            Text("Monitor transcripts and notify on matches")
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = localTranscriptBatterySaver,
                                onCheckedChange = {
                                    localTranscriptBatterySaver = it
                                    localTranscriptSaved = false
                                }
                            )
                            Text("Battery saver (1-minute checks instead of 30 seconds)")
                        }
                        OutlinedTextField(
                            value = localTranscriptRules,
                            onValueChange = {
                                localTranscriptRules = it
                                localTranscriptSaved = false
                            },
                            label = { Text("Keywords or phrases") },
                            supportingText = {
                                Text("Separate terms with commas or new lines. Matches whole words, ignoring case.")
                            },
                            minLines = 3,
                            maxLines = 6,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = {
                                viewModel.configureLocalTranscriptAlerts(
                                    selectedProfileId, localTranscriptRules,
                                    localTranscriptEnabled, localTranscriptBatterySaver
                                )
                                localTranscriptSaved = true
                            },
                            enabled = !localTranscriptEnabled || localTranscriptRules.isNotBlank()
                        ) { Text("Save local rules") }
                        if (localTranscriptSaved) {
                            Text("Saved on this device.", style = MaterialTheme.typography.bodySmall)
                        }
                        if (localTranscriptEnabled && server != null) {
                            Text(
                                "Status: " + server.localTranscriptMonitorStatus,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Text(
                            "Monitoring requires FatLine's foreground scanner service to be running. " +
                                "Battery saver may delay late-transcript matches by about 1 minute; " +
                                "live calls can match immediately when the scanner sends their text. " +
                                "Polling delayed transcripts requires a scanner PIN and server transcript access. " +
                                "Existing server alert notifications are replaced while this monitor is enabled. " +
                                "No ThinLine-hosted push connection is used.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }
        if (server == null) {
            item { Text("Connect the selected scanner to load alerts.", modifier = Modifier.padding(16.dp)) }
        } else {
            item {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = {
                            viewModel.refreshAlerts(server.profile.id)
                            viewModel.refreshSystemAlerts(server.profile.id)
                        },
                        enabled = server.status == ConnectionStatus.CONNECTED &&
                            server.profile.pin.isNotBlank() &&
                            !server.alertsLoading &&
                            !server.systemAlertsLoading
                    ) {
                        Text(
                            if (server.alertsLoading || server.systemAlertsLoading) "Refreshing…"
                            else "Refresh"
                        )
                    }
                    Text(
                        visibleAlerts.size.toString() + "/" + server.alerts.size + " shown",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            server.alertsError?.takeIf { it.isNotBlank() }?.let { message ->
                item {
                    Text(
                        message,
                        modifier = Modifier.padding(horizontal = 16.dp),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            server.systemAlertsError?.takeIf { it.isNotBlank() }?.let { message ->
                item {
                    Text(
                        message,
                        modifier = Modifier.padding(horizontal = 16.dp),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            if (
                server.canViewSystemAlerts ||
                server.systemAlerts.isNotEmpty() ||
                server.systemAlertsLoading
            ) {
                item {
                    Card(Modifier.padding(horizontal = 16.dp)) {
                        Column(
                            Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("System health alerts", fontWeight = FontWeight.SemiBold)
                            if (server.systemAlertsLoading) {
                                Text("Refreshing system alerts…", style = MaterialTheme.typography.bodySmall)
                            } else if (server.systemAlerts.isEmpty()) {
                                Text("No active system alerts.", style = MaterialTheme.typography.bodySmall)
                            } else {
                                server.systemAlerts.forEachIndexed { index, systemAlert ->
                                    if (index > 0) HorizontalDivider()
                                    Text(
                                        listOf(systemAlert.severity, systemAlert.alertType)
                                            .filter { it.isNotBlank() }
                                            .joinToString(" · "),
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                    Text(systemAlert.title, fontWeight = FontWeight.Medium)
                                    if (systemAlert.message.isNotBlank()) {
                                        Text(systemAlert.message, style = MaterialTheme.typography.bodySmall)
                                    }
                                    systemAlert.data?.takeIf { it.isNotBlank() }?.let { data ->
                                        Text(data, style = MaterialTheme.typography.bodySmall)
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            viewModel.dismissSystemAlert(
                                                server.profile.id,
                                                systemAlert.id
                                            )
                                        },
                                        enabled = !server.systemAlertsLoading
                                    ) { Text("Dismiss") }
                                }
                            }
                        }
                    }
                }
            }

            item {
                OutlinedTextField(
                    value = alertQuery,
                    onValueChange = { alertQuery = it },
                    label = { Text("Search alerts") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                )
            }

            item {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = {
                                showAlertPreferences = !showAlertPreferences
                                if (showAlertPreferences) {
                                    viewModel.refreshAlertPreferences(server.profile.id)
                                    viewModel.refreshAlertKeywordLists(server.profile.id)
                                }
                            },
                            enabled = server.profile.pin.isNotBlank()
                        ) {
                            Text(if (showAlertPreferences) "Hide alert settings" else "Alert settings")
                        }
                        if (server.alertPreferencesLoading) {
                            Text("Loading settings…", style = MaterialTheme.typography.bodySmall)
                        } else if (server.alertPreferencesSaving) {
                            Text("Saving settings…", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    server.alertPreferencesError?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                    server.alertKeywordListsError?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                    if (showAlertPreferences && server.alertKeywordListsLoading) {
                        Text("Loading keyword lists…", style = MaterialTheme.typography.bodySmall)
                    } else if (showAlertPreferences && server.alertKeywordListsSaving) {
                        Text("Saving keyword lists…", style = MaterialTheme.typography.bodySmall)
                    }
                    if (showAlertPreferences) {
                        OutlinedTextField(
                            value = preferenceQuery,
                            onValueChange = { preferenceQuery = it },
                            label = { Text("Search alert channels") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            visiblePreferenceChannels.size.toString() + " channels shown",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            if (showAlertPreferences) {
                item {
                    Card(Modifier.padding(horizontal = 16.dp)) {
                        Column(
                            Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("Manage keyword lists", fontWeight = FontWeight.SemiBold)
                            Text(
                                if (keywordListEditorId == null) {
                                    "Create a reusable keyword list for alert matching."
                                } else {
                                    "Editing keyword list #" + keywordListEditorId
                                },
                                style = MaterialTheme.typography.bodySmall
                            )
                            OutlinedTextField(
                                value = keywordListEditorLabel,
                                onValueChange = { keywordListEditorLabel = it },
                                label = { Text("List name") },
                                singleLine = true,
                                enabled = !server.alertKeywordListsSaving,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = keywordListEditorDescription,
                                onValueChange = { keywordListEditorDescription = it },
                                label = { Text("Description") },
                                singleLine = true,
                                enabled = !server.alertKeywordListsSaving,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = keywordListEditorKeywords,
                                onValueChange = { keywordListEditorKeywords = it },
                                label = { Text("Keywords") },
                                supportingText = { Text("Separate phrases with commas or new lines.") },
                                enabled = !server.alertKeywordListsSaving,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        val listId = keywordListEditorId
                                        if (listId == null) {
                                            viewModel.createAlertKeywordList(
                                                server.profile.id,
                                                keywordListEditorLabel,
                                                keywordListEditorDescription,
                                                keywordListEditorKeywords
                                            )
                                        } else {
                                            viewModel.updateAlertKeywordList(
                                                server.profile.id,
                                                listId,
                                                keywordListEditorLabel,
                                                keywordListEditorDescription,
                                                keywordListEditorKeywords
                                            )
                                        }
                                    },
                                    enabled = keywordListEditorLabel.isNotBlank() &&
                                        !server.alertKeywordListsSaving
                                ) {
                                    Text(if (keywordListEditorId == null) "Create list" else "Save changes")
                                }
                                if (keywordListEditorId != null) {
                                    OutlinedButton(
                                        onClick = {
                                            keywordListEditorId = null
                                            keywordListEditorLabel = ""
                                            keywordListEditorDescription = ""
                                            keywordListEditorKeywords = ""
                                        },
                                        enabled = !server.alertKeywordListsSaving
                                    ) { Text("Cancel edit") }
                                }
                            }

                            if (server.alertKeywordLists.isEmpty() && !server.alertKeywordListsLoading) {
                                Text("No keyword lists yet.", style = MaterialTheme.typography.bodySmall)
                            } else {
                                server.alertKeywordLists.forEach { keywordList ->
                                    Column(
                                        Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(keywordList.label, fontWeight = FontWeight.Medium)
                                        if (keywordList.description.isNotBlank()) {
                                            Text(
                                                keywordList.description,
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                        }
                                        Text(
                                            keywordList.keywords.size.toString() + " keyword(s)",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            OutlinedButton(
                                                onClick = {
                                                    keywordListEditorId = keywordList.id
                                                    keywordListEditorLabel = keywordList.label
                                                    keywordListEditorDescription = keywordList.description
                                                    keywordListEditorKeywords =
                                                        keywordList.keywords.joinToString(", ")
                                                },
                                                enabled = !server.alertKeywordListsSaving
                                            ) { Text("Edit") }
                                            OutlinedButton(
                                                onClick = {
                                                    if (keywordListEditorId == keywordList.id) {
                                                        keywordListEditorId = null
                                                        keywordListEditorLabel = ""
                                                        keywordListEditorDescription = ""
                                                        keywordListEditorKeywords = ""
                                                    }
                                                    viewModel.deleteAlertKeywordList(
                                                        server.profile.id,
                                                        keywordList.id
                                                    )
                                                },
                                                enabled = !server.alertKeywordListsSaving
                                            ) { Text("Delete") }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                itemsIndexed(
                    visiblePreferenceChannels,
                    key = { index, pair ->
                        "alert-pref-" + server.profile.id + "-" + index + "-" +
                            pair.second.systemRef + "-" + pair.second.talkgroupRef
                    }
                ) { _, pair ->
                    val system = pair.first
                    val talkgroup = pair.second
                    val preference = server.alertPreferences.firstOrNull {
                        it.systemRef == talkgroup.systemRef && it.talkgroupRef == talkgroup.talkgroupRef
                    }
                    val alertEnabled = preference?.alertEnabled == true
                    val toneAlerts = preference?.toneAlerts ?: true
                    val keywordAlerts = preference?.keywordAlerts ?: true
                    val selectedToneSetIds = preference?.toneSetIds.orEmpty().toSet()
                    var showToneSets by remember(
                        server.profile.id,
                        talkgroup.systemRef,
                        talkgroup.talkgroupRef
                    ) { mutableStateOf(false) }
                    var showKeywordLists by remember(
                        server.profile.id,
                        talkgroup.systemRef,
                        talkgroup.talkgroupRef
                    ) { mutableStateOf(false) }

                    var showChannelSoundMenu by remember(
                        server.profile.id,
                        talkgroup.systemRef,
                        talkgroup.talkgroupRef
                    ) { mutableStateOf(false) }

                    var customKeywordsText by remember(
                        server.profile.id,
                        talkgroup.systemRef,
                        talkgroup.talkgroupRef,
                        preference?.keywords
                    ) {
                        mutableStateOf(preference?.keywords?.joinToString(", ").orEmpty())
                    }

                    Card(Modifier.padding(horizontal = 16.dp)) {
                        Column(
                            Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(talkgroup.displayName, fontWeight = FontWeight.SemiBold)
                            Text(
                                system.label + " · TG " + talkgroup.talkgroupRef,
                                style = MaterialTheme.typography.bodySmall
                            )
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                item {
                                    if (alertEnabled) {
                                        Button(
                                            onClick = {
                                                viewModel.setAlertPreference(
                                                    server.profile.id,
                                                    talkgroup.key,
                                                    alertEnabled = false
                                                )
                                            }
                                        ) { Text("Alert ✓") }
                                    } else {
                                        OutlinedButton(
                                            onClick = {
                                                viewModel.setAlertPreference(
                                                    server.profile.id,
                                                    talkgroup.key,
                                                    alertEnabled = true
                                                )
                                            }
                                        ) { Text("Alert off") }
                                    }
                                }
                                item {
                                    Column {
                                        OutlinedButton(onClick = { showChannelSoundMenu = true }) {
                                            Text(
                                                "Sound: " +
                                                    ServerAlertSounds.labelFor(preference?.notificationSound)
                                            )
                                        }
                                        DropdownMenu(
                                            expanded = showChannelSoundMenu,
                                            onDismissRequest = { showChannelSoundMenu = false }
                                        ) {
                                            ServerAlertSounds.choices.forEach { sound ->
                                                DropdownMenuItem(
                                                    text = { Text(sound.label) },
                                                    onClick = {
                                                        showChannelSoundMenu = false
                                                        viewModel.setAlertNotificationSound(
                                                            server.profile.id,
                                                            talkgroup.key,
                                                            sound.fileName
                                                        )
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                                item {
                                    when {
                                        !talkgroup.toneDetectionEnabled -> {
                                            OutlinedButton(
                                                onClick = {},
                                                enabled = false
                                            ) { Text("Tone unavailable") }
                                        }
                                        toneAlerts -> {
                                            Button(
                                                onClick = {
                                                    viewModel.setAlertPreference(
                                                        server.profile.id,
                                                        talkgroup.key,
                                                        toneAlerts = false
                                                    )
                                                }
                                            ) { Text("Tone ✓") }
                                        }
                                        else -> {
                                            OutlinedButton(
                                                onClick = {
                                                    viewModel.setAlertPreference(
                                                        server.profile.id,
                                                        talkgroup.key,
                                                        toneAlerts = true
                                                    )
                                                }
                                            ) { Text("Tone off") }
                                        }
                                    }
                                }
                                if (talkgroup.toneDetectionEnabled && talkgroup.toneSets.isNotEmpty()) {
                                    item {
                                        OutlinedButton(onClick = { showToneSets = !showToneSets }) {
                                            Text(
                                                if (selectedToneSetIds.isEmpty()) {
                                                    "Tones all"
                                                } else {
                                                    "Tones " + selectedToneSetIds.size + "/" + talkgroup.toneSets.size
                                                }
                                            )
                                        }
                                    }
                                }
                                item {
                                    if (keywordAlerts) {
                                        Button(
                                            onClick = {
                                                viewModel.setAlertPreference(
                                                    server.profile.id,
                                                    talkgroup.key,
                                                    keywordAlerts = false
                                                )
                                            }
                                        ) { Text("Keyword ✓") }
                                    } else {
                                        OutlinedButton(
                                            onClick = {
                                                viewModel.setAlertPreference(
                                                    server.profile.id,
                                                    talkgroup.key,
                                                    keywordAlerts = true
                                                )
                                            }
                                        ) { Text("Keyword off") }
                                    }
                                }
                                item {
                                    OutlinedButton(onClick = { showKeywordLists = !showKeywordLists }) {
                                        Text(
                                            "Lists " +
                                                (preference?.keywordListIds?.size ?: 0) +
                                                "/" + server.alertKeywordLists.size
                                        )
                                    }
                                }
                            }
                            if (showToneSets && talkgroup.toneDetectionEnabled && talkgroup.toneSets.isNotEmpty()) {
                                Text(
                                    "Leave all unselected to alert on every tone set.",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(talkgroup.toneSets, key = { it.id }) { toneSet ->
                                        val selected = toneSet.id in selectedToneSetIds
                                        var showToneSoundMenu by remember(
                                            server.profile.id,
                                            talkgroup.systemRef,
                                            talkgroup.talkgroupRef,
                                            toneSet.id
                                        ) { mutableStateOf(false) }
                                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            if (selected) {
                                                Button(
                                                    onClick = {
                                                        viewModel.setAlertToneSets(
                                                            server.profile.id,
                                                            talkgroup.key,
                                                            selectedToneSetIds - toneSet.id
                                                        )
                                                    }
                                                ) { Text(toneSet.label + " ✓") }
                                            } else {
                                                OutlinedButton(
                                                    onClick = {
                                                        viewModel.setAlertToneSets(
                                                            server.profile.id,
                                                            talkgroup.key,
                                                            selectedToneSetIds + toneSet.id
                                                        )
                                                    }
                                                ) { Text(toneSet.label) }
                                            }
                                            OutlinedButton(onClick = { showToneSoundMenu = true }) {
                                                Text(
                                                    "Sound: " +
                                                        ServerAlertSounds.labelFor(
                                                            preference?.toneSetSounds?.get(toneSet.id)
                                                        )
                                                )
                                            }
                                            DropdownMenu(
                                                expanded = showToneSoundMenu,
                                                onDismissRequest = { showToneSoundMenu = false }
                                            ) {
                                                ServerAlertSounds.choices.forEach { sound ->
                                                    DropdownMenuItem(
                                                        text = { Text(sound.label) },
                                                        onClick = {
                                                            showToneSoundMenu = false
                                                            viewModel.setAlertToneSetSound(
                                                                server.profile.id,
                                                                talkgroup.key,
                                                                toneSet.id,
                                                                sound.fileName
                                                            )
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            if (showKeywordLists) {
                                if (server.alertKeywordLists.isEmpty() && !server.alertKeywordListsLoading) {
                                    Text(
                                        "No server keyword lists are available.",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                } else {
                                    val selectedIds = preference?.keywordListIds.orEmpty().toSet()
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        items(server.alertKeywordLists, key = { it.id }) { keywordList ->
                                            val selected = keywordList.id in selectedIds
                                            if (selected) {
                                                Button(
                                                    onClick = {
                                                        viewModel.setAlertKeywordLists(
                                                            server.profile.id,
                                                            talkgroup.key,
                                                            selectedIds - keywordList.id
                                                        )
                                                    }
                                                ) {
                                                    Text(keywordList.label + " ✓")
                                                }
                                            } else {
                                                OutlinedButton(
                                                    onClick = {
                                                        viewModel.setAlertKeywordLists(
                                                            server.profile.id,
                                                            talkgroup.key,
                                                            selectedIds + keywordList.id
                                                        )
                                                    }
                                                ) {
                                                    Text(keywordList.label)
                                                }
                                            }
                                        }
                                    }
                                    server.alertKeywordLists
                                        .filter { it.id in selectedIds }
                                        .takeIf { it.isNotEmpty() }
                                        ?.let { selected ->
                                            Text(
                                                selected.joinToString(" · ") {
                                                    it.label + " (" + it.keywords.size + " words)"
                                                },
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                        }
                                }
                            }

                            if (showKeywordLists) {
                                OutlinedTextField(
                                    value = customKeywordsText,
                                    onValueChange = { customKeywordsText = it },
                                    label = { Text("Custom keywords") },
                                    supportingText = { Text("Separate phrases with commas or new lines.") },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                OutlinedButton(
                                    onClick = {
                                        viewModel.setAlertKeywords(
                                            server.profile.id,
                                            talkgroup.key,
                                            customKeywordsText
                                        )
                                    }
                                ) { Text("Save keywords") }
                            }

                            if (preference != null) {
                                val detail = buildList {
                                    if (preference.toneSetIds.isNotEmpty()) {
                                        add(preference.toneSetIds.size.toString() + " tone set(s)")
                                    }
                                    if (preference.keywords.isNotEmpty()) {
                                        add(preference.keywords.size.toString() + " keyword(s)")
                                    }
                                    if (preference.keywordListIds.isNotEmpty()) {
                                        add(preference.keywordListIds.size.toString() + " keyword list(s)")
                                    }
                                    if (preference.notificationSound.isNotBlank()) {
                                        add("sound " + preference.notificationSound)
                                    }
                                    if (preference.pagerAlert) add("pager alert")
                                }.joinToString(" · ")
                                if (detail.isNotBlank()) {
                                    Text(detail, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
                item {
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                }
            }

            if (server.alerts.isEmpty() && !server.alertsLoading) {
                item { Text("No alerts loaded.", modifier = Modifier.padding(16.dp)) }
            } else if (visibleAlerts.isEmpty() && alertQuery.isNotBlank()) {
                item { Text("No alerts match the search.", modifier = Modifier.padding(16.dp)) }
            } else {
                itemsIndexed(
                    visibleAlerts,
                    key = { index, alert -> "alert-" + server.profile.id + "-" + index + "-" + alert.stableKey }
                ) { _, alert ->
                    AlertCard(
                        alert,
                        mappingEnabled = server.incidentMappingEnabled,
                        time12hFormat = server.time12hFormat,
                        onReplay = alert.callId?.takeIf { it > 0 }?.let { callId ->
                            { viewModel.playNow(alert.profileId, callId) }
                        },
                        onDelete = { viewModel.dismissAlert(alert) }
                    )
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun SettingsScreen(
    scanner: ScannerState,
    profiles: List<ServerProfile>,
    selectedProfileId: String?,
    onSelectProfile: (String) -> Unit,
    viewModel: ScannerViewModel,
    modifier: Modifier
) {
    val loginState by viewModel.accountLogin.collectAsStateWithLifecycle()
    val accountProfiles by viewModel.accountProfiles.collectAsStateWithLifecycle()
    val passwordRecovery by viewModel.passwordRecovery.collectAsStateWithLifecycle()
    val accountPasswordChange by viewModel.accountPasswordChange.collectAsStateWithLifecycle()
    val accountEmailChange by viewModel.accountEmailChange.collectAsStateWithLifecycle()
    val performanceCapture by ScannerService.performanceCapture.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var lockScreenStatus by remember { mutableStateOf(ScannerService.lockScreenNotificationStatus(context)) }
    val lockScreenSettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        // Re-read effective app/channel access after Android Settings closes.
        lockScreenStatus = ScannerService.lockScreenNotificationStatus(context)
    }
    var performanceScenario by remember { mutableStateOf("Idle monitoring") }
    var performanceScenarioMenu by remember { mutableStateOf(false) }
    var githubTokenText by remember { mutableStateOf("") }
    var githubConfigured by remember { mutableStateOf(GitHubDiagnosticsCredentials.configured(context)) }
    var githubUploadStatus by remember { mutableStateOf(GitHubDiagnosticsCredentials.status(context)) }
    var githubSetupError by remember { mutableStateOf<String?>(null) }
    var editingId by remember(selectedProfileId) {
        mutableStateOf(selectedProfileId ?: UUID.randomUUID().toString())
    }
    val editing = profiles.firstOrNull { it.id == editingId }
    val accountProfileState = accountProfiles[editingId]
    val connectedServer = scanner.servers[editingId]
    var backlogMinutesText by remember(editingId, connectedServer?.livefeedBacklogMinutes) {
        mutableStateOf((connectedServer?.livefeedBacklogMinutes ?: 0).toString())
    }
    var name by remember(editingId, editing?.name) { mutableStateOf(editing?.name ?: "Scanner") }
    var url by remember(editingId, editing?.baseUrl) { mutableStateOf(editing?.baseUrl ?: "") }
    var username by remember(editingId) { mutableStateOf("") }
    var password by remember(editingId) { mutableStateOf("") }
    var forcedNewPassword by remember(editingId) { mutableStateOf("") }
    var forcedConfirmPassword by remember(editingId) { mutableStateOf("") }
    var showPasswordRecovery by remember(editingId) { mutableStateOf(false) }
    var recoveryEmail by remember(editingId) { mutableStateOf("") }
    var recoveryCode by remember(editingId) { mutableStateOf("") }
    var recoveryNewPassword by remember(editingId) { mutableStateOf("") }
    var accountPasswordCode by remember(editingId) { mutableStateOf("") }
    var accountNewPassword by remember(editingId) { mutableStateOf("") }
    var emailChangeCode by remember(editingId) { mutableStateOf("") }
    var emailChangeNewAddress by remember(editingId) { mutableStateOf("") }
    var emailChangePassword by remember(editingId) { mutableStateOf("") }
    var pin by remember(editingId, editing?.pin) { mutableStateOf(editing?.pin ?: "") }
    var alertSoundLabel by remember(editingId) {
        mutableStateOf(AlertSoundPreferences.displayName(context, editingId))
    }
    var disconnectSoundLabel by remember(editingId) {
        mutableStateOf(AlertSoundPreferences.displayDisconnectName(context, editingId))
    }
    var weatherSoundLabel by remember(editingId) {
        mutableStateOf(AlertSoundPreferences.displayWeatherName(context, editingId))
    }
    var weatherSoundEnabled by remember(editingId) {
        mutableStateOf(AlertSoundPreferences.isWeatherSoundEnabled(context, editingId))
    }
    val alertSoundPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            @Suppress("DEPRECATION")
            val picked = result.data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            AlertSoundPreferences.set(context, editingId, picked)
            alertSoundLabel = AlertSoundPreferences.displayName(context, editingId)
        }
    }

    val disconnectSoundPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            @Suppress("DEPRECATION")
            val picked = result.data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            AlertSoundPreferences.setDisconnect(context, editingId, picked)
            disconnectSoundLabel = AlertSoundPreferences.displayDisconnectName(context, editingId)
        }
    }
    val weatherSoundPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            @Suppress("DEPRECATION")
            val picked = result.data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            AlertSoundPreferences.setWeather(context, editingId, picked)
            weatherSoundLabel = AlertSoundPreferences.displayWeatherName(context, editingId)
        }
    }

    LaunchedEffect(loginState.message) {
        if (loginState.message == "Signed in") {
            password = ""
            forcedNewPassword = ""
            forcedConfirmPassword = ""
        }
    }

    LaunchedEffect(passwordRecovery.message) {
        if (passwordRecovery.message == "Password reset successful") {
            recoveryCode = ""
            recoveryNewPassword = ""
            password = ""
        }
    }

    LaunchedEffect(accountPasswordChange.message) {
        if (accountPasswordChange.message == "Password updated successfully") {
            accountPasswordCode = ""
            accountNewPassword = ""
            password = ""
        }
    }

    LazyColumn(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text(
                "Settings",
                modifier = Modifier.padding(16.dp),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold
            )
        }

        item {
            LazyRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(profiles, key = { it.id }) { profile ->
                    OutlinedButton(onClick = {
                        editingId = profile.id
                        username = ""
                        password = ""
                        viewModel.clearAccountLoginStatus()
                        viewModel.clearPasswordRecoveryStatus()
                        viewModel.clearAccountPasswordChangeStatus()
                        viewModel.clearAccountEmailChangeStatus()
                        onSelectProfile(profile.id)
                    }) { Text(profile.name) }
                }
                item {
                    OutlinedButton(onClick = {
                        editingId = UUID.randomUUID().toString()
                        name = "Scanner"
                        url = ""
                        username = ""
                        password = ""
                        pin = ""
                        viewModel.clearAccountLoginStatus()
                        viewModel.clearPasswordRecoveryStatus()
                        viewModel.clearAccountPasswordChangeStatus()
                        viewModel.clearAccountEmailChangeStatus()
                    }) { Text("New") }
                }
            }
        }

        item {
            Card(Modifier.padding(horizontal = 16.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Scanner account", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(name, { name = it }, label = { Text("Name") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(url, { url = it }, label = { Text("Server URL") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(
                        username,
                        { username = it },
                        label = { Text("Username / email") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        password,
                        { password = it },
                        label = { Text("Password") },
                        modifier = Modifier.fillMaxWidth(),
                        visualTransformation = PasswordVisualTransformation()
                    )

                    if (url.startsWith("http://", true)) {
                        Text("HTTP does not provide transport encryption.", style = MaterialTheme.typography.bodySmall)
                    }

                    Button(
                        onClick = {
                            viewModel.loginAndConnect(
                                ServerProfile(editingId, name, url, pin),
                                username,
                                password
                            )
                            onSelectProfile(editingId)
                        },
                        enabled = url.isNotBlank() && username.isNotBlank() && password.isNotBlank() && !loginState.working
                    ) { Text(if (loginState.working) "Signing in…" else "Sign in & connect") }

                    loginState.message?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                    loginState.error?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }

                    if (loginState.needsPasswordReset) {
                        HorizontalDivider()
                        Text(
                            "Password update required",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "Your scanner administrator requires a new password before you can connect. Use at least 8 characters with an uppercase letter, a lowercase letter, and a number.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        OutlinedTextField(
                            forcedNewPassword,
                            { forcedNewPassword = it },
                            label = { Text("New password") },
                            modifier = Modifier.fillMaxWidth(),
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true
                        )
                        AccountLoginPolicy.passwordValidationError(forcedNewPassword)?.let { error ->
                            Text(error, style = MaterialTheme.typography.bodySmall)
                        }
                        OutlinedTextField(
                            forcedConfirmPassword,
                            { forcedConfirmPassword = it },
                            label = { Text("Confirm new password") },
                            modifier = Modifier.fillMaxWidth(),
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true
                        )
                        if (forcedConfirmPassword.isNotEmpty() && forcedConfirmPassword != forcedNewPassword) {
                            Text("Passwords do not match", style = MaterialTheme.typography.bodySmall)
                        }
                        Button(
                            onClick = {
                                viewModel.forcePasswordResetAndConnect(
                                    ServerProfile(editingId, name, url, pin),
                                    username,
                                    password,
                                    forcedNewPassword
                                )
                                onSelectProfile(editingId)
                            },
                            enabled = username.isNotBlank() &&
                                password.isNotBlank() &&
                                AccountLoginPolicy.passwordValidationError(forcedNewPassword) == null &&
                                forcedNewPassword == forcedConfirmPassword &&
                                !loginState.working
                        ) {
                            Text(if (loginState.working) "Updating…" else "Update password & connect")
                        }
                    }

                    OutlinedButton(onClick = { showPasswordRecovery = !showPasswordRecovery }) {
                        Text(if (showPasswordRecovery) "Hide password recovery" else "Forgot password?")
                    }
                    if (showPasswordRecovery) {
                        Text(
                            "Request a reset code, then enter the code and a new password.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        OutlinedTextField(
                            recoveryEmail,
                            { recoveryEmail = it },
                            label = { Text("Account email") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        OutlinedButton(
                            onClick = { viewModel.requestPasswordReset(url, recoveryEmail) },
                            enabled = url.isNotBlank() && recoveryEmail.isNotBlank() && !passwordRecovery.working
                        ) {
                            Text(if (passwordRecovery.working) "Working…" else "Send reset code")
                        }
                        OutlinedTextField(
                            recoveryCode,
                            { recoveryCode = it },
                            label = { Text("Reset code") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        OutlinedTextField(
                            recoveryNewPassword,
                            { recoveryNewPassword = it },
                            label = { Text("New password") },
                            modifier = Modifier.fillMaxWidth(),
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true
                        )
                        Button(
                            onClick = {
                                viewModel.resetAccountPassword(
                                    url,
                                    recoveryEmail,
                                    recoveryCode,
                                    recoveryNewPassword
                                )
                            },
                            enabled = url.isNotBlank() &&
                                recoveryEmail.isNotBlank() &&
                                recoveryCode.isNotBlank() &&
                                recoveryNewPassword.isNotBlank() &&
                                !passwordRecovery.working
                        ) {
                            Text(if (passwordRecovery.working) "Resetting…" else "Reset password")
                        }
                        passwordRecovery.message?.takeIf(String::isNotBlank)?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall)
                        }
                        passwordRecovery.error?.takeIf(String::isNotBlank)?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall)
                        }
                    }

                    if (editing != null && editing.pin.isNotBlank()) {
                        HorizontalDivider()
                        Text(
                            "Account details",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        OutlinedButton(
                            onClick = { viewModel.refreshAccountProfile(editing) },
                            enabled = accountProfileState?.loading != true
                        ) {
                            Text(if (accountProfileState?.loading == true) "Refreshing…" else "Refresh account details")
                        }
                        accountProfileState?.error?.takeIf(String::isNotBlank)?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall)
                        }
                        accountProfileState?.account?.let { account ->
                            account.displayName.takeIf(String::isNotBlank)?.let {
                                Text(it, fontWeight = FontWeight.Medium)
                            }
                            account.email.takeIf(String::isNotBlank)?.let { Text(it) }
                            if (account.groupName.isNotBlank()) Text("Group: ${account.groupName}")
                            Text("Email verified: ${if (account.verified) "Yes" else "No"}")
                            Text(
                                "Subscription: " + account.subscriptionStatus.ifBlank { "not reported" }
                            )
                            Text("Billing required: ${if (account.billingRequired) "Yes" else "No"}")
                            if (account.isGroupAdmin) Text("Group administrator")
                            Text("Listener PIN expired: ${if (account.pinExpired) "Yes" else "No"}")
                        }

                        HorizontalDivider()
                        Text(
                            "Change account email",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "Verify your current email, then request a confirmation link for the new address.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        accountEmailChange.pendingEmail?.let { pendingEmail ->
                            Text(
                                "Confirmation link sent to $pendingEmail. Open that link, then refresh account details.",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        LaunchedEffect(accountEmailChange.pendingEmail) {
                            if (accountEmailChange.pendingEmail != null) {
                                emailChangeCode = ""
                                emailChangeNewAddress = ""
                                emailChangePassword = ""
                            }
                        }
                        if (!accountEmailChange.verified) {
                            OutlinedButton(
                                onClick = { viewModel.requestAccountEmailChangeCode(url, editing.pin) },
                                enabled = url.isNotBlank() && !accountEmailChange.working
                            ) {
                                Text(if (accountEmailChange.working) "Working…" else "Send current-email code")
                            }
                            if (accountEmailChange.codeSent || emailChangeCode.isNotBlank()) {
                                OutlinedTextField(
                                    emailChangeCode,
                                    { emailChangeCode = it },
                                    label = { Text("Current-email verification code") },
                                    modifier = Modifier.fillMaxWidth(),
                                    singleLine = true
                                )
                                Button(
                                    onClick = {
                                        viewModel.verifyAccountEmailChangeCode(url, editing.pin, emailChangeCode)
                                    },
                                    enabled = emailChangeCode.isNotBlank() && !accountEmailChange.working
                                ) {
                                    Text(if (accountEmailChange.working) "Verifying…" else "Verify current email")
                                }
                            }
                        } else {
                            Text(
                                "Current email verified. Enter the new address and your account password.",
                                style = MaterialTheme.typography.bodySmall
                            )
                            OutlinedTextField(
                                emailChangeNewAddress,
                                { emailChangeNewAddress = it },
                                label = { Text("New email address") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )
                            OutlinedTextField(
                                emailChangePassword,
                                { emailChangePassword = it },
                                label = { Text("Account password") },
                                modifier = Modifier.fillMaxWidth(),
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true
                            )
                            Button(
                                onClick = {
                                    viewModel.changeAccountEmail(
                                        url,
                                        editing.pin,
                                        emailChangeCode,
                                        emailChangeNewAddress,
                                        emailChangePassword
                                    )
                                },
                                enabled = emailChangeNewAddress.isNotBlank() &&
                                    emailChangePassword.isNotBlank() &&
                                    !accountEmailChange.working
                            ) {
                                Text(if (accountEmailChange.working) "Changing…" else "Change email")
                            }
                        }
                        accountEmailChange.message?.takeIf(String::isNotBlank)?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall)
                        }
                        accountEmailChange.error?.takeIf(String::isNotBlank)?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall)
                        }

                        HorizontalDivider()
                        Text(
                            "Change account password",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            "Send a verification code to the account email, then enter it with your new password.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        OutlinedButton(
                            onClick = { viewModel.requestAccountPasswordChangeCode(url, editing.pin) },
                            enabled = url.isNotBlank() && !accountPasswordChange.working
                        ) {
                            Text(if (accountPasswordChange.working) "Working…" else "Send verification code")
                        }
                        OutlinedTextField(
                            accountPasswordCode,
                            { accountPasswordCode = it },
                            label = { Text("Verification code") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                        OutlinedTextField(
                            accountNewPassword,
                            { accountNewPassword = it },
                            label = { Text("New account password") },
                            modifier = Modifier.fillMaxWidth(),
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true
                        )
                        Button(
                            onClick = {
                                viewModel.changeAccountPassword(
                                    url,
                                    editing.pin,
                                    accountPasswordCode,
                                    accountNewPassword
                                )
                            },
                            enabled = url.isNotBlank() &&
                                accountPasswordCode.isNotBlank() &&
                                accountNewPassword.isNotBlank() &&
                                !accountPasswordChange.working
                        ) {
                            Text(if (accountPasswordChange.working) "Updating…" else "Update account password")
                        }
                        accountPasswordChange.message?.takeIf(String::isNotBlank)?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall)
                        }
                        accountPasswordChange.error?.takeIf(String::isNotBlank)?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall)
                        }
                    }

                    Text(
                        "Your password is used only for the sign-in request. FatLine stores the returned listener PIN in Android Keystore.",
                        style = MaterialTheme.typography.bodySmall
                    )

                    HorizontalDivider()
                    Text("Advanced", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        pin,
                        { pin = it },
                        label = { Text("Listener PIN (optional)") },
                        modifier = Modifier.fillMaxWidth(),
                        visualTransformation = PasswordVisualTransformation()
                    )

                    HorizontalDivider()
                    Text("Notifications", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text("Lock-screen scanning indicator", style = MaterialTheme.typography.bodyMedium)
                    Text(lockScreenStatus, style = MaterialTheme.typography.bodySmall)
                    Text(
                        "The foreground scanner notification needs Android notification permission. " +
                            "In Android Settings also allow silent notifications on the lock screen; " +
                            "FatLine cannot override a hidden or blocked notification.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedButton(
                        onClick = {
                            lockScreenSettingsLauncher.launch(
                                ScannerService.lockScreenNotificationSettingsIntent(context)
                            )
                        }
                    ) { Text("Lock-screen notification settings") }
                    Text("Alert sound: " + alertSoundLabel, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            val setting = AlertSoundPreferences.get(context, editingId)
                            val existing = when (setting) {
                                null -> RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                                AlertSoundPreferences.SILENT -> null
                                else -> runCatching { Uri.parse(setting) }.getOrNull()
                            }
                            val picker = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                                putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, existing)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "FatLine alert sound")
                            }
                            alertSoundPicker.launch(picker)
                        }) { Text("Choose sound") }

                        OutlinedButton(onClick = {
                            AlertSoundPreferences.useSystemDefault(context, editingId)
                            alertSoundLabel = AlertSoundPreferences.displayName(context, editingId)
                        }) { Text("System default") }
                    }

                    Text(
                        "Severe weather sound: " + weatherSoundLabel,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "Uses the ZIP code on your scanner account. Warnings already active at first check appear silently.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = weatherSoundEnabled,
                            onCheckedChange = {
                                weatherSoundEnabled = it
                                AlertSoundPreferences.setWeatherSoundEnabled(context, editingId, it)
                            }
                        )
                        Text("Play sound for new Severe or Extreme weather warnings")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            val setting = AlertSoundPreferences.getWeather(context, editingId)
                            val existing = when (setting) {
                                null -> RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                                AlertSoundPreferences.SILENT -> null
                                else -> runCatching { Uri.parse(setting) }.getOrNull()
                            }
                            val picker = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                                putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, existing)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "FatLine severe weather sound")
                            }
                            weatherSoundPicker.launch(picker)
                        }) { Text("Choose weather sound") }

                        OutlinedButton(onClick = {
                            AlertSoundPreferences.setWeather(context, editingId, null)
                            weatherSoundLabel = AlertSoundPreferences.displayWeatherName(context, editingId)
                        }) { Text("System default") }
                    }

                    Text("Disconnect sound: " + disconnectSoundLabel, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            val setting = AlertSoundPreferences.getDisconnect(context, editingId)
                            val existing = when (setting) {
                                null -> RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                                AlertSoundPreferences.SILENT -> null
                                else -> runCatching { Uri.parse(setting) }.getOrNull()
                            }
                            val picker = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                                putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, existing)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "FatLine disconnect sound")
                            }
                            disconnectSoundPicker.launch(picker)
                        }) { Text("Choose") }

                        OutlinedButton(onClick = {
                            AlertSoundPreferences.useSystemDefaultDisconnect(context, editingId)
                            disconnectSoundLabel = AlertSoundPreferences.displayDisconnectName(context, editingId)
                        }) { Text("System default") }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                val saved = viewModel.saveProfile(ServerProfile(editingId, name, url, pin))
                                onSelectProfile(saved.id)
                            },
                            enabled = url.isNotBlank()
                        ) { Text("Save") }

                        OutlinedButton(
                            onClick = {
                                val profile = ServerProfile(editingId, name, url, pin)
                                viewModel.connect(profile)
                                onSelectProfile(editingId)
                            },
                            enabled = url.isNotBlank() && pin.isNotBlank()
                        ) { Text("Connect with PIN") }

                        if (editing != null) {
                            OutlinedButton(onClick = {
                                viewModel.deleteProfile(editingId)
                                AlertSoundPreferences.clear(context, editingId)
                                editingId = UUID.randomUUID().toString()
                                name = "Scanner"
                                url = ""
                                username = ""
                                password = ""
                                pin = ""
                                viewModel.clearAccountLoginStatus()
                        viewModel.clearPasswordRecoveryStatus()
                        viewModel.clearAccountPasswordChangeStatus()
                        viewModel.clearAccountEmailChangeStatus()
                            }) { Text("Delete") }
                        }
                    }
                }
            }
        }

        connectedServer?.let { server ->
            item {
                Card(Modifier.padding(horizontal = 16.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "Live feed",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        OutlinedTextField(
                            value = backlogMinutesText,
                            onValueChange = { value ->
                                if (value.isEmpty() || value.all(Char::isDigit)) {
                                    backlogMinutesText = value
                                }
                            },
                            label = { Text("Backlog (minutes)") },
                            singleLine = true,
                            enabled = !server.userSettingsSaving,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            if (server.livefeedBacklogMinutes == 0) {
                                "0 means live audio only."
                            } else {
                                "Current server setting: " + server.livefeedBacklogMinutes + " minute(s)."
                            },
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            "The server applies backlog on a fresh live-feed start. Pause, then Resume after saving to apply it to the current connection.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Button(
                            onClick = {
                                backlogMinutesText.toIntOrNull()?.let { minutes ->
                                    viewModel.setLivefeedBacklogMinutes(server.profile.id, minutes)
                                }
                            },
                            enabled = backlogMinutesText.toIntOrNull() != null &&
                                server.profile.pin.isNotBlank() &&
                                !server.userSettingsSaving
                        ) {
                            Text(if (server.userSettingsSaving) "Saving…" else "Save backlog")
                        }
                        server.userSettingsError?.takeIf { it.isNotBlank() }?.let { error ->
                            Text(error, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }

            val availableTags = server.systems
                .flatMap { it.talkgroups }
                .map { it.tag.trim() }
                .filter { it.isNotBlank() }
                .distinctBy { it.lowercase() }
                .sortedBy { it.lowercase() }

            if (availableTags.isNotEmpty()) {
                item {
                    Card(Modifier.padding(horizontal = 16.dp)) {
                        Column(
                            Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                "Tag colors",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                "Synced with ThinLine user settings.",
                                style = MaterialTheme.typography.bodySmall
                            )
                            availableTags.forEach { tag ->
                                val rgb = TagColors.rgb(tag, server.tagColors)
                                val custom = TagColors.customColor(tag, server.tagColors)
                                val customLabel = custom?.let { hex ->
                                    TagColors.choices.firstOrNull {
                                        it.hex.equals(hex, ignoreCase = true)
                                    }?.label ?: hex
                                } ?: "Default"
                                var menuExpanded by remember(
                                    server.profile.id,
                                    tag,
                                    custom
                                ) { mutableStateOf(false) }

                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        tag,
                                        color = Color(rgb.red, rgb.green, rgb.blue),
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Column {
                                        OutlinedButton(
                                            onClick = { menuExpanded = true },
                                            enabled = server.profile.pin.isNotBlank() &&
                                                !server.userSettingsSaving
                                        ) { Text(customLabel) }
                                        DropdownMenu(
                                            expanded = menuExpanded,
                                            onDismissRequest = { menuExpanded = false }
                                        ) {
                                            DropdownMenuItem(
                                                text = { Text("Default") },
                                                onClick = {
                                                    menuExpanded = false
                                                    viewModel.setTagColor(
                                                        server.profile.id,
                                                        tag,
                                                        null
                                                    )
                                                }
                                            )
                                            TagColors.choices.forEach { choice ->
                                                val choiceRgb = TagColors.rgb(
                                                    tag,
                                                    mapOf(tag.lowercase() to choice.hex)
                                                )
                                                DropdownMenuItem(
                                                    text = {
                                                        Text(
                                                            choice.label,
                                                            color = Color(
                                                                choiceRgb.red,
                                                                choiceRgb.green,
                                                                choiceRgb.blue
                                                            )
                                                        )
                                                    },
                                                    onClick = {
                                                        menuExpanded = false
                                                        viewModel.setTagColor(
                                                            server.profile.id,
                                                            tag,
                                                            choice.hex
                                                        )
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        item {
            Card(Modifier.padding(horizontal = 16.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Performance probe", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Optional local measurement: FatLine CPU, app memory, network bytes and available phone battery counters. " +
                            "Sampling runs every 10 seconds in the scanner service, even when this screen is closed. " +
                            "Manual reports remain local; automatic diagnostics upload only when GitHub authorization is configured below.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box {
                            OutlinedButton(
                                onClick = { performanceScenarioMenu = true },
                                enabled = !performanceCapture.running
                            ) { Text(performanceScenario) }
                            DropdownMenu(
                                expanded = performanceScenarioMenu,
                                onDismissRequest = { performanceScenarioMenu = false }
                            ) {
                                listOf("Idle monitoring", "Live playback", "Transcript monitoring").forEach { scenario ->
                                    DropdownMenuItem(
                                        text = { Text(scenario) },
                                        onClick = {
                                            performanceScenario = scenario
                                            performanceScenarioMenu = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { ScannerService.startPerformanceCapture(context, performanceScenario) },
                            enabled = !performanceCapture.running && scanner.servers.isNotEmpty()
                        ) { Text("Start") }
                        OutlinedButton(
                            onClick = { ScannerService.stopPerformanceCapture(context) },
                            enabled = performanceCapture.running
                        ) { Text("Stop") }
                    }
                    if (performanceCapture.running) {
                        Text(
                            "Recording: ${performanceCapture.label}. Return here to stop. " +
                                "For comparisons, record at least five minutes per scenario.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    performanceCapture.error?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall)
                    }
                    if (performanceCapture.report.isNotEmpty()) {
                        OutlinedButton(onClick = {
                            context.getSystemService(android.content.ClipboardManager::class.java)
                                .setPrimaryClip(
                                    android.content.ClipData.newPlainText(
                                        "FatLine performance report", performanceCapture.report
                                    )
                                )
                        }) { Text("Copy report") }
                        Text(performanceCapture.report, style = MaterialTheme.typography.bodySmall)
                    }
                    Text(
                        "Choose a scenario label; it does not change scanner behavior. " +
                            "Battery data measures the whole phone and cannot isolate FatLine.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    HorizontalDivider()
                    Text("Automatic GitHub diagnostics", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "When scanning is active, FatLine automatically records five-minute performance summaries. " +
                            "Upload is disabled until authorized. Once enabled, batches go to private " +
                            "ryanbytes/Scratch about once per hour. Unsent records remain on-device (up to 48 hours or 4 MiB). " +
                            "No audio, transcripts, passwords, or scanner server addresses are uploaded.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        if (githubConfigured) "GitHub upload: configured" else "GitHub upload: disabled",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = githubTokenText,
                        onValueChange = { githubTokenText = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        label = { Text("GitHub fine-grained token") }
                    )
                    Text(
                        "Use a fine-grained GitHub personal access token restricted to Scratch, " +
                            "with Contents: Read and write. Token is encrypted with Android Keystore. " +
                            "Do not place it in the public FatLine repository.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                runCatching { GitHubDiagnosticsCredentials.save(context, githubTokenText) }
                                    .onSuccess {
                                        githubTokenText = ""
                                        githubConfigured = true
                                        githubSetupError = null
                                        githubUploadStatus = GitHubDiagnosticsCredentials.status(context)
                                    }
                                    .onFailure {
                                        githubSetupError = "Unable to store GitHub authorization"
                                    }
                            },
                            enabled = githubTokenText.isNotBlank()
                        ) { Text("Authorize") }
                        OutlinedButton(
                            onClick = {
                                GitHubDiagnosticsCredentials.remove(context)
                                githubTokenText = ""
                                githubConfigured = false
                                githubUploadStatus = GitHubDiagnosticsCredentials.status(context)
                                githubSetupError = null
                            },
                            enabled = githubConfigured
                        ) { Text("Disable uploads") }
                    }
                    githubSetupError?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    Text(githubUploadStatus, style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = {
                        githubUploadStatus = GitHubDiagnosticsCredentials.status(context)
                        githubConfigured = GitHubDiagnosticsCredentials.configured(context)
                    }) { Text("Refresh upload status") }

                }
            }
        }

        item {
            Card(Modifier.padding(horizontal = 16.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("About", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("Independent ThinLine-compatible Android client.")
                    Text("No ThinLine app code, artwork, package name, or branding is included.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

internal fun archiveDateTimeIso(
    dateText: String,
    timeText: String,
    zoneId: ZoneId = ZoneId.systemDefault()
): String? {
    val date = dateText.trim()
    val time = timeText.trim()
    if (date.isBlank()) return null
    return runCatching {
        val localDate = LocalDate.parse(date)
        val localTime = if (time.isBlank()) LocalTime.MIDNIGHT else LocalTime.parse(time)
        localDate.atTime(localTime)
            .atZone(zoneId)
            .toInstant()
            .toString()
    }.getOrNull()
}

private fun transcriptDateBoundary(value: String, endOfDay: Boolean): Long? {
    val text = value.trim()
    if (text.isBlank()) return null
    return runCatching {
        val date = LocalDate.parse(text)
        val time = if (endOfDay) LocalTime.of(23, 59, 59) else LocalTime.MIDNIGHT
        date.atTime(time).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }.getOrNull()
}

private fun formatTranscriptTimestamp(timestamp: Long, time12hFormat: Boolean): String {
    val pattern = if (time12hFormat) "MMM d, yyyy h:mm a" else "MMM d, yyyy HH:mm"
    return runCatching {
        Instant.ofEpochMilli(timestamp)
            .atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern(pattern))
    }.getOrDefault(timestamp.toString())
}

@Composable
private fun ProfileStrip(
    profiles: List<ServerProfile>,
    selectedProfileId: String?,
    onSelectProfile: (String) -> Unit
) {
    if (profiles.isEmpty()) return

    LazyRow(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(profiles, key = { it.id }) { profile ->
            if (profile.id == selectedProfileId) {
                Button(onClick = { onSelectProfile(profile.id) }) { Text(profile.name) }
            } else {
                OutlinedButton(onClick = { onSelectProfile(profile.id) }) { Text(profile.name) }
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun RecentLiveCallRow(
    call: RadioCall,
    time12hFormat: Boolean,
    onPlay: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth()
            .clickable(
                onClickLabel = "Play ${call.talkgroupLabel}",
                role = Role.Button,
                onClick = onPlay
            )
            .padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                call.talkgroupLabel,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                call.systemLabel + " · TG " + call.talkgroupRef,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (call.dateTime.isNotBlank()) {
            Text(
                formatServerDateTime(call.dateTime, time12hFormat, includeDate = false),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
}

@Composable
private fun CallRow(
    call: RadioCall,
    time12hFormat: Boolean,
    onReplay: () -> Unit,
    onDownload: () -> Unit,
    onContinue: (() -> Unit)? = null
) {
    Card(Modifier.padding(horizontal = 16.dp)) {
        Column(
            Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(call.talkgroupLabel, fontWeight = FontWeight.SemiBold)
            Text(call.systemLabel + " · TG " + call.talkgroupRef, style = MaterialTheme.typography.bodySmall)
            call.sourceDisplay?.let { Text("Unit: " + it, style = MaterialTheme.typography.bodySmall) }
            if (call.dateTime.isNotBlank()) {
                Text(
                    formatServerDateTime(call.dateTime, time12hFormat),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            call.transcript?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                onContinue?.let {
                    HistoryIconAction(
                        icon = R.drawable.ic_fatline_continue,
                        label = "Continue history playback from this call",
                        onClick = it
                    )
                }
                HistoryIconAction(
                    icon = R.drawable.ic_fatline_replay,
                    label = "Replay archived call",
                    onClick = onReplay
                )
                HistoryIconAction(
                    icon = R.drawable.ic_fatline_download,
                    label = "Download archived call audio",
                    onClick = onDownload
                )
            }
        }
    }
}

@Composable
private fun AlertCard(
    alert: ScannerAlert,
    mappingEnabled: Boolean,
    time12hFormat: Boolean,
    onReplay: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val mapUri = incidentMapUri(alert, mappingEnabled)
    var confirmDelete by remember(alert.profileId, alert.stableKey) { mutableStateOf(false) }
    Card(Modifier.padding(horizontal = 16.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(alert.title, fontWeight = FontWeight.SemiBold)
            Text(alert.body)

            alert.systemLabel?.takeIf { it.isNotBlank() }?.let { system ->
                val talkgroup = alert.talkgroupLabel ?: alert.talkgroupName
                Text(
                    if (talkgroup.isNullOrBlank()) system else system + " · " + talkgroup,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            alert.matchedToneSets.takeIf { it.isNotEmpty() }?.let {
                Text("Tone: " + it.joinToString(", "), style = MaterialTheme.typography.bodySmall)
            }
            alert.keywords.takeIf { it.isNotEmpty() }?.let {
                Text("Keywords: " + it.joinToString(", "), style = MaterialTheme.typography.bodySmall)
            }
            alert.incidentNature?.takeIf { it.isNotBlank() && it != alert.body }?.let {
                Text("Incident: " + it, style = MaterialTheme.typography.bodySmall)
            }
            alert.incidentAddress?.takeIf { it.isNotBlank() }?.let {
                Text("Address: " + it, style = MaterialTheme.typography.bodySmall)
            }
            if (alert.incidentLat != null && alert.incidentLon != null) {
                Text(
                    String.format(Locale.US, "%.5f, %.5f", alert.incidentLat, alert.incidentLon),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            alert.transcript?.takeIf { it.isNotBlank() && it != alert.body }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
            alert.dateTime?.takeIf { it.isNotBlank() }?.let {
                Text(
                    formatServerDateTime(it, time12hFormat),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (onReplay != null || onDelete != null || mapUri != null) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    onReplay?.let { play ->
                        OutlinedIconButton(
                            onClick = play,
                            modifier = Modifier.semantics { contentDescription = "Play alert recording" }
                        ) {
                            Icon(painterResource(R.drawable.ic_fatline_play), contentDescription = null, modifier = Modifier.size(20.dp))
                        }
                    }
                    onDelete?.let {
                        OutlinedIconButton(
                            onClick = { confirmDelete = true },
                            modifier = Modifier.semantics { contentDescription = "Delete alert" }
                        ) {
                            Icon(painterResource(R.drawable.ic_fatline_delete), contentDescription = null, modifier = Modifier.size(20.dp))
                        }
                    }
                    mapUri?.let { uri ->
                        OutlinedButton(onClick = {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
                            if (intent.resolveActivity(context.packageManager) != null) {
                                context.startActivity(intent)
                            }
                        }) { Text("Open map") }
                    }
                }
            }
        }
    }
    if (confirmDelete && onDelete != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete alert?") },
            text = { Text("Remove this alert from FatLine on this device. The scanner server's copy is not deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDelete()
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("Cancel") }
            }
        )
    }
}

internal fun incidentMapUri(alert: ScannerAlert, mappingEnabled: Boolean = true): String? {
    if (!mappingEnabled) return null
    val lat = alert.incidentLat
    val lon = alert.incidentLon
    if (lat != null && lon != null) {
        return String.format(
            Locale.US,
            "geo:%.6f,%.6f?q=%.6f,%.6f",
            lat,
            lon,
            lat,
            lon
        )
    }

    val address = alert.incidentAddress?.trim()?.takeIf { it.isNotBlank() } ?: return null
    return "geo:0,0?q=" + URLEncoder.encode(address, "UTF-8").replace("+", "%20")
}

private fun formatFrequency(frequency: Long): String =
    if (frequency >= 1_000_000L) {
        String.format(Locale.US, "%.5f MHz", frequency / 1_000_000.0)
    } else {
        frequency.toString()
    }

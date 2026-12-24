package dev.scanrelay.app.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.media.AudioManager
import android.media.AudioDeviceInfo
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.common.util.UnstableApi
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.scanrelay.app.MainActivity
import dev.scanrelay.app.R
import dev.scanrelay.app.alerts.NwsSevereWeatherMonitor
import dev.scanrelay.app.data.ProfileStore
import dev.scanrelay.app.data.ScannerPausePolicy
import dev.scanrelay.app.data.ScannerPauseStore
import dev.scanrelay.app.model.ChannelKey
import dev.scanrelay.app.model.CallKey
import dev.scanrelay.app.model.RadioCall
import dev.scanrelay.app.model.ScannerState
import dev.scanrelay.app.net.NetworkHandoffPolicy
import dev.scanrelay.app.net.NetworkHandoffTransition
import dev.scanrelay.app.net.InternetValidationTransition
import dev.scanrelay.app.net.ScannerRepository
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class QueuedCall(val call: RadioCall, val liveFeed: Boolean)

@UnstableApi
class ScannerService : MediaLibraryService() {
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaLibrarySession
    private lateinit var weatherMonitor: NwsSevereWeatherMonitor
    private lateinit var connectivityManager: ConnectivityManager
    private lateinit var pauseStore: ScannerPauseStore
    private lateinit var playbackQueueStore: PlaybackQueueStore
    private var lastSavedPlaybackQueue: SavedPlaybackQueue? = null
    private lateinit var volumeStore: PlaybackVolumeStore
    // Output-track state belongs to the active Media3 sink; never infer audible
    // playback solely from the player's advancing media timeline.
    private var audioTrackInitialized = false
    private var audioSinkAdvancing = false
    // Store only aggregate counts, not other applications' identities or audio.
    private var lastAudioMix: AudioMixCounts? = null
    private var audioPlaybackCallbackRegistered = false
    private val audioPlaybackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: List<AudioPlaybackConfiguration>) {
            recordAudioMix(configs)
        }
    }
    private fun recordAudioMix(configs: List<AudioPlaybackConfiguration>) {
        if (!::player.isInitialized || releasingPlayer) return
        val mix = AudioMixDiagnostics.summarize(
            // Android exposes active configurations here; isActive is not a public API.
            configs.map { it.audioAttributes.usage }
        )
        if (mix == lastAudioMix) return
        lastAudioMix = mix
        PlaybackDeliveryTrace.record(
            "audio_mix_changed",
            "${mix.report()} fatline_playing=${player.isPlaying} audio_enabled=${_audioEnabled.value} " +
                audioOutputSnapshot()
        )
    }
    private var restoringQueue = true
    private var releasingPlayer = false
    // Repeated ACTION_ENQUEUE calls must not restart foreground notification
    // publication. These fields are only accessed by the service main thread.
    private var foregroundStarted = false
    private var lastPostedNotification: PlaybackNotificationText? = null
    private var lastPostedNotificationColor: Int? = null
    private var lastPostedPlayingMediaId: String? = null
    // Do not traverse thousands of channels for each unchanged call/status frame.
    private val playingTagColorCache = PlayingTagColorCache()
    // Only changed on the service main thread. Avoid reading SharedPreferences
    // whenever Media3 or scanner state emits a background update.
    private var monitoredProfileIds: Set<String> = emptySet()
    private val networkHandler = Handler(Looper.getMainLooper())
    private var currentNetworkHandle: Long? = null
    private var currentNetworkValidated: Boolean? = null
    private var restartedForValidationLoss = false
    private val pausedProfiles = mutableSetOf<String>()
    private val callByMediaId = mutableMapOf<String, RadioCall>()
    private val playedLiveCallTracker = PlayedLiveCallTracker()
    private val playbackStallPolicy = PlaybackStallPolicy()
    private val recoveryPolicy = AudioEngineRecoveryPolicy()
    private var resettingAudioEngine = false
    private val resetAfterError = Runnable {
        if (!releasingPlayer && _audioEnabled.value && player.playWhenReady &&
            player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) {
            resetAudioEngine("repeated_error")
        }
    }
    private val playbackWatchdogHandler = Handler(Looper.getMainLooper())
    private val playbackWatchdog = object : Runnable {
        override fun run() {
            if (!::player.isInitialized || releasingPlayer) return
            val stuck = playbackStallPolicy.shouldRecover(
                nowMs = SystemClock.elapsedRealtime(),
                mediaId = player.currentMediaItem?.mediaId,
                playWhenReady = _audioEnabled.value && player.playWhenReady,
                isPlaying = player.isPlaying,
                isBuffering = player.playbackState == Player.STATE_BUFFERING,
                playbackSuppressed = player.playbackSuppressionReason !=
                    Player.PLAYBACK_SUPPRESSION_REASON_NONE,
                isIdle = player.playbackState == Player.STATE_IDLE,
                isReady = player.playbackState == Player.STATE_READY,
                positionMs = player.currentPosition
            )
            if (stuck && player.currentMediaItemIndex in 0 until player.mediaItemCount) {
                // Retain the entire queue, including current position. A local file
                // stalled queue is retried once per item per cooldown window.
                recordPlaybackEvent("stall_recovery")
                val index = player.currentMediaItemIndex
                val position = player.currentPosition.coerceAtLeast(0L)
                player.stop()
                player.seekTo(index, position)
                player.prepare()
                player.play()
            }
            playbackWatchdogHandler.postDelayed(this, 5_000L)
        }
    }

    private fun recordPlaybackEvent(event: String) {
        if (!::player.isInitialized) {
            PlaybackDeliveryTrace.record(event)
            return
        }
        val musicVolume = runCatching {
            val audio = getSystemService(AudioManager::class.java)
            "${audio.getStreamVolume(AudioManager.STREAM_MUSIC)}/${audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}"
        }.getOrDefault("unavailable")
        val output = audioOutputSnapshot()
        PlaybackDeliveryTrace.record(
            event, "state=${player.playbackState} playing=${player.isPlaying}" +
                " when_ready=${player.playWhenReady} suppressed=${player.playbackSuppressionReason}" +
                " media=${player.mediaItemCount} music_volume=$musicVolume $output" +
                " mix=${lastAudioMix?.report() ?: "unavailable"}"
        )
    }

    /** Only broad device categories are stored, never Bluetooth names or hardware IDs.
     * Route is the Android-predicted output, not verified speaker sound. */
    private fun audioOutputSnapshot(): String = runCatching {
        val audio = getSystemService(AudioManager::class.java)
        val route = if (Build.VERSION.SDK_INT >= 33) {
            val attrs = android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            AudioOutputRoutePolicy.combine(
                audio.getAudioDevicesForAttributes(attrs).map { device ->
                    when (device.type) {
                        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
                        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
                        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                        AudioDeviceInfo.TYPE_BLE_HEADSET,
                        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "bluetooth"
                        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                        AudioDeviceInfo.TYPE_WIRED_HEADSET,
                        AudioDeviceInfo.TYPE_LINE_ANALOG -> "wired"
                        AudioDeviceInfo.TYPE_USB_DEVICE,
                        AudioDeviceInfo.TYPE_USB_ACCESSORY,
                        AudioDeviceInfo.TYPE_USB_HEADSET -> "usb"
                        AudioDeviceInfo.TYPE_HDMI,
                        AudioDeviceInfo.TYPE_HDMI_ARC,
                        AudioDeviceInfo.TYPE_HDMI_EARC -> "hdmi"
                        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "remote"
                        else -> "other"
                    }
                }
            )
        } else "unknown"
        _outputRoute.value = route
        AudioOutputRoutePolicy.snapshot(
            route = route,
            streamMuted = audio.isStreamMute(AudioManager.STREAM_MUSIC),
            gainPercent = _outputVolumePercent.value,
            audioTrackInitialized = audioTrackInitialized,
            audioSinkAdvancing = audioSinkAdvancing
        )
    }.getOrElse { "route=unknown stream_muted=unknown gain=${_outputVolumePercent.value} track=$audioTrackInitialized sink_advanced=$audioSinkAdvancing" }

    private fun observeLivePlaybackProgress(mediaId: String?, positionMs: Long) {
        val awaiting = playedLiveCallTracker.awaitingProgress(mediaId)
        if (playedLiveCallTracker.observedProgress(mediaId, positionMs) && awaiting) {
            LiveCallLifecycleMetrics.progressVerified()
        }
    }

    /** Previously played timeline entries should not register as pending removals. */
    private fun noteLiveItemRemoved(index: Int) {
        if (index < player.currentMediaItemIndex || player.playbackState == Player.STATE_ENDED) return
        if (PlaybackQueuePolicy.mediaKind(player.getMediaItemAt(index).mediaId) == "live") {
            LiveCallLifecycleMetrics.removed()
        }
    }
    // A short-lived check runs only until the current audio item has shown
    // real position movement; it does not poll while idle or already verified.
    private val playbackProgressHandler = Handler(Looper.getMainLooper())
    private val playbackProgressCheck = object : Runnable {
        override fun run() {
            if (!::player.isInitialized || !player.isPlaying) return
            val id = player.currentMediaItem?.mediaId
            observeLivePlaybackProgress(id, player.currentPosition)
            if (playedLiveCallTracker.awaitingProgress(id)) {
                playbackProgressHandler.postDelayed(this, 75L)
            }
        }
    }

    private fun checkPlaybackProgress() {
        playbackProgressHandler.removeCallbacks(playbackProgressCheck)
        if (!::player.isInitialized || !player.isPlaying) return
        val id = player.currentMediaItem?.mediaId
        observeLivePlaybackProgress(id, player.currentPosition)
        if (playedLiveCallTracker.awaitingProgress(id)) {
            playbackProgressHandler.postDelayed(playbackProgressCheck, 75L)
        }
    }
    // Keep recent accepted live IDs through socket reconnects. Bounded in memory.
    private val recentlyAcceptedLiveCalls = LinkedHashSet<CallKey>()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val favoriteLibraryCache = AndroidAutoFavoritesCache()
    private val idleNotificationGate = ScannerIdleNotificationGate()
    private var performanceProbe: PerformanceProbe? = null
    private var performanceJob: Job? = null
    private var automaticPerformanceJob: Job? = null
    /**
     * Independent of the manual performance probe. Starts with active scanner
     * monitoring; persists compact 5-minute summaries on private storage.
     * No network upload occurs without a user-controlled upload destination.
     */
    private fun startAutomaticPerformanceLogging() {
        if (automaticPerformanceJob != null || activeProfileIds().isEmpty()) return
        automaticPerformanceJob = serviceScope.launch {
            val context = applicationContext
            val initial = withContext(Dispatchers.Default) { PerformanceReader.read(context) }
                .copy(collections = sampledCollections())
            var current = PerformanceProbe("Automatic scanner monitoring", initial)
            var startedMs = initial.elapsedMs
            // Include process/service creation and Activity return just before sampling begins.
            var lastTimelineSequence = 0L
            while (true) {
                delay(AUTOMATIC_SAMPLE_INTERVAL_MS)
                val sample = withContext(Dispatchers.Default) { PerformanceReader.read(context) }
                    .copy(collections = sampledCollections())
                current.sample(sample)
                withContext(Dispatchers.IO) {
                    ServiceLifetimeDiagnostics.heartbeat(context)
                    ScannerRepository.reassertQuietLivefeedsIfNeeded()
                }
                if (sample.elapsedMs - startedMs >= AUTOMATIC_REPORT_INTERVAL_MS) {
                    // Omit free-text connection messages from outbound diagnostics.
                    val report = current.report(includeEventDetails = false) +
                        "\n" + PlaybackDeliveryTrace.journal.reportSince(lastTimelineSequence)
                    lastTimelineSequence = PlaybackDeliveryTrace.journal.sequence()
                    try {
                        withContext(Dispatchers.IO) {
                            val directory = File(context.filesDir, "fatline_diagnostics/pending")
                            AutomaticPerformanceLogStore.append(directory, report)
                            GitHubDiagnosticsUploader.uploadIfDue(context, directory)
                        }
                    } catch (error: Exception) {
                        // Keep sampling after an IO failure; do not expose credentials.
                        Log.w("FatLinePerformance", "Automatic diagnostics storage or upload failed")
                    }
                    current = PerformanceProbe("Automatic scanner monitoring", sample)
                    startedMs = sample.elapsedMs
                }
            }
        }
    }

    /** Called on the service main thread; collection sizes are opt-in only. */
    private fun sampledCollections(): PerformanceCollectionCounts {
        val servers = ScannerRepository.state.value.servers.values
        var history = 0
        var recentlyPlayed = 0
        var transcripts = 0
        var alerts = 0
        for (server in servers) {
            history += server.history.size
            recentlyPlayed += server.recentCalls.size
            transcripts += server.transcripts.size
            alerts += server.alerts.size
        }
        return PerformanceCollectionCounts(
            mediaItems = if (::player.isInitialized) player.mediaItemCount else 0,
            mappedCalls = callByMediaId.size,
            pendingCalls = pendingCalls.size,
            recentAcceptedIds = recentlyAcceptedLiveCalls.size,
            historyCalls = history,
            recentlyPlayedCalls = recentlyPlayed,
            transcripts = transcripts,
            alerts = alerts
        )
    }

    private fun startPerformanceProbe(label: String) {
        if (activeProfileIds().isEmpty()) {
            _performanceCapture.value = PerformanceCaptureState(error = "Connect a scanner before measuring")
            return
        }
        stopPerformanceProbe()
        val probe = PerformanceProbe(label, PerformanceReader.read(this).copy(collections = sampledCollections()))
        performanceProbe = probe
        _performanceCapture.value = PerformanceCaptureState(running = true, label = label)
        performanceJob = serviceScope.launch {
            while (true) {
                delay(10_000L)
                // Debug.getPss() and the battery sticky-broadcast query can
                // block. Read counters off the UI thread, but return to the
                // main thread to update the probe. Cancellation of a stopped
                // or restarted capture prevents late samples from leaking in.
                val reading = withContext(Dispatchers.Default) {
                    PerformanceReader.read(applicationContext)
                }
                performanceProbe?.sample(reading.copy(collections = sampledCollections()))
            }
        }
    }

    private fun stopPerformanceProbe() {
        performanceJob?.cancel()
        performanceJob = null
        val probe = performanceProbe ?: return
        performanceProbe = null
        probe.sample(PerformanceReader.read(this).copy(collections = sampledCollections()))
        _performanceCapture.value = PerformanceCaptureState(report = probe.report(), label = probe.scenario)
    }

    private val networkLossCheck = Runnable {
        val active = connectivityManager.activeNetwork
        when (NetworkHandoffPolicy.transition(currentNetworkHandle, active?.networkHandle)) {
            NetworkHandoffTransition.NETWORK_LOST -> {
                currentNetworkHandle = null
                currentNetworkValidated = null
                networkHandler.removeCallbacks(networkValidationCheck)
                restartedForValidationLoss = false
                ScannerRepository.networkUnavailable()
                updatePlaybackNotification()
            }
            NetworkHandoffTransition.NETWORK_RESTORED,
            NetworkHandoffTransition.NETWORK_SWITCHED -> active?.let(::handleNetworkAvailable)
            NetworkHandoffTransition.NO_CHANGE -> Unit
        }
    }

    // Only react to sustained validation loss. Keep retrying even on a
    // LAN-only network: failed internet validation does not mean no network.
    private val networkValidationCheck = Runnable {
        if (currentNetworkValidated == false && currentNetworkHandle != null && !restartedForValidationLoss) {
            restartedForValidationLoss = true
            Log.i("FatLineNetwork", "Default network lost internet validation")
            ScannerRepository.networkChanged("Internet validation lost")
            updateMonitoringNotification(activeProfileIds().size)
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            networkHandler.post { handleNetworkAvailable(network) }
        }

        override fun onLost(network: Network) {
            networkHandler.post {
                if (!NetworkHandoffPolicy.isCurrentLoss(network.networkHandle, currentNetworkHandle)) return@post
                // Android often announces the replacement default network immediately before
                // or after this callback. Give the handoff a short window before declaring offline.
                networkHandler.removeCallbacks(networkLossCheck)
                networkHandler.postDelayed(networkLossCheck, NETWORK_LOSS_GRACE_MS)
            }
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            networkHandler.post {
                // Ignore delayed capability events from the previous Wi-Fi/cellular network.
                if (network.networkHandle != currentNetworkHandle) return@post
                val change = NetworkHandoffPolicy.internetValidation(currentNetworkValidated, validated)
                currentNetworkValidated = validated
                when (change) {
                    InternetValidationTransition.VALIDATION_LOST -> {
                        networkHandler.removeCallbacks(networkValidationCheck)
                        networkHandler.postDelayed(networkValidationCheck, NETWORK_LOSS_GRACE_MS)
                    }
                    InternetValidationTransition.VALIDATION_RESTORED -> {
                        networkHandler.removeCallbacks(networkValidationCheck)
                        if (restartedForValidationLoss) {
                            restartedForValidationLoss = false
                            Log.i("FatLineNetwork", "Default network internet validation restored")
                            ScannerRepository.networkChanged("Internet restored")
                            updateMonitoringNotification(activeProfileIds().size)
                        }
                    }
                    InternetValidationTransition.NO_CHANGE -> Unit
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ServiceLifetimeDiagnostics.serviceCreated(this)
        PlaybackDeliveryTrace.record("service_created")
        ScannerRepository.initialize(this)
        pauseStore = ScannerPauseStore(this)
        monitoredProfileIds = activeProfileIds()
        playbackQueueStore = PlaybackQueueStore(this)
        volumeStore = PlaybackVolumeStore(this)
        _outputVolumePercent.value = volumeStore.percent()
        _audioEnabled.value = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUDIO_ENABLED, true)
        PlaybackDeliveryTrace.record("audio_enabled_loaded", "source=persisted_preference enabled=${_audioEnabled.value}")
        weatherMonitor = NwsSevereWeatherMonitor(this).also { it.start() }
        startNetworkTracking()
        createChannel()
        player = createAudioPlayer()
        // Android 13+ media controls open the activity from the MediaSession,
        // not the NotificationCompat content intent alone.
        session = MediaLibrarySession.Builder(this, player, LibraryCallback())
            .setSessionActivity(
                PendingIntent.getActivity(
                    this, 0, Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
        // Observe concurrent media without stealing focus or ducking SimpMusic/Brave.
        runCatching {
            val manager = getSystemService(AudioManager::class.java)
            manager.registerAudioPlaybackCallback(audioPlaybackCallback, Handler(Looper.getMainLooper()))
            audioPlaybackCallbackRegistered = true
            recordAudioMix(manager.activePlaybackConfigurations)
        }.onFailure { PlaybackDeliveryTrace.record("audio_mix_unavailable") }
        restoreSavedPlaybackQueue()
        playbackWatchdogHandler.postDelayed(playbackWatchdog, 5_000L)
        serviceScope.launch {
            ScannerRepository.state.collect { state ->
                refreshFavoriteLibraryChildren(state)
                // Most history/transcript/listener updates do not change the
                // idle notification's connection counts. Skip reconstructing
                // it for those events. During active playback keep the full
                // update path so tag changes, new calls and queue details
                // still reach the full-color lock-screen notification.
                if (monitoredProfileIds.isNotEmpty() &&
                    (player.isPlaying || idleNotificationGate.shouldRefresh(
                        monitoredProfileIds, pausedProfiles, state
                    ))
                ) updatePlaybackNotification()
            }
        }
    }

    private fun createAudioPlayer(): ExoPlayer {
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean
            ): AudioSink {
                // Keep the default PCM path; the tee records only scalar levels, never samples.
                val level = PcmLevelSummary { count, peak, rms ->
                    PlaybackDeliveryTrace.record("decoded_pcm_level", "samples=$count peak=$peak rms=$rms")
                }
                val tee = TeeAudioProcessor(object : TeeAudioProcessor.AudioBufferSink {
                    private var pcm16 = false
                    override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
                        level.flush()
                        pcm16 = encoding == C.ENCODING_PCM_16BIT
                    }
                    override fun handleBuffer(buffer: java.nio.ByteBuffer) {
                        if (pcm16) level.accept(buffer)
                    }
                })
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParams)
                    .setAudioProcessors(arrayOf(tee))
                    .build()
            }
        }
        val instance = ExoPlayer.Builder(this, renderers)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        return instance.apply {
            volume = PlaybackVolumePolicy.gain(_outputVolumePercent.value)
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(),
                // Do not request audio focus: mix scanner traffic with music, navigation,
                // podcasts, and other apps without pausing or ducking their volume.
                false
            )
            addAnalyticsListener(object : AnalyticsListener {
                override fun onAudioTrackInitialized(
                    eventTime: AnalyticsListener.EventTime,
                    audioTrackConfig: AudioSink.AudioTrackConfig
                ) {
                    if (!::player.isInitialized || player !== instance || resettingAudioEngine || releasingPlayer) return
                    audioTrackInitialized = true
                    audioSinkAdvancing = false
                    PlaybackDeliveryTrace.record("audio_track_initialized", audioOutputSnapshot())
                }

                override fun onAudioPositionAdvancing(
                    eventTime: AnalyticsListener.EventTime,
                    playoutStartSystemTimeMs: Long
                ) {
                    if (!::player.isInitialized || player !== instance || resettingAudioEngine || releasingPlayer) return
                    audioSinkAdvancing = true
                    recoveryPolicy.recordProgress()
                    PlaybackDeliveryTrace.record("audio_sink_advancing", audioOutputSnapshot())
                }

                override fun onAudioTrackReleased(
                    eventTime: AnalyticsListener.EventTime,
                    audioTrackConfig: AudioSink.AudioTrackConfig
                ) {
                    if (!::player.isInitialized || player !== instance || resettingAudioEngine || releasingPlayer) return
                    audioTrackInitialized = false
                    audioSinkAdvancing = false
                    PlaybackDeliveryTrace.record("audio_track_released", audioOutputSnapshot())
                }

                override fun onAudioSinkError(
                    eventTime: AnalyticsListener.EventTime,
                    audioSinkError: Exception
                ) {
                    if (!::player.isInitialized || player !== instance || resettingAudioEngine || releasingPlayer) return
                    val family = AudioOutputRoutePolicy.errorFamily(audioSinkError.javaClass.simpleName)
                    PlaybackDeliveryTrace.record("audio_sink_error", "family=$family " + audioOutputSnapshot())
                }

                override fun onAudioUnderrun(
                    eventTime: AnalyticsListener.EventTime,
                    bufferSize: Int,
                    bufferSizeMs: Long,
                    elapsedSinceLastFeedMs: Long
                ) {
                    if (!::player.isInitialized || player !== instance || resettingAudioEngine || releasingPlayer) return
                    PlaybackDeliveryTrace.record("audio_sink_underrun", audioOutputSnapshot())
                }
            })
            addListener(object : Player.Listener {
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (!::player.isInitialized || player !== instance || resettingAudioEngine || releasingPlayer) return
                    PlaybackDeliveryTrace.record(
                        "player_ready_changed",
                        "when_ready=$playWhenReady reason=$reason audio_enabled=${_audioEnabled.value}"
                    )
                    persistPlaybackQueue()
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (!::player.isInitialized || player !== instance || resettingAudioEngine || releasingPlayer) return
                    if (playbackState == Player.STATE_BUFFERING && player.mediaItemCount > 0) {
                        recordPlaybackEvent("player_buffering")
                    }
                    // The last call has no next-item transition; terminal END
                    // is its natural playback-completion signal.
                    if (playbackState == Player.STATE_ENDED) {
                        observeLivePlaybackProgress(
                            player.currentMediaItem?.mediaId, player.currentPosition
                        )
                        playedLiveCallTracker.ended()?.let {
                            LiveCallLifecycleMetrics.completed()
                            ScannerRepository.recordCompletedLiveCall(it)
                        }
                        playbackProgressHandler.removeCallbacks(playbackProgressCheck)
                    }
                    persistPlaybackQueue()
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (!::player.isInitialized || player !== instance || resettingAudioEngine || releasingPlayer) return
                    recordPlaybackEvent(if (isPlaying) "player_playing" else "player_not_playing")
                    if (isPlaying) {
                        val id = player.currentMediaItem?.mediaId
                        playedLiveCallTracker.started(
                            id, id?.let(callByMediaId::get), player.currentPosition
                        )
                    }
                    checkPlaybackProgress()
                    syncCurrentlyPlayingCall()
                    updatePlaybackNotification()
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (!::player.isInitialized || player !== instance || resettingAudioEngine || releasingPlayer) return
                    val nextId = mediaItem?.mediaId
                    val completed = playedLiveCallTracker.transitioned(
                        automatic = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO,
                        nextMediaId = nextId,
                        nextCall = nextId?.let(callByMediaId::get),
                        nextPlaying = player.isPlaying,
                        nextPositionMs = player.currentPosition
                    )
                    completed?.let {
                        LiveCallLifecycleMetrics.completed()
                        ScannerRepository.recordCompletedLiveCall(it)
                    }
                    checkPlaybackProgress()
                    syncCurrentlyPlayingCall()
                    updatePlaybackNotification()
                }

                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo,
                    newPosition: Player.PositionInfo,
                    reason: Int
                ) {
                    if (!::player.isInitialized || player !== instance || resettingAudioEngine || releasingPlayer) return
                    // On a gapless automatic transition, the old item may have
                    // ended between progress checks. Use its final Media3 position.
                    if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                        observeLivePlaybackProgress(
                            oldPosition.mediaItem?.mediaId, oldPosition.positionMs
                        )
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (!::player.isInitialized || player !== instance || resettingAudioEngine || releasingPlayer) return
                    recordPlaybackEvent("player_error")
                    PlaybackDeliveryTrace.record("player_error_code", "code=${error.errorCode}")
                    if (recoveryPolicy.recordError(SystemClock.elapsedRealtime(),
                            _audioEnabled.value && player.playWhenReady)) {
                        // Post, never swap a session player inside a listener callback.
                        playbackWatchdogHandler.removeCallbacks(resetAfterError)
                        playbackWatchdogHandler.postDelayed(resetAfterError, 250L)
                    }
                    if (PlaybackQueuePolicy.mediaKind(player.currentMediaItem?.mediaId.orEmpty()) == "live") {
                        LiveCallLifecycleMetrics.playerError()
                    }
                }

                override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                    if (!::player.isInitialized || player !== instance || resettingAudioEngine || releasingPlayer) return
                    syncCurrentlyPlayingCall()
                    updatePlaybackNotification()
                }
            })
        }
    }

    /** Recreate Media3 and its AudioTrack without disconnecting scanners or dropping queued calls. */
    private fun resetAudioEngine(reason: String) {
        if (releasingPlayer || resettingAudioEngine) return
        val old = player
        val ended = old.playbackState == Player.STATE_ENDED
        val items = if (ended) emptyList() else (0 until old.mediaItemCount).map(old::getMediaItemAt)
        val index = old.currentMediaItemIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        val position = old.currentPosition.coerceAtLeast(0L)
        val shouldPlay = _audioEnabled.value && old.playWhenReady
        resettingAudioEngine = true
        playbackWatchdogHandler.removeCallbacks(resetAfterError)
        playbackProgressHandler.removeCallbacks(playbackProgressCheck)
        val replacement = try {
            createAudioPlayer()
        } catch (error: Exception) {
            resettingAudioEngine = false
            recordPlaybackEvent("audio_engine_reset_failed")
            return
        }
        // Session and app state use the same player on the main looper. Old callbacks
        // are ignored by identity; keep the existing queue mapping and live tracker.
        try {
            session.setPlayer(replacement)
        } catch (error: Exception) {
            replacement.release()
            resettingAudioEngine = false
            recordPlaybackEvent("audio_engine_reset_failed")
            return
        }
        player = replacement
        old.release()
        audioTrackInitialized = false
        audioSinkAdvancing = false
        recoveryPolicy.recordReset(SystemClock.elapsedRealtime())
        resettingAudioEngine = false
        if (items.isNotEmpty()) {
            player.setMediaItems(items, index, position)
            if (shouldPlay) {
                player.prepare()
                player.play()
            }
        }
        syncCurrentlyPlayingCall()
        updatePlaybackNotification()
        PlaybackDeliveryTrace.record("audio_engine_reset", "reason=$reason queued=${items.size} resume=$shouldPlay")
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession = session

    /**
     * Media3's default notification manager can retract the foreground media
     * notification when its player is idle. That's the normal case for a live
     * scanner between calls. Own the notification throughout monitoring:
     * the scanner service, not the Media3 player, controls its lifecycle.
     *
     * Do not delegate to super (which uses the player-state-driven default)
     * and do not synthesize playback just to keep a card on the lock screen.
     */
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        if (foregroundStarted && ::player.isInitialized) updatePlaybackNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundStarted) {
            val initialText = if (::player.isInitialized) currentPlaybackNotification()
                else PlaybackNotificationText("FatLine", "Scanner service active")
            val queued = if (::player.isInitialized) PlaybackQueuePolicy.queuedCount(
                player.mediaItemCount, player.currentMediaItemIndex
            ) else 0
            val subtitle = if (queued > 0) "${initialText.subtitle} · $queued queued" else initialText.subtitle
            val initialColor = currentPlayingTagColor()
            startForeground(NOTIFICATION_ID, notification(initialText.title, subtitle, initialColor))
            foregroundStarted = true
            lastPostedNotification = PlaybackNotificationText(initialText.title, subtitle)
            lastPostedNotificationColor = initialColor
            lastPostedPlayingMediaId = currentPlayingMediaId()
        }
        if (intent?.action == ACTION_RESUME_CONNECTIONS) recordPlaybackEvent("service_resume")
        when (intent?.action) {
            ACTION_CONNECT -> intent.getStringExtra(EXTRA_PROFILE_ID)?.let(::connectProfile)
            ACTION_RESUME_CONNECTIONS -> restoreConnections()
            ACTION_DISCONNECT -> intent.getStringExtra(EXTRA_PROFILE_ID)?.let(::disconnectProfile)
            ACTION_DISCONNECT_ALL -> disconnectAll()
            ACTION_ENQUEUE -> addMediaFromIntent(intent)
            ACTION_START_PERFORMANCE_CAPTURE -> startPerformanceProbe(
                intent.getStringExtra(EXTRA_PERFORMANCE_SCENARIO).orEmpty().ifBlank { "General" }
            )
            ACTION_STOP_PERFORMANCE_CAPTURE -> stopPerformanceProbe()
            ACTION_SET_OUTPUT_VOLUME -> setOutputVolumeInternal(
                intent.getIntExtra(EXTRA_VOLUME_PERCENT, PlaybackVolumePolicy.DEFAULT_PERCENT)
            )
            ACTION_SET_PROFILE_PAUSED -> intent.getStringExtra(EXTRA_PROFILE_ID)?.let { profileId ->
                setProfilePausedInternal(profileId, intent.getBooleanExtra(EXTRA_PAUSED, false))
            }
            ACTION_FILTER_PROFILE_MEDIA -> intent.getStringExtra(EXTRA_PROFILE_ID)?.let(::filterProfileMedia)
            ACTION_SET_AUDIO_ENABLED -> {
                val enabled = intent.getBooleanExtra(EXTRA_AUDIO_ENABLED, true)
                val fromScannerCard = intent.getStringExtra(EXTRA_AUDIO_ORIGIN) == AUDIO_ORIGIN_SCANNER_CARD
                val origin = if (fromScannerCard) AUDIO_ORIGIN_SCANNER_CARD else AUDIO_ORIGIN_SERVICE_INTENT
                val confirmedStop = intent.getBooleanExtra(EXTRA_AUDIO_STOP_CONFIRMED, false)
                if (ScannerAudioStopPolicy.permit(enabled, confirmedStop, fromScannerCard)) {
                    setAudioEnabledInternal(enabled, origin)
                } else {
                    // A stray tap, older single-tap client, or misrouted command
                    // must never persist a disabled scanner or drop live calls.
                    PlaybackDeliveryTrace.record("audio_stop_rejected", "source=$origin")
                }
            }
            ACTION_RESET_AUDIO_ENGINE -> resetAudioEngine("manual")
            ACTION_SKIP -> {
                skipInternal()
                stopIfIdle()
            }
            ACTION_STOP_AUDIO -> {
                stopAudioInternal()
                stopIfIdle()
            }
            ACTION_CLEAR_QUEUE -> {
                clearQueueInternal()
                stopIfIdle()
            }
            ACTION_REMOVE_PROFILE -> {
                intent.getStringExtra(EXTRA_PROFILE_ID)?.let { profileId ->
                    removeProfileMedia(profileId)
                    recentlyAcceptedLiveCalls.removeAll { it.profileId == profileId }
                }
                stopIfIdle()
            }
            null -> {
                recordPlaybackEvent("sticky_restart")
                restoreConnections()
            }
        }
        startAutomaticPerformanceLogging()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val activeCount = activeProfileIds().size
        val connectedCount = ScannerRepository.state.value.servers.size
        ServiceLifetimeDiagnostics.taskRemoved(
            this, activeCount, connectedCount, foregroundStarted, _audioEnabled.value
        )
        // A scanner must keep monitoring after its task is swiped away, even
        // when no audio item is currently playing or audio is disabled.
        if (ScannerMonitoringPolicy.keepOnTaskRemoved(activeCount, connectedCount)) {
            if (!foregroundStarted) {
                runCatching {
                    val display = currentPlaybackNotification()
                    startForeground(
                        NOTIFICATION_ID,
                        notification(display.title, display.subtitle, currentPlayingTagColor())
                    )
                    foregroundStarted = true
                    lastPostedNotification = null
                    lastPostedNotificationColor = null
                    lastPostedPlayingMediaId = null
                    updatePlaybackNotification()
                }.onFailure {
                    PlaybackDeliveryTrace.record("foreground_restore_failed")
                    Log.w("FatLineService", "Cannot reassert foreground monitoring on task removal")
                }
            }
            PlaybackDeliveryTrace.record(
                "task_removed_monitoring_continued",
                "active_profiles=$activeCount connected=$connectedCount foreground=$foregroundStarted"
            )
            return
        }
        PlaybackDeliveryTrace.record(
            "task_removed_default_stop",
            "active_profiles=$activeCount connected=$connectedCount foreground=$foregroundStarted"
        )
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        ServiceLifetimeDiagnostics.serviceDestroyed(
            this, activeProfileIds().size, ScannerRepository.state.value.servers.size,
            foregroundStarted
        )
        recordPlaybackEvent("service_destroyed")
        if (audioPlaybackCallbackRegistered) {
            runCatching {
                getSystemService(AudioManager::class.java)
                    .unregisterAudioPlaybackCallback(audioPlaybackCallback)
            }
            audioPlaybackCallbackRegistered = false
        }
        playbackWatchdogHandler.removeCallbacks(playbackWatchdog)
        playbackWatchdogHandler.removeCallbacks(resetAfterError)
        automaticPerformanceJob?.cancel()
        automaticPerformanceJob = null
        stopPerformanceProbe()
        playbackProgressHandler.removeCallbacks(playbackProgressCheck)
        playedLiveCallTracker.cancel()
        persistPlaybackQueue()
        releasingPlayer = true
        serviceScope.cancel()
        weatherMonitor.stop()
        stopNetworkTracking()
        session.release()
        player.release()
        _currentlyPlayingCall.value = null
        _queuedCallCount.value = 0
        _queuedCalls.value = emptyList()
        withRepositoryServiceCallbacksSuppressed { ScannerRepository.disconnectAll() }
        super.onDestroy()
    }

    private fun startNetworkTracking() {
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        // Observe the first onAvailable even when Android already had a default
        // network before service creation. The repository may still be marked offline.
        currentNetworkHandle = null
        currentNetworkValidated = null
        if (connectivityManager.activeNetwork == null) ScannerRepository.networkUnavailable()
        runCatching { connectivityManager.registerDefaultNetworkCallback(networkCallback) }
            .onFailure { error ->
                Log.e("FatLineNetwork", "Failed to register default-network callback", error)
                connectivityManager.activeNetwork?.let(::handleNetworkAvailable)
            }
    }

    private fun stopNetworkTracking() {
        networkHandler.removeCallbacks(networkLossCheck)
        networkHandler.removeCallbacks(networkValidationCheck)
        if (::connectivityManager.isInitialized) {
            runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
        }
    }

    private fun handleNetworkAvailable(network: Network) {
        networkHandler.removeCallbacks(networkLossCheck)
        val newHandle = network.networkHandle
        val transition = NetworkHandoffPolicy.transition(currentNetworkHandle, newHandle)
        currentNetworkHandle = newHandle
        if (transition != NetworkHandoffTransition.NO_CHANGE) {
            networkHandler.removeCallbacks(networkValidationCheck)
            currentNetworkValidated = null
            restartedForValidationLoss = false
            Log.i("FatLineNetwork", "Default network: $transition")
        }
        when (transition) {
            NetworkHandoffTransition.NETWORK_RESTORED -> {
                ScannerRepository.networkChanged("Network restored")
                updateMonitoringNotification(activeProfileIds().size)
            }
            NetworkHandoffTransition.NETWORK_SWITCHED -> {
                ScannerRepository.networkChanged("Network switched")
                updateMonitoringNotification(activeProfileIds().size)
            }
            NetworkHandoffTransition.NO_CHANGE,
            NetworkHandoffTransition.NETWORK_LOST -> Unit
        }
    }

    private fun connectProfile(profileId: String) {
        val profile = ProfileStore(this).load().firstOrNull { it.id == profileId }
        if (profile == null) {
            val active = activeProfileIds().apply { remove(profileId) }
            persistActiveProfiles(active)
            if (active.isEmpty()) stopIfIdle() else updateMonitoringNotification(active.size)
            return
        }

        val active = activeProfileIds().apply { add(profileId) }
        persistActiveProfiles(active)
        if (pauseStore.isPaused(profileId)) pausedProfiles += profileId
        else pausedProfiles -= profileId
        ScannerRepository.connect(profile)
        updateMonitoringNotification(active.size)
    }

    private fun disconnectProfile(profileId: String) {
        pausedProfiles -= profileId
        recentlyAcceptedLiveCalls.removeAll { it.profileId == profileId }
        val active = activeProfileIds().apply { remove(profileId) }
        persistActiveProfiles(active)
        withRepositoryServiceCallbacksSuppressed { ScannerRepository.disconnect(profileId) }
        removeProfileMedia(profileId)
        if (active.isEmpty()) {
            stopAudioInternal()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else updateMonitoringNotification(active.size)
    }

    private fun disconnectAll() {
        pausedProfiles.clear()
        recentlyAcceptedLiveCalls.clear()
        persistActiveProfiles(emptySet())
        withRepositoryServiceCallbacksSuppressed { ScannerRepository.disconnectAll() }
        stopAudioInternal()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun restoreConnections() {
        val savedIds = activeProfileIds()
        val profiles = ProfileStore(this).load().associateBy { it.id }
        val validIds = SessionRestorePolicy.valid(savedIds, profiles.keys)
        if (validIds != savedIds) persistActiveProfiles(validIds)
        pausedProfiles.clear()
        pausedProfiles.addAll(validIds.filter(pauseStore::isPaused))

        if (validIds.isEmpty()) {
            stopAudioInternal()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        // Opening the Activity also sends RESUME when a foreground service is already
        // alive. Never reconnect an established session or disrupt its audio and alerts.
        SessionRestorePolicy.missing(validIds, ScannerRepository.state.value.servers.keys)
            .mapNotNull(profiles::get).forEach(ScannerRepository::connect)
        updateMonitoringNotification(validIds.size)
    }

    private fun activeProfileIds(): MutableSet<String> =
        getSharedPreferences(PREFS, MODE_PRIVATE)
            .getStringSet(KEY_ACTIVE_PROFILES, emptySet())
            .orEmpty()
            .toMutableSet()

    private fun persistActiveProfiles(active: Set<String>) {
        monitoredProfileIds = active.toSet()
        val editor = getSharedPreferences(PREFS, MODE_PRIVATE).edit()
        if (active.isEmpty()) editor.remove(KEY_ACTIVE_PROFILES)
        else editor.putStringSet(KEY_ACTIVE_PROFILES, active.toSet())
        editor.apply()
    }

    private fun updateMonitoringNotification(count: Int) {
        if (count > 0) updatePlaybackNotification()
    }

    private fun stopIfIdle() {
        if (activeProfileIds().isNotEmpty() || player.mediaItemCount > 0) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        foregroundStarted = false
        lastPostedNotification = null
        lastPostedNotificationColor = null
        lastPostedPlayingMediaId = null
        stopSelf()
    }


    /**
     * Android Auto can bind directly to the media service without launching our
     * Activity. Restore *previously active* scanners when the car browses, but
     * never start a previously disconnected profile merely because Auto opened.
     */
    private fun restorePreviouslyActiveForAuto() {
        val saved = activeProfileIds()
        if (saved.isNotEmpty() &&
            AndroidAutoLibraryPolicy.hasMissingConnections(saved, ScannerRepository.state.value.servers.keys)
        ) {
            // A MediaLibraryService created only by binding can be destroyed the
            // moment Android Auto unbinds. Request a started foreground service
            // so the existing scanner sockets survive the silent intervals.
            if (!startForegroundResumeForAuto()) restoreConnections()
        }
    }

    private fun startForegroundResumeForAuto(): Boolean =
        runCatching {
            ContextCompat.startForegroundService(
                this,
                Intent(this, ScannerService::class.java).setAction(ACTION_RESUME_CONNECTIONS)
            )
            true
        }.getOrElse {
            // A system/background-start policy may deny an Android Auto bind
            // that wasn't initiated by a car UI interaction. Keep the binding
            // usable and record a sanitized failure without claiming recovery.
            PlaybackDeliveryTrace.record("foreground_restore_failed")
            false
        }

    /**
     * Profile and channel browser entries mean "monitor live calls", not an
     * audio file. A car selection explicitly authorizes connecting/resuming.
     */
    private fun selectAndroidAutoTarget(target: AndroidAutoTarget) {
        val configured = ProfileStore(this).load().any { it.id == target.profileId }
        if (!configured) return
        // Car selection is a user-initiated playback action. Ensure this
        // bound-only Media3 service becomes a started service, so Android
        // can retain it between intermittent radio transmissions.
        if (!foregroundStarted) startForegroundResumeForAuto()
        if (target.profileId !in ScannerRepository.state.value.servers) {
            connectProfile(target.profileId)
        } else if (target.profileId !in activeProfileIds()) {
            persistActiveProfiles(activeProfileIds().apply { add(target.profileId) })
        }
        if (pauseStore.isPaused(target.profileId)) {
            pauseStore.setPaused(target.profileId, false)
            pausedProfiles.remove(target.profileId)
            ScannerRepository.setPaused(target.profileId, false)
        }
        target.channel?.let { ScannerRepository.setHold(target.profileId, it) }
        if (!_audioEnabled.value) setAudioEnabledInternal(true, "android_auto_selection")
        // A real audio recording may already be queued. Do not create a fake
        // silent track while waiting for the next scanner transmission.
        if (player.mediaItemCount > 0 && !player.playWhenReady) player.play()
        updatePlaybackNotification()
    }

    private fun autoPlayableQueue(): MediaSession.MediaItemsWithStartPosition {
        if (player.mediaItemCount == 0 || player.playbackState == Player.STATE_ENDED) {
            return MediaSession.MediaItemsWithStartPosition(
                emptyList(), C.INDEX_UNSET, C.TIME_UNSET
            )
        }
        val items = (0 until player.mediaItemCount).map(player::getMediaItemAt)
        val index = player.currentMediaItemIndex
            .takeIf { it in items.indices } ?: 0
        return MediaSession.MediaItemsWithStartPosition(
            items, index, player.currentPosition.coerceAtLeast(0L)
        )
    }

    private fun refreshFavoriteLibraryChildren(state: ScannerState) {
        // The main-thread cache itself decides which favorite configuration
        // changed. Most live call/queue/status updates require no allocations.
        favoriteLibraryCache.forEachChanged(state) { profileId, count ->
            session.notifyChildrenChanged("profile:$profileId", count, null)
        }
    }

    private inline fun withRepositoryServiceCallbacksSuppressed(block: () -> Unit) {
        suppressRepositoryServiceCallbacks = true
        try {
            block()
        } finally {
            suppressRepositoryServiceCallbacks = false
        }
    }

    private fun mediaItemFor(call: RadioCall, mediaId: String): MediaItem =
        MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(requireNotNull(call.audioPath).toUri())
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(call.talkgroupLabel)
                    .setArtist("${call.serverName} · ${call.systemLabel}")
                    .setIsBrowsable(false)
                    .setIsPlayable(true)
                    .build()
            )
            .build()

    private fun restoreSavedPlaybackQueue() {
        val snapshot = playbackQueueStore.load()
        lastSavedPlaybackQueue = snapshot
        if (snapshot == null) {
            restoringQueue = false
            return
        }

        // Retain audio only for scanners that are still configured and connected
        // by the user; never resurrect a disconnected/deleted profile.
        val active = activeProfileIds()
        val configured = ProfileStore(this).load().mapTo(mutableSetOf()) { it.id }
        val recovered = snapshot.calls.filter { entry ->
            entry.call.profileId in active &&
                entry.call.profileId in configured &&
                !(entry.liveFeed && pauseStore.isPaused(entry.call.profileId)) &&
                entry.call.audioPath?.let { File(it).isFile } == true
        }
        if (recovered.isEmpty()) {
            saveQueueSnapshot(null)
            restoringQueue = false
            return
        }

        recovered.forEach { entry ->
            callByMediaId[entry.mediaId] = entry.call
            if (entry.liveFeed) {
                PlaybackQueuePolicy.liveCallKey(entry.mediaId)?.let(::rememberLiveCall)
            }
        }
        player.setMediaItems(recovered.map { mediaItemFor(it.call, it.mediaId) })
        if (snapshot.calls.first().mediaId == recovered.first().mediaId && snapshot.positionMs > 0L) {
            player.seekTo(0, snapshot.positionMs)
        }
        player.prepare()
        if (snapshot.playWhenReady && _audioEnabled.value) player.play()
        restoringQueue = false
        syncCurrentlyPlayingCall()
    }

    private fun saveQueueSnapshot(snapshot: SavedPlaybackQueue?) {
        // Never debounce a changed queue, playback intent or recovery position.
        // Only repeated, byte-equivalent logical snapshots can skip disk writes.
        if (!PlaybackQueueJournalPolicy.shouldWrite(lastSavedPlaybackQueue, snapshot)) return
        playbackQueueStore.save(snapshot)
        lastSavedPlaybackQueue = snapshot
    }

    private fun persistPlaybackQueue() {
        if (restoringQueue || releasingPlayer || !::playbackQueueStore.isInitialized) return
        if (player.playbackState == Player.STATE_ENDED) {
            saveQueueSnapshot(null)
            return
        }
        val start = PlaybackQueuePolicy.recoveryStartIndex(
            player.mediaItemCount, player.currentMediaItemIndex
        )
        val entries = (start until player.mediaItemCount).mapNotNull { index ->
            val mediaId = player.getMediaItemAt(index).mediaId
            callByMediaId[mediaId]?.takeIf { !it.audioPath.isNullOrBlank() }?.let { call ->
                SavedPlaybackCall(
                    mediaId = mediaId,
                    call = call,
                    liveFeed = PlaybackQueuePolicy.mediaKind(mediaId) == "live"
                )
            }
        }
        saveQueueSnapshot(
            if (entries.isEmpty()) null else SavedPlaybackQueue(
                calls = entries,
                positionMs = player.currentPosition.coerceAtLeast(0L),
                playWhenReady = player.playWhenReady
            )
        )
    }

    private fun rememberLiveCall(key: CallKey) {
        // The same call may be resent during reconnect backlog; don't let repeats
        // fill the bounded queue and evict other waiting calls.
        recentlyAcceptedLiveCalls.remove(key)
        recentlyAcceptedLiveCalls.add(key)
        while (recentlyAcceptedLiveCalls.size > PlaybackQueuePolicy.RECENT_LIVE_ID_LIMIT) {
            val iterator = recentlyAcceptedLiveCalls.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
    }

    private fun addMediaFromIntent(intent: Intent) {
        val path = intent.getStringExtra(EXTRA_AUDIO_PATH) ?: return
        val token = intent.getStringExtra(EXTRA_CALL_TOKEN).orEmpty()
        val profileId = intent.getStringExtra(EXTRA_PROFILE_ID).orEmpty()
        val liveFeed = intent.getBooleanExtra(EXTRA_LIVE_FEED, true)
        if (liveFeed && !_audioEnabled.value) {
            LiveCallLifecycleMetrics.suppressed()
            // Keep live scanner and transcript monitoring connected, but never
            // accumulate an unheard backlog during intentional audio Stop.
            pendingCalls.remove(token)
            return
        }
        if (ScannerPausePolicy.suppressIncomingAudio(
                liveFeed = liveFeed,
                paused = profileId in pausedProfiles || pauseStore.isPaused(profileId)
            )) {
            pendingCalls.remove(token)
            if (liveFeed) LiveCallLifecycleMetrics.suppressed()
            return
        }
        val callId = intent.getLongExtra(EXTRA_CALL_ID, 0L)
        if (liveFeed && !PlaybackQueuePolicy.shouldEnqueueLiveCall(
                profileId = profileId,
                callId = callId,
                recentlyAccepted = recentlyAcceptedLiveCalls,
                mediaCount = player.mediaItemCount,
                mediaIdAt = { index -> player.getMediaItemAt(index).mediaId }
            )) {
            pendingCalls.remove(token)
            LiveCallLifecycleMetrics.duplicate()
            return
        }
        val systemRef = intent.getLongExtra(EXTRA_SYSTEM_REF, 0L)
        val talkgroupRef = intent.getLongExtra(EXTRA_TALKGROUP_REF, 0L)
        val playImmediately = intent.getBooleanExtra(EXTRA_PLAY_IMMEDIATELY, false)
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Radio traffic" }
        val subtitle = intent.getStringExtra(EXTRA_SUBTITLE).orEmpty()
        val call = pendingCalls.remove(token) ?: RadioCall(
            profileId = profileId,
            serverName = subtitle.substringBefore(" · ").ifBlank { "Scanner" },
            id = callId,
            systemRef = systemRef,
            talkgroupRef = talkgroupRef,
            systemLabel = subtitle.substringAfter(" · ", "System $systemRef"),
            talkgroupLabel = title,
            dateTime = "",
            audioPath = path
        )
        // An explicit replay selection is also an intentional request to hear audio.
        if (!liveFeed && !_audioEnabled.value) setAudioEnabledInternal(true)
        val mediaKind = if (liveFeed) "live" else "replay"
        val item = mediaItemFor(call, "call:$profileId:$mediaKind:$callId:$systemRef:$talkgroupRef:$token")

        if (player.playbackState == Player.STATE_ENDED) player.clearMediaItems()
        trimQueueForIncomingCall(liveFeed)
        if (playImmediately) {
            val position = PlaybackQueuePolicy.immediateInsertIndex(
                player.mediaItemCount, player.currentMediaItemIndex
            )
            player.addMediaItem(position, item)
            player.seekTo(position, 0L)
        } else {
            player.addMediaItem(item)
        }
        callByMediaId[item.mediaId] = call
        if (liveFeed) LiveCallLifecycleMetrics.enqueued()
        if (liveFeed && callId > 0L) rememberLiveCall(CallKey(profileId, callId))
        syncCurrentlyPlayingCall()
        resumeQueuedPlayback()
    }

    private fun filterProfileMedia(profileId: String) {
        for (index in player.mediaItemCount - 1 downTo 0) {
            val mediaId = player.getMediaItemAt(index).mediaId
            val channel = PlaybackQueuePolicy.liveChannelForProfile(mediaId, profileId) ?: continue
            if (!ScannerRepository.isChannelSubscribed(profileId, channel.systemRef, channel.talkgroupRef)) {
                playedLiveCallTracker.cancelIf(mediaId)
                noteLiveItemRemoved(index)
                player.removeMediaItem(index)
            }
        }
    }
    private fun setAudioEnabledInternal(enabled: Boolean) =
        setAudioEnabledInternal(enabled, AUDIO_ORIGIN_EXPLICIT_REPLAY)

    private fun setAudioEnabledInternal(enabled: Boolean, origin: String) {
        val previous = _audioEnabled.value
        _audioEnabled.value = enabled
        PlaybackDeliveryTrace.record(
            "audio_enabled_changed",
            "source=$origin before=$previous after=${_audioEnabled.value} changed=${previous != enabled}"
        )
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_AUDIO_ENABLED, enabled).apply()
        if (enabled) {
            resumeQueuedPlayback()
        } else {
            player.pause()
        }
        syncCurrentlyPlayingCall()
        updatePlaybackNotification()
    }

    /** Play on an idle Media3 timeline requires prepare(), not just play(). */
    private fun resumeQueuedPlayback() {
        if (!_audioEnabled.value || player.mediaItemCount == 0 ||
            player.playbackState == Player.STATE_ENDED) return
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        if (!player.playWhenReady) player.play()
    }

    private fun setOutputVolumeInternal(percent: Int) {
        val normalized = PlaybackVolumePolicy.clamp(percent)
        volumeStore.save(normalized)
        _outputVolumePercent.value = normalized
        player.volume = PlaybackVolumePolicy.gain(normalized)
    }

    private fun setProfilePausedInternal(profileId: String, paused: Boolean) {
        if (paused) {
            pausedProfiles += profileId
            // Pause suppresses live scanning, not recordings the user explicitly
            // chose to play. Preserve replays and traffic from other scanners.
            removeLiveProfileMedia(profileId)
        } else {
            pausedProfiles -= profileId
        }
    }

    private fun syncCurrentlyPlayingCall() {
        // Only one walk of Media3's timeline. Avoid constructing temporary
        // media-ID and queued-sublist arrays on each player callback.
        val projection = PlaybackQueueProjectionPolicy.project(
            mediaCount = player.mediaItemCount,
            currentIndex = player.currentMediaItemIndex,
            isPlaying = player.isPlaying,
            mediaIdAt = { index -> player.getMediaItemAt(index).mediaId },
            callsByMediaId = callByMediaId
        )
        callByMediaId.keys.retainAll(projection.activeMediaIds)
        _currentlyPlayingCall.value = projection.playingCall
        _queuedCalls.value = projection.queuedCalls
        persistPlaybackQueue()
    }

    private fun trimQueueForIncomingCall(liveFeed: Boolean) {
        val removeIndex = PlaybackQueuePolicy.removalIndex(
            mediaCount = player.mediaItemCount,
            currentIndex = player.currentMediaItemIndex,
            incomingLiveFeed = liveFeed,
            mediaIdAt = { index -> player.getMediaItemAt(index).mediaId }
        )
        if (removeIndex >= 0) {
            noteLiveItemRemoved(removeIndex)
            player.removeMediaItem(removeIndex)
        }
    }

    private fun skipInternal() {
        if (player.mediaItemCount <= 0) return
        val index = player.currentMediaItemIndex.takeIf { it in 0 until player.mediaItemCount } ?: 0
        playedLiveCallTracker.cancelIf(player.getMediaItemAt(index).mediaId)
        noteLiveItemRemoved(index)
        player.removeMediaItem(index)
        resumeQueuedPlayback()
    }

    private fun clearQueueInternal() {
        val firstQueuedIndex = PlaybackQueuePolicy.firstQueuedIndex(
            mediaCount = player.mediaItemCount,
            currentIndex = player.currentMediaItemIndex
        )
        for (index in player.mediaItemCount - 1 downTo firstQueuedIndex) {
            noteLiveItemRemoved(index)
            player.removeMediaItem(index)
        }
    }

    private fun stopAudioInternal() {
        playbackProgressHandler.removeCallbacks(playbackProgressCheck)
        playedLiveCallTracker.cancel()
        for (index in 0 until player.mediaItemCount) noteLiveItemRemoved(index)
        player.stop()
        player.clearMediaItems()
        callByMediaId.clear()
        _currentlyPlayingCall.value = null
    }

    private fun removeLiveProfileMedia(profileId: String) {
        for (index in player.mediaItemCount - 1 downTo 0) {
            val mediaId = player.getMediaItemAt(index).mediaId
            if (PlaybackQueuePolicy.isLiveCallForProfile(mediaId, profileId)) {
                playedLiveCallTracker.cancelIf(mediaId)
                noteLiveItemRemoved(index)
                player.removeMediaItem(index)
            }
        }
    }

    private fun removeProfileMedia(profileId: String) {
        for (index in player.mediaItemCount - 1 downTo 0) {
            if (player.getMediaItemAt(index).mediaId.startsWith("call:$profileId:")) {
                playedLiveCallTracker.cancelIf(player.getMediaItemAt(index).mediaId)
                noteLiveItemRemoved(index)
                player.removeMediaItem(index)
            }
        }
    }

    private fun createChannel() {
        // Low-importance service notifications can collapse to a tiny icon on
        // Pixel's lock screen. A new, soundless DEFAULT channel requests a
        // visible card without pinging or vibrating on every call.
        val channel = NotificationChannel(CHANNEL_ID, "Scanner playback", NotificationManager.IMPORTANCE_DEFAULT)
        channel.setSound(null, null)
        channel.enableVibration(false)
        channel.enableLights(false)
        // Background playback is ongoing, not an unread alert: it must not
        // produce a permanent home-screen launcher notification dot.
        channel.setShowBadge(false)
        // The user can still override lock-screen privacy in Android Settings.
        channel.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun notification(title: String, text: String, tagColor: Int? = null): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, ScannerService::class.java).setAction(ACTION_DISCONNECT_ALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val skip = PendingIntent.getService(
            this,
            2,
            Intent(this, ScannerService::class.java).setAction(ACTION_SKIP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val clearQueue = PendingIntent.getService(
            this,
            3,
            Intent(this, ScannerService::class.java).setAction(ACTION_CLEAR_QUEUE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // Android SystemUI suppresses the MediaStyle notification while this
        // scanner's short audio items start and stop. Use the exact same
        // ordinary ongoing scanner notification during silence AND playback.
        // It remains a single FGS notification (NOTIFICATION_ID 8101).
        val details = currentScannerNotificationDetails(title, text)
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_fatline_belt_buckle)
            .setContentTitle(details.title)
            .setContentText(details.summary)
            .setContentIntent(open)
            // FatLine-specific radio details are intentionally public.
            // This does not change other apps' lock-screen privacy settings.
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setStyle(NotificationCompat.BigTextStyle().bigText(details.expanded))
            .addAction(R.drawable.ic_fatline_skip, "Skip call", skip)
            .addAction(R.drawable.ic_fatline_clear, "Clear queue", clearQueue)
            .addAction(R.drawable.ic_fatline_stop, "Disconnect all", stop)
        // The active talkgroup color fills the scanner notification.
        // The color source is current playback only, so idle monitoring
        // returns to the normal system surface without stale tag colors.
        if (tagColor != null) builder.setColor(tagColor).setColorized(true)
        return builder.build()
    }

    private fun currentPlayingMediaId(): String? =
        if (player.isPlaying) player.currentMediaItem?.mediaId else null

    private fun currentScannerNotificationDetails(title: String, text: String): ScannerPublicNotification {
        val call = currentPlayingMediaId()?.let(callByMediaId::get)
        val queued = PlaybackQueuePolicy.queuedCount(player.mediaItemCount, player.currentMediaItemIndex)
        return ScannerPublicLockScreenPolicy.display(
            current = PlaybackNotificationText(title, text),
            activeCall = call,
            queuedCount = queued
        )
    }

    private fun currentPlayingTagColor(): Int? {
        if (!::player.isInitialized || !player.isPlaying) {
            playingTagColorCache.clear()
            return null
        }
        val mediaId = currentPlayingMediaId()
        val call = mediaId?.let(callByMediaId::get)
        val server = call?.let { ScannerRepository.state.value.servers[it.profileId] }
        val rgb = playingTagColorCache.colorFor(mediaId, call, server) ?: return null
        return android.graphics.Color.rgb(rgb.red, rgb.green, rgb.blue)
    }

    private fun currentPlaybackNotification(): PlaybackNotificationText {
        val metadata = player.currentMediaItem?.mediaMetadata
        val playing = PlaybackNotificationPolicy.display(
            isPlaying = player.isPlaying,
            title = metadata?.title?.toString(),
            artist = metadata?.artist?.toString()
        )
        return ScannerLockScreenPolicy.display(
            activeProfiles = monitoredProfileIds,
            state = ScannerRepository.state.value,
            pausedProfiles = pausedProfiles,
            playing = playing,
            isPlaying = player.isPlaying
        )
    }

    private fun updatePlaybackNotification() {
        val display = currentPlaybackNotification()
        updateNotification(display.title, display.subtitle)
    }

    private fun updateNotification(title: String, text: String) {
        val queuedCount = PlaybackQueuePolicy.queuedCount(
            mediaCount = player.mediaItemCount,
            currentIndex = player.currentMediaItemIndex
        )
        _queuedCallCount.value = queuedCount
        val queueText = if (queuedCount > 0) "$text · $queuedCount queued" else text
        val current = PlaybackNotificationText(title, queueText)
        val color = currentPlayingTagColor()
        val playingMediaId = currentPlayingMediaId()
        if (!foregroundStarted ||
            !ScannerForegroundNotificationPolicy.needsUpdate(
                lastPostedNotification, lastPostedNotificationColor, lastPostedPlayingMediaId,
                current, color, playingMediaId
            )
        ) return
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, notification(title, queueText, color))
        lastPostedNotification = current
        lastPostedNotificationColor = color
        lastPostedPlayingMediaId = playingMediaId
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {
        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            restorePreviouslyActiveForAuto()
            return Futures.immediateFuture(
                LibraryResult.ofItem(browsableItem(ROOT_ID, "FatLine", "Scanner servers"), params)
            )
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val all = when {
                parentId == ROOT_ID -> ProfileStore(this@ScannerService).load().map { profile ->
                    serverItem("profile:${profile.id}", profile.name, profile.baseUrl)
                }
                parentId.startsWith("profile:") -> {
                    val profileId = parentId.removePrefix("profile:")
                    AndroidAutoLibraryPolicy.favoriteChannels(profileId, ScannerRepository.state.value)
                        .map { favorite -> playableItem(favorite.mediaId, favorite.title, favorite.subtitle) }
                }
                else -> emptyList()
            }
            val safeSize = pageSize.coerceIn(1, 100)
            val from = (page.toLong().coerceAtLeast(0) * safeSize.toLong()).coerceAtMost(all.size.toLong()).toInt()
            val to = (from + safeSize).coerceAtMost(all.size)
            return Futures.immediateFuture(LibraryResult.ofItemList(all.subList(from, to), params))
        }

        /**
         * Legacy Android Auto uses playFromMediaId -> onSetMediaItems, not just
         * onAddMediaItems. Preserve any currently playing call/queue instead of
         * clearing it when the car selects a monitoring profile.
         */
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val targets = mediaItems.mapNotNull { AndroidAutoLibraryPolicy.selectedTarget(it.mediaId) }
            if (targets.isNotEmpty()) {
                targets.forEach(::selectAndroidAutoTarget)
                return Futures.immediateFuture(autoPlayableQueue())
            }
            val items = mediaItems.mapNotNull { request ->
                request.takeIf { it.localConfiguration != null }
                    ?: (0 until player.mediaItemCount)
                        .firstOrNull { player.getMediaItemAt(it).mediaId == request.mediaId }
                        ?.let(player::getMediaItemAt)
            }
            val index = startIndex.takeIf { it in items.indices } ?: C.INDEX_UNSET
            return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(
                items, index, if (index == C.INDEX_UNSET) C.TIME_UNSET else startPositionMs
            ))
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> {
            val resolved = mutableListOf<MediaItem>()
            mediaItems.forEach { requested ->
                val target = AndroidAutoLibraryPolicy.selectedTarget(requested.mediaId)
                if (target != null) {
                    selectAndroidAutoTarget(target)
                    // Monitoring uses queued real calls. Never append fake media
                    // with a nonexistent URI to ExoPlayer's live call queue.
                } else {
                    val playable = requested.takeIf { it.localConfiguration != null }
                        ?: (0 until player.mediaItemCount)
                            .firstOrNull { player.getMediaItemAt(it).mediaId == requested.mediaId }
                            ?.let(player::getMediaItemAt)
                    if (playable != null) resolved.add(playable)
                }
            }
            return Futures.immediateFuture(resolved)
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            if (isForPlayback) {
                restorePreviouslyActiveForAuto()
                if (!_audioEnabled.value) setAudioEnabledInternal(true, "media_session_play")
            }
            return Futures.immediateFuture(autoPlayableQueue())
        }

        /**
         * Car/headset media Pause must stop new radio calls as well as the
         * current ExoPlayer item. Otherwise each incoming call resumes audio.
         * Playback buttons are explicit control requests, not accidental taps
         * on the scanner UI, so the scanner-card Stop confirmation is separate.
         */
        override fun onPlayerInteractionFinished(
            session: MediaSession,
            controllerInfo: MediaSession.ControllerInfo,
            playerCommands: Player.Commands
        ) {
            if (playerCommands.contains(Player.COMMAND_PLAY_PAUSE)) {
                val enabled = player.playWhenReady
                if (_audioEnabled.value != enabled) {
                    setAudioEnabledInternal(enabled, "media_session_transport")
                }
            }
        }
    }

    private fun browsableItem(id: String, title: String, subtitle: String) = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setArtist(subtitle).setIsBrowsable(true).setIsPlayable(false).build())
        .build()

    private fun serverItem(id: String, title: String, subtitle: String) = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setArtist(subtitle).setIsBrowsable(true).setIsPlayable(true).build())
        .build()

    private fun playableItem(id: String, title: String, subtitle: String) = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setArtist(subtitle).setIsBrowsable(false).setIsPlayable(true).build())
        .build()

    companion object {
        private val _audioEnabled = MutableStateFlow(true)
        val audioEnabled: StateFlow<Boolean> = _audioEnabled.asStateFlow()
        private val _outputVolumePercent = MutableStateFlow(PlaybackVolumePolicy.DEFAULT_PERCENT)
        val outputVolumePercent: StateFlow<Int> = _outputVolumePercent.asStateFlow()
        private val _outputRoute = MutableStateFlow("unknown")
        val outputRoute: StateFlow<String> = _outputRoute.asStateFlow()
        private val _queuedCallCount = MutableStateFlow(0)
        val queuedCallCount: StateFlow<Int> = _queuedCallCount.asStateFlow()
        private val _currentlyPlayingCall = MutableStateFlow<RadioCall?>(null)
        val currentlyPlayingCall: StateFlow<RadioCall?> = _currentlyPlayingCall.asStateFlow()
        private val _queuedCalls = MutableStateFlow<List<QueuedCall>>(emptyList())
        val queuedCalls: StateFlow<List<QueuedCall>> = _queuedCalls.asStateFlow()
        private val pendingCalls = ConcurrentHashMap<String, RadioCall>()
        private val _performanceCapture = MutableStateFlow(PerformanceCaptureState())
        val performanceCapture: StateFlow<PerformanceCaptureState> = _performanceCapture.asStateFlow()

        // Channel configuration is immutable after Android creates it. Use a new ID
        // so existing installations inherit showBadge=false on the media channel.
        private const val CHANNEL_ID = "fatline_scanner_media_card_no_badge_v3"
        private const val NOTIFICATION_ID = 8101
        private const val PREFS = "fatline_session"
        private const val KEY_ACTIVE_PROFILES = "active_profiles"
        private const val KEY_AUDIO_ENABLED = "audio_enabled"
        private const val EXTRA_AUDIO_ORIGIN = "audio_origin"
        private const val EXTRA_AUDIO_STOP_CONFIRMED = "audio_stop_confirmed"
        private const val AUDIO_ORIGIN_SCANNER_CARD = "scanner_card"
        private const val AUDIO_ORIGIN_SERVICE_INTENT = "service_intent"
        private const val AUDIO_ORIGIN_EXPLICIT_REPLAY = "explicit_replay"
        private const val ROOT_ID = "fatline_root"
        private const val NETWORK_LOSS_GRACE_MS = 650L

        @Volatile private var suppressRepositoryServiceCallbacks = false

        const val ACTION_RESUME_CONNECTIONS = "dev.scanrelay.RESUME_CONNECTIONS"
        const val ACTION_CONNECT = "dev.scanrelay.CONNECT"
        const val ACTION_DISCONNECT = "dev.scanrelay.DISCONNECT"
        const val ACTION_DISCONNECT_ALL = "dev.scanrelay.DISCONNECT_ALL"
        const val ACTION_ENQUEUE = "dev.scanrelay.ENQUEUE"
        const val ACTION_SET_PROFILE_PAUSED = "dev.scanrelay.SET_PROFILE_PAUSED"
        const val ACTION_SET_OUTPUT_VOLUME = "dev.scanrelay.SET_OUTPUT_VOLUME"
        const val EXTRA_VOLUME_PERCENT = "volume_percent"
        const val ACTION_FILTER_PROFILE_MEDIA = "dev.scanrelay.FILTER_PROFILE_MEDIA"
        const val ACTION_SET_AUDIO_ENABLED = "dev.scanrelay.SET_AUDIO_ENABLED"
        const val ACTION_RESET_AUDIO_ENGINE = "dev.scanrelay.RESET_AUDIO_ENGINE"
        const val ACTION_SKIP = "dev.scanrelay.SKIP"
        const val ACTION_CLEAR_QUEUE = "dev.scanrelay.CLEAR_QUEUE"
        const val ACTION_STOP_AUDIO = "dev.scanrelay.STOP_AUDIO"
        const val ACTION_REMOVE_PROFILE = "dev.scanrelay.REMOVE_PROFILE"
        private const val AUTOMATIC_SAMPLE_INTERVAL_MS = 60_000L
        private const val AUTOMATIC_REPORT_INTERVAL_MS = 5 * 60_000L
        const val ACTION_START_PERFORMANCE_CAPTURE = "dev.scanrelay.START_PERFORMANCE_CAPTURE"
        const val ACTION_STOP_PERFORMANCE_CAPTURE = "dev.scanrelay.STOP_PERFORMANCE_CAPTURE"
        const val EXTRA_PERFORMANCE_SCENARIO = "performance_scenario"
        const val EXTRA_PROFILE_ID = "profile_id"
        const val EXTRA_CALL_ID = "call_id"
        const val EXTRA_SYSTEM_REF = "system_ref"
        const val EXTRA_TALKGROUP_REF = "talkgroup_ref"
        const val EXTRA_LIVE_FEED = "live_feed"
        const val EXTRA_PLAY_IMMEDIATELY = "play_immediately"
        const val EXTRA_PAUSED = "paused"
        const val EXTRA_AUDIO_ENABLED = "audio_enabled"
        const val EXTRA_AUDIO_PATH = "audio_path"
        const val EXTRA_TITLE = "title"
        const val EXTRA_SUBTITLE = "subtitle"
        const val EXTRA_CALL_TOKEN = "call_token"

        /** Open the user's existing foreground scanner notification channel. */
        fun lockScreenNotificationSettingsIntent(context: Context): Intent {
            val manager = context.getSystemService(NotificationManager::class.java)
            val channel = manager.getNotificationChannel(CHANNEL_ID)
            val intent = if (channel != null) {
                Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                    .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, CHANNEL_ID)
            } else {
                Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
            return intent
        }

        /** FGS visibility does not mean lock-screen visibility was allowed. */
        fun lockScreenNotificationStatus(context: Context): String {
            val manager = context.getSystemService(NotificationManager::class.java)
            val channel = manager.getNotificationChannel(CHANNEL_ID)
            return ScannerLockScreenAvailability.description(
                appNotificationsEnabled = manager.areNotificationsEnabled(),
                channelEnabled = channel?.importance?.let { it != NotificationManager.IMPORTANCE_NONE }
            )
        }

        /**
         * Called only from a visible Activity. Android may not restart a media-playback
         * foreground service after process death, so recover sessions on next app launch.
         * This deliberately does not run from BOOT_COMPLETED or after explicit disconnect.
         */
        fun resumeActiveConnections(context: Context) {
            val active = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getStringSet(KEY_ACTIVE_PROFILES, emptySet()).orEmpty()
            if (active.isEmpty()) return
            ContextCompat.startForegroundService(
                context,
                Intent(context, ScannerService::class.java).setAction(ACTION_RESUME_CONNECTIONS)
            )
        }

        fun connect(context: Context, profileId: String) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ScannerService::class.java).setAction(ACTION_CONNECT).putExtra(EXTRA_PROFILE_ID, profileId)
            )
        }

        fun disconnect(context: Context, profileId: String) {
            context.startService(Intent(context, ScannerService::class.java).setAction(ACTION_DISCONNECT).putExtra(EXTRA_PROFILE_ID, profileId))
        }

        fun disconnectAll(context: Context) {
            context.startService(Intent(context, ScannerService::class.java).setAction(ACTION_DISCONNECT_ALL))
        }

        fun enqueue(
            context: Context,
            call: RadioCall,
            liveFeed: Boolean = true,
            playImmediately: Boolean = false
        ) {
            val path = call.audioPath ?: return
            val token = UUID.randomUUID().toString()
            pendingCalls[token] = call
            val intent = Intent(context, ScannerService::class.java)
                .setAction(ACTION_ENQUEUE)
                .putExtra(EXTRA_CALL_TOKEN, token)
                .putExtra(EXTRA_PROFILE_ID, call.profileId)
                .putExtra(EXTRA_CALL_ID, call.id)
                .putExtra(EXTRA_SYSTEM_REF, call.systemRef)
                .putExtra(EXTRA_TALKGROUP_REF, call.talkgroupRef)
                .putExtra(EXTRA_LIVE_FEED, liveFeed)
                .putExtra(EXTRA_PLAY_IMMEDIATELY, playImmediately)
                .putExtra(EXTRA_AUDIO_PATH, path)
                .putExtra(EXTRA_TITLE, call.talkgroupLabel)
                .putExtra(EXTRA_SUBTITLE, "${call.serverName} · ${call.systemLabel}")
            PendingAudioDispatchPolicy.dispatch(
                tryStart = { context.startService(intent) },
                tryForegroundStart = { ContextCompat.startForegroundService(context, intent) },
                onUnrecoverableFailure = {
                    pendingCalls.remove(token)
                    if (liveFeed) LiveCallLifecycleMetrics.dispatchFailed()
                }
            )
        }

        fun filterProfileMedia(context: Context, profileId: String) {
            val intent = Intent(context, ScannerService::class.java)
                .setAction(ACTION_FILTER_PROFILE_MEDIA)
                .putExtra(EXTRA_PROFILE_ID, profileId)
            runCatching { context.startService(intent) }.onFailure { ContextCompat.startForegroundService(context, intent) }
        }
        fun setProfilePaused(context: Context, profileId: String, paused: Boolean) {
            val intent = Intent(context, ScannerService::class.java)
                .setAction(ACTION_SET_PROFILE_PAUSED)
                .putExtra(EXTRA_PROFILE_ID, profileId)
                .putExtra(EXTRA_PAUSED, paused)
            runCatching { context.startService(intent) }.onFailure { ContextCompat.startForegroundService(context, intent) }
        }

        /** Explicitly requested, in-process sample capture; no telemetry upload. */
        fun startPerformanceCapture(context: Context, scenario: String) {
            val intent = Intent(context, ScannerService::class.java)
                .setAction(ACTION_START_PERFORMANCE_CAPTURE)
                .putExtra(EXTRA_PERFORMANCE_SCENARIO, scenario)
            runCatching { context.startService(intent) }
                .onFailure { ContextCompat.startForegroundService(context, intent) }
        }

        fun stopPerformanceCapture(context: Context) {
            val intent = Intent(context, ScannerService::class.java)
                .setAction(ACTION_STOP_PERFORMANCE_CAPTURE)
            runCatching { context.startService(intent) }
                .onFailure { ContextCompat.startForegroundService(context, intent) }
        }

        fun resetAudioEngine(context: Context) {
            val intent = Intent(context, ScannerService::class.java).setAction(ACTION_RESET_AUDIO_ENGINE)
            runCatching { context.startService(intent) }.onFailure {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun skip(context: Context) {
            val intent = Intent(context, ScannerService::class.java).setAction(ACTION_SKIP)
            runCatching { context.startService(intent) }.onFailure { ContextCompat.startForegroundService(context, intent) }
        }

        fun setOutputVolume(context: Context, percent: Int) {
            val intent = Intent(context, ScannerService::class.java)
                .setAction(ACTION_SET_OUTPUT_VOLUME)
                .putExtra(EXTRA_VOLUME_PERCENT, PlaybackVolumePolicy.clamp(percent))
            runCatching { context.startService(intent) }
                .onFailure { ContextCompat.startForegroundService(context, intent) }
        }

        fun setAudioEnabled(context: Context, enabled: Boolean, confirmedStop: Boolean = false) {
            val intent = Intent(context, ScannerService::class.java)
                .setAction(ACTION_SET_AUDIO_ENABLED)
                .putExtra(EXTRA_AUDIO_ENABLED, enabled)
                .putExtra(EXTRA_AUDIO_ORIGIN, AUDIO_ORIGIN_SCANNER_CARD)
                .putExtra(EXTRA_AUDIO_STOP_CONFIRMED, confirmedStop)
            runCatching { context.startService(intent) }
                .onFailure { ContextCompat.startForegroundService(context, intent) }
        }

        fun confirmStopAudio(context: Context) {
            setAudioEnabled(context, enabled = false, confirmedStop = true)
        }

        fun clearQueue(context: Context) {
            val intent = Intent(context, ScannerService::class.java).setAction(ACTION_CLEAR_QUEUE)
            runCatching { context.startService(intent) }.onFailure { ContextCompat.startForegroundService(context, intent) }
        }

        fun stopAudio(context: Context) {
            if (suppressRepositoryServiceCallbacks) return
            val intent = Intent(context, ScannerService::class.java).setAction(ACTION_STOP_AUDIO)
            runCatching { context.startService(intent) }.onFailure { ContextCompat.startForegroundService(context, intent) }
        }

        fun removeProfile(context: Context, profileId: String) {
            if (suppressRepositoryServiceCallbacks) return
            val intent = Intent(context, ScannerService::class.java)
                .setAction(ACTION_REMOVE_PROFILE)
                .putExtra(EXTRA_PROFILE_ID, profileId)
            runCatching { context.startService(intent) }.onFailure { ContextCompat.startForegroundService(context, intent) }
        }
    }
}

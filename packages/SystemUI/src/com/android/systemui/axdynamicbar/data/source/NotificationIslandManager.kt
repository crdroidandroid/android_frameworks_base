package com.android.systemui.axdynamicbar.data.source

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.content.Context
import com.android.systemui.res.R
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Parcelable
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.util.Log
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.Chronometer
import android.widget.FrameLayout
import com.android.systemui.axdynamicbar.model.IslandEvent
import com.android.systemui.axdynamicbar.model.RecordingState
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.util.ScrimUtils
import com.google.android.systemui.keyguard.domain.interactor.AmbientIndicationInteractor
import java.util.Objects
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@SysUISingleton
class NotificationIslandManager
@Inject
constructor(
    @Application private val context: Context,
    @Application private val applicationScope: CoroutineScope,
    private val ambientIndicationInteractor: AmbientIndicationInteractor,
) {
    companion object {
        private const val TAG = "NotificationIslandManager"

        private const val RECORDER_REMOVAL_GRACE_MS = 3_000L

        private val CLOCK_PACKAGES = setOf("com.google.android.deskclock", "com.android.deskclock")
        private val ALARM_PACKAGES = setOf("com.google.android.deskclock", "com.android.deskclock")

        private const val GOOGLE_PACKAGE = "com.google.android.googlequicksearchbox"
        private val SPORTS_PACKAGES = setOf(
            "com.espn.score_center",
            "com.fivemobile.thescore",
            "com.yahoo.mobile.client.android.sportacular",
            "com.sofascore.app",
            "com.fotmob",
            "com.foxsports.android",
            "com.cbs.sports.android",
            "com.bleacherreport.android.teamstream",
            "com.nbaimd.gametime.nba2011",
            "com.nfl.fantasy.core",
            "com.mlb.atbat",
            "com.nhl.gc1112.free",
            "livescore.livesportsmedia.com",
            "com.flashscore.en",
            "com.365scores.android",
            "lunosoftware.sportsalerts",
            "com.onefootball.brasil",
        )

        private val SCORE_PATTERN =
            Regex("""(.+?)\s+(\d+)\s*[-–—:]\s*(\d+)\s+(.+)""")
        private val VS_PATTERN =
            Regex("""(.+?)\s+(?:vs\.?|v\.?|at)\s+(.+)""", RegexOption.IGNORE_CASE)

        private const val NOW_PLAYING_PACKAGE = "com.google.android.as"
        private const val NOW_PLAYING_CHANNEL = "ambientmusic"

        private val RECORDER_PACKAGES =
            setOf("com.google.android.apps.recorder", "com.android.soundrecorder")

        private val SUPPRESSED_PACKAGES: Set<String> = buildSet {
            addAll(CLOCK_PACKAGES)
            addAll(ALARM_PACKAGES)
            addAll(RECORDER_PACKAGES)
        }


        private val NOW_PLAYING_BY_PATTERN = Regex("""(.+?)\s+by\s+(.+)""", RegexOption.IGNORE_CASE)
        private val ELAPSED_PATTERN = Regex("""(\d+):(\d+)(?::(\d+))?""")
        private val TRAILING_SEPARATOR = Regex("""\s*[·•|].*""")
        private val LEADING_SEPARATOR = Regex("""^.*[·•|]\s*""")
    }

    private val _timerEvent = MutableStateFlow<IslandEvent.Timer?>(null)
    val timerEvent: StateFlow<IslandEvent.Timer?> = _timerEvent.asStateFlow()

    private val _stopwatchEvent = MutableStateFlow<IslandEvent.Stopwatch?>(null)
    val stopwatchEvent: StateFlow<IslandEvent.Stopwatch?> = _stopwatchEvent.asStateFlow()

    private val _alarmEvent = MutableStateFlow<IslandEvent.Alarm?>(null)
    val alarmEvent: StateFlow<IslandEvent.Alarm?> = _alarmEvent.asStateFlow()

    private val _notificationEvents = MutableStateFlow<List<IslandEvent.Notification>>(emptyList())
    val notificationEvents: StateFlow<List<IslandEvent.Notification>> =
        _notificationEvents.asStateFlow()

    private val _audioRecordingEvent = MutableStateFlow<IslandEvent.AudioRecording?>(null)
    val audioRecordingEvent: StateFlow<IslandEvent.AudioRecording?> =
        _audioRecordingEvent.asStateFlow()

    private val _promotedOngoingEvents =
        MutableStateFlow<List<IslandEvent.PromotedOngoing>>(emptyList())
    val promotedOngoingEvents: StateFlow<List<IslandEvent.PromotedOngoing>> =
        _promotedOngoingEvents.asStateFlow()

    private val _sportsEvents = MutableStateFlow<List<IslandEvent.Sports>>(emptyList())
    val sportsEvents: StateFlow<List<IslandEvent.Sports>> = _sportsEvents.asStateFlow()

    private val _nowPlayingEvent = MutableStateFlow<IslandEvent.NowPlaying?>(null)
    val nowPlayingEvent: StateFlow<IslandEvent.NowPlaying?> = _nowPlayingEvent.asStateFlow()

    private val _callEvents = MutableStateFlow<List<IslandEvent.Call>>(emptyList())
    val callEvents: StateFlow<List<IslandEvent.Call>> = _callEvents.asStateFlow()

    @Volatile var disabledTypes: Set<String> = emptySet()

    private var recorderPackage: String? = null

    private var recorderNotifKey: String? = null

    private var pauseStartMs: Long = 0L

    private var accumulatedPauseMs: Long = 0L

    private var recorderGraceJob: Job? = null
    private var recording: IslandEvent.AudioRecording? = null
    private var recordingDismissed = false
    private var lastTimer: IslandEvent.Timer? = null
    private var timerDismissedKey: String? = null
    private var stopwatchDismissedKey: String? = null
    private val dismissedPromotedKeys = mutableSetOf<String>()
    private val dismissedSportsKeys = mutableSetOf<String>()
    private var dismissedNowPlayingTitle: String? = null
    private var alarmNotificationKey: String? = null

    val notificationFlow = MutableSharedFlow<IslandEvent.Notification>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val notificationRemovedFlow = MutableSharedFlow<String>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    var activeMediaPackageProvider: (() -> String?)? = null

    /**
     * Last content signature per posted key. Not size-capped: evicting a still-posted entry made
     * its next update look new and alert again. Removal drops the entry, so it is bounded by the
     * live notifications. Concurrent because stopListening() clears it from another thread.
     */
    private val seenSignatures: MutableMap<String, Long> = ConcurrentHashMap()

    /**
     * Keys that may still be shown. Cleared on removal and on dismiss so a late coalesce cannot
     * put the notification back (and pin its sbn/bitmaps). A later post adds the key again.
     * This, not a size cap, is what bounds _notificationEvents to live notifications.
     */
    private val activeNotificationKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val notificationLock = Any()

    private val appLabelCache = LruCache<String, String>(64)
    private val appIconCache = LruCache<String, Drawable>(32)
    private val smallIconCache = LruCache<String, Drawable>(32)
    private val iconResNameCache = LruCache<String, String>(256) // "" == no name
    private val packageContextCache = LruCache<String, Context>(4)

    var onTimerEvent: ((IslandEvent.Timer) -> Unit)? = null
    var onAlarmEvent: ((IslandEvent.Alarm) -> Unit)? = null
    var onNotificationPosted: ((IslandEvent.Notification) -> Unit)? = null

    @Volatile private var listening = false
    @Volatile private var timerJob: Job? = null

    private var timerNotificationKey: String? = null
    private var timerOriginalDurationMs: Long = 0L
    private var stopwatchNotificationKey: String? = null

    private val scrimListener =
        object : ScrimUtils.ScrimEventListener {
            override fun onNotificationRemoved(sbn: StatusBarNotification) {
                if (!listening) return
                seenSignatures.remove(sbn.key)

                if (sbn.key == timerNotificationKey) {
                    timerNotificationKey = null
                    timerJob?.cancel()
                    timerJob = null
                    resetTimerState()
                }
                if (sbn.key == stopwatchNotificationKey) {
                    stopwatchNotificationKey = null
                    stopwatchDismissedKey = null
                    _stopwatchEvent.value = null
                }
                dismissedPromotedKeys.remove(sbn.key)
                dismissedSportsKeys.remove(sbn.key)

                if (sbn.key == recorderNotifKey) {
                    recorderNotifKey = null
                    val currentState = recording?.state
                    if (currentState == RecordingState.SAVED) {
                        clearAudioRecording()
                    } else if (currentState != null) {
                        recorderGraceJob?.cancel()
                        recorderGraceJob =
                            applicationScope.launch {
                                delay(RECORDER_REMOVAL_GRACE_MS)
                                if (recorderNotifKey == null &&
                                    recording?.state != RecordingState.SAVED
                                ) {
                                    clearAudioRecording()
                                }
                            }
                    }
                }

                if (sbn.key == alarmNotificationKey) {
                    alarmNotificationKey = null
                    _alarmEvent.value = null
                }

                _callEvents.update { list -> list.filter { it.sbn.key != sbn.key } }

                _promotedOngoingEvents.update { list -> list.filter { it.sbn.key != sbn.key } }

                _sportsEvents.update { list -> list.filter { it.key != sbn.key } }

                if (_nowPlayingEvent.value?.key == sbn.key) dismissedNowPlayingTitle = null
                _nowPlayingEvent.update { if (it?.key == sbn.key) null else it }

                synchronized(notificationLock) {
                    activeNotificationKeys.remove(sbn.key)
                    _notificationEvents.update { list -> list.filter { it.sbn.key != sbn.key } }
                }

                notificationRemovedFlow.tryEmit(sbn.key)
            }

            override fun onNotificationPosted(sbn: StatusBarNotification, isSilent: Boolean) {
                if (!listening) return
                val pkg = sbn.packageName ?: return
                val extras = sbn.notification?.extras ?: return

                if (pkg in CLOCK_PACKAGES) {
                    val channelId = sbn.notification?.channelId?.lowercase() ?: ""
                    val actionLabels =
                        sbn.notification?.actions?.map { it.title?.toString()?.lowercase() ?: "" }
                            ?: emptyList()
                    val actionIntents =
                        sbn.notification?.actions?.map { actionIntentString(it) ?: "" }
                            ?: emptyList()
                    val hasStopwatchIntent = actionIntents.any {
                        it == DeskClockActions.START_STOPWATCH ||
                            it == DeskClockActions.PAUSE_STOPWATCH ||
                            it == DeskClockActions.RESET_STOPWATCH ||
                            it == DeskClockActions.LAP_STOPWATCH ||
                            it == DeskClockActions.SHOW_STOPWATCH
                    }
                    val hasTimerIntent = actionIntents.any {
                        it == DeskClockActions.START_TIMER ||
                            it == DeskClockActions.PAUSE_TIMER ||
                            it == DeskClockActions.RESET_TIMER ||
                            it == DeskClockActions.ADD_MINUTE_TIMER ||
                            it == DeskClockActions.SHOW_TIMER
                    }
                    val hasLap = actionLabels.any { it.contains("lap") }
                    val isCountDown = extras.getBoolean("android.chronometerCountDown", false)

                    val isStopwatch = hasStopwatchIntent || channelId.contains("stopwatch") || hasLap
                    val isTimer = !isStopwatch && (
                        hasTimerIntent ||
                            channelId.contains("timer") ||
                            channelId.contains("firing") ||
                            isCountDown ||
                            actionLabels.any { it.contains("+1") || it.contains("add") }
                    )

                    if (isStopwatch && "stopwatch" !in disabledTypes) {
                        handleStopwatch(sbn, extras, actionLabels, actionIntents)
                        return
                    }
                    if (isTimer && "timer" !in disabledTypes) {
                        handleTimer(sbn, extras, actionLabels, actionIntents)
                        return
                    }
                    if (isStopwatch || isTimer) return
                }

                val isAlarmCategory = sbn.notification?.category == Notification.CATEGORY_ALARM
                if ((isAlarmCategory || pkg in ALARM_PACKAGES) && sbn.isOngoing) {
                    if ("alarm" !in disabledTypes) handleAlarm(sbn, extras)
                    return
                }

                if (sbn.notification?.category == Notification.CATEGORY_CALL) {
                    val isCallStyle =
                        extras.containsKey(Notification.EXTRA_ANSWER_INTENT) ||
                            extras.containsKey(Notification.EXTRA_DECLINE_INTENT) ||
                            extras.containsKey(Notification.EXTRA_HANG_UP_INTENT)
                    if (isCallStyle) {
                        if ("call" !in disabledTypes) handleCallNotification(sbn, extras)
                        return
                    }
                }

                val allActions = sbn.notification?.actions ?: emptyArray()
                val isMedia = sbn.notification?.category == Notification.CATEGORY_TRANSPORT ||
                    sbn.notification?.extras?.containsKey(
                        Notification.EXTRA_MEDIA_SESSION
                    ) == true
                if (sbn.isOngoing && !isMedia && "audio_recording" !in disabledTypes) {
                    val actionIntentMap = allActions.associateWith { actionIntentString(it) }
                    val iconResMap = allActions.associateWith { actionIconResName(it, pkg)?.lowercase() }
                    val recActions = allActions.filter { a ->
                        val intent = actionIntentMap[a]
                        val icon = iconResMap[a] ?: ""
                        when {
                            intent == "STOP" || intent == "PAUSE" || intent == "RESUME" -> true
                            icon.matchesMaterial(MaterialIconSet.Stop) -> true
                            icon.matchesMaterial(MaterialIconSet.Pause) -> true
                            icon.matchesMaterial(MaterialIconSet.Play) -> true
                            else -> {
                                val lbl = a.title?.toString()?.lowercase() ?: ""
                                lbl.contains("stop") || lbl.contains("pause") || lbl.contains("resume")
                            }
                        }
                    }
                    val hasStop = recActions.any { a ->
                        actionIntentMap[a] == "STOP" ||
                            (iconResMap[a] ?: "").matchesMaterial(MaterialIconSet.Stop) ||
                            (a.title?.toString()?.lowercase() ?: "").contains("stop")
                    }
                    if (hasStop && recActions.size >= 2) {
                        val hasResumeAction = recActions.any { actionIntentMap[it] == "RESUME" }
                        val hasPauseAction = recActions.any { actionIntentMap[it] == "PAUSE" }
                        val isPaused = when {
                            hasResumeAction -> true
                            hasPauseAction -> false
                            else -> recActions.any { a ->
                                (iconResMap[a] ?: "").matchesMaterial(MaterialIconSet.Play) ||
                                    (a.title?.toString()?.lowercase() ?: "").contains("resume")
                            }
                        }
                        val notifActions =
                            recActions.mapNotNull { a ->
                                a.title?.let {
                                    IslandEvent.NotificationAction(label = it, action = a)
                                }
                            }
                        val appName = resolveAppName(pkg)
                        val existing = recording
                        val now = System.currentTimeMillis()
                        val parsedElapsedMs = parseRecorderElapsedMs(extras)

                        val startTime = when {
                            parsedElapsedMs != null -> now - parsedElapsedMs
                            existing != null && existing.state != RecordingState.SAVED &&
                                recorderNotifKey == sbn.key -> existing.startTimeMs
                            sbn.notification?.extras?.getBoolean("android.showChronometer") == true ->
                                sbn.notification.`when`
                            else -> now
                        }

                        accumulatedPauseMs = 0L
                        pauseStartMs = 0L

                        recorderGraceJob?.cancel()
                        recorderGraceJob = null
                        recorderPackage = pkg
                        recorderNotifKey = sbn.key
                        publishRecording(
                            IslandEvent.AudioRecording(
                                appName = appName,
                                state =
                                    if (isPaused) RecordingState.PAUSED
                                    else RecordingState.RECORDING,
                                startTimeMs = startTime,
                                actions = notifActions,
                                pausedDurationMs = 0L,
                                contentIntent = sbn.notification?.contentIntent,
                            )
                        )
                        return
                    }
                }

                if (
                    pkg == recorderPackage && recording != null && !sbn.isOngoing
                ) {
                    val notifActions =
                        allActions.mapNotNull { a ->
                            a.title?.let { IslandEvent.NotificationAction(label = it, action = a) }
                        }
                    val title = extras.getText("android.title") ?: ""
                    val existing = recording ?: return
                    recorderGraceJob?.cancel()
                    recorderGraceJob = null
                    recorderNotifKey = sbn.key
                    if (existing.state != RecordingState.SAVED) recordingDismissed = false
                    publishRecording(
                        existing.copy(
                            appName = title.ifEmpty { existing.appName },
                            state = RecordingState.SAVED,
                            actions = notifActions,
                            contentIntent = sbn.notification?.contentIntent,
                        )
                    )
                    return
                }

                if (pkg == NOW_PLAYING_PACKAGE) {
                    val channel = sbn.notification?.channelId ?: ""
                    if (channel.contains(NOW_PLAYING_CHANNEL)) {
                        if ("now_playing" !in disabledTypes) handleNowPlaying(sbn, extras)
                        return
                    }
                }

                if (pkg in SUPPRESSED_PACKAGES) return

                if ("sports" !in disabledTypes) {
                    if (pkg == GOOGLE_PACKAGE) {
                        val groupKey = sbn.groupKey ?: ""
                        val isSportsGroup = groupKey.contains("::sports", ignoreCase = true)
                        if (isSportsGroup && handleSportsScore(sbn, extras, forceCapture = true)) return
                    }
                    if (pkg in SPORTS_PACKAGES && handleSportsScore(sbn, extras, forceCapture = true)) return
                }

                if (sbn.isOngoing && isPromotable(sbn, extras)) {
                    if ("promoted_ongoing" !in disabledTypes) handlePromotedOngoing(sbn, extras, pkg)
                    return
                }

                val indeterminate = extras.getBoolean("android.progressIndeterminate", false)
                val progressRaw = extras.getInt("android.progress", -1)
                val progressMax = extras.getInt("android.progressMax", 0)
                val hasProgress =
                    indeterminate ||
                        (extras.containsKey("android.progress") &&
                            progressMax > 0 &&
                            progressRaw >= 0)

                if (sbn.isOngoing && hasProgress) {
                    if ("promoted_ongoing" !in disabledTypes) handlePromotedOngoing(sbn, extras, pkg)
                    return
                }
                if (!sbn.isOngoing) {
                    dismissedPromotedKeys.remove(sbn.key)
                    _promotedOngoingEvents.update { list -> list.filter { it.sbn.key != sbn.key } }
                }
                if (sbn.isOngoing) return
                if ("notification" in disabledTypes) return
                if (isSilent) {
                    seenSignatures.remove(sbn.key)
                    synchronized(notificationLock) {
                        if (activeNotificationKeys.remove(sbn.key)) {
                            _notificationEvents.update { list ->
                                list.filter { it.sbn.key != sbn.key }
                            }
                        }
                    }
                    return
                }
                val category = sbn.notification?.category
                if (category == Notification.CATEGORY_TRANSPORT) return
                if (category == Notification.CATEGORY_SERVICE && !hasProgress) return
                if (sbn.packageName == activeMediaPackageProvider?.invoke()) return

                val notifFlags = sbn.notification?.flags ?: 0
                if (notifFlags and Notification.FLAG_GROUP_SUMMARY != 0) return
                val groupKey = if (sbn.isGroup) sbn.groupKey else null

                val title = extras.getText("android.title")
                val text =
                    extras.getCharSequence("android.bigText")?.toString()?.takeIf {
                        it.isNotEmpty()
                    } ?: extras.getText("android.text")

                val notif = sbn.notification
                val isMessagingStyle =
                    notif != null && notif.isStyle(Notification.MessagingStyle::class.java)

                val lastMessage: Notification.MessagingStyle.Message? =
                    if (isMessagingStyle) {
                        notif?.extras
                            ?.getParcelableArray(Notification.EXTRA_MESSAGES, Parcelable::class.java)
                            ?.takeIf { it.isNotEmpty() }
                            ?.let { Notification.MessagingStyle.Message.getMessagesFromBundleArray(it) }
                            ?.maxByOrNull { it.timestamp }
                    } else null

                val signature: Long =
                    if (lastMessage != null) lastMessage.timestamp
                    else contentSignature(sbn, extras)
                val previous = seenSignatures.put(sbn.key, signature)

                if (previous == signature) return

                if (previous != null &&
                    (notif?.flags ?: 0) and Notification.FLAG_ONLY_ALERT_ONCE != 0
                ) return

                if (lastMessage != null && isFromSelf(lastMessage, extras)) return

                val icon = appIcon(pkg)
                val appName = appLabel(pkg) ?: pkg

                val allNotifActions = sbn.notification?.actions ?: emptyArray()

                // App-provided buttons (Mark as read, Copy code, Call, ...). Contextual actions are
                // system-generated smart suggestions, not the app's own buttons.
                val actions =
                    allNotifActions
                        .filter { a ->
                            a.remoteInputs.isNullOrEmpty() && a.actionIntent != null && !a.isContextual
                        }
                        .take(3)
                        .mapNotNull { a ->
                            a.title?.let { IslandEvent.NotificationAction(label = it, action = a) }
                        }

                val replyAction =
                    allNotifActions
                        .firstOrNull { a ->
                            !a.remoteInputs.isNullOrEmpty() && a.actionIntent != null
                        }
                        ?.let { a ->
                            val remoteInput = a.remoteInputs!!.first()
                            IslandEvent.ReplyAction(
                                label = a.title ?: remoteInput.label ?: "Reply",
                                action = a,
                                remoteInput = remoteInput,
                            )
                        }

                var senderIcon: Drawable? = null
                var senderName: String? = null
                var latestMessageText: String? = null
                var isConversation = false
                var isGroupConversation = false
                var conversationTitle: String? = null
                if (
                    notif != null &&
                        isMessagingStyle &&
                        notif.extras != null
                ) {
                    isConversation = true
                    isGroupConversation = notif.extras.getBoolean(
                        Notification.EXTRA_IS_GROUP_CONVERSATION, false
                    )
                    conversationTitle = notif.extras.getCharSequence(
                        Notification.EXTRA_CONVERSATION_TITLE
                    )?.toString()?.takeIf { it.isNotEmpty() }
                    if (lastMessage != null) {
                        val sender = lastMessage.senderPerson
                        senderName = sender?.name?.toString()
                        latestMessageText = lastMessage.text?.toString()
                        senderIcon =
                            try {
                                sender?.icon?.loadDrawable(context)
                            } catch (_: Exception) {
                                null
                            }
                    }

                    if (senderIcon == null) {
                        senderIcon =
                            try {
                                notif.extras
                                    .getParcelable(
                                        Notification.EXTRA_CONVERSATION_ICON,
                                        Icon::class.java,
                                    )
                                    ?.loadDrawable(context)
                            } catch (_: Exception) {
                                null
                            }
                    }

                    if (senderIcon == null) {
                        senderIcon =
                            try {
                                notif.getLargeIcon()?.loadDrawable(context)
                            } catch (_: Exception) {
                                null
                            }
                    }
                }

                val notificationImage = extractNotificationImage(extras, sbn)

                val event =
                    IslandEvent.Notification(
                        sbn = sbn,
                        title = title,
                        text = latestMessageText ?: text,
                        appIcon = icon,
                        appName = appName,
                        progress = if (hasProgress && !indeterminate) progressRaw else -1,
                        progressMax = progressMax.coerceAtLeast(1),
                        isProgressIndeterminate = indeterminate,
                        actions = actions,
                        replyAction = replyAction,
                        isConversation = isConversation,
                        isGroupConversation = isGroupConversation,
                        conversationTitle = conversationTitle,
                        senderIcon = senderIcon,
                        senderName = senderName,
                        groupKey = groupKey,
                        notificationImage = notificationImage,
                    )
                activeNotificationKeys.add(sbn.key)
                notificationFlow.tryEmit(event)
                onNotificationPosted?.invoke(event)
            }
        }

    fun startListening() {
        if (listening) return
        listening = true
        ScrimUtils.get().addListener(scrimListener)
    }

    fun stopListening() {
        if (!listening) return
        listening = false
        ScrimUtils.get().removeListener(scrimListener)
        seenSignatures.clear()
        activeNotificationKeys.clear()
        appLabelCache.evictAll()
        appIconCache.evictAll()
        smallIconCache.evictAll()
        iconResNameCache.evictAll()
        packageContextCache.evictAll()
        timerJob?.cancel()
        timerJob = null
        timerNotificationKey = null
        resetTimerState()
        stopwatchNotificationKey = null
        stopwatchDismissedKey = null
        _stopwatchEvent.value = null
        dismissedPromotedKeys.clear()
        dismissedSportsKeys.clear()
        dismissedNowPlayingTitle = null
        _alarmEvent.value = null
        _callEvents.value = emptyList()
        synchronized(notificationLock) { _notificationEvents.value = emptyList() }
        _promotedOngoingEvents.value = emptyList()
        _sportsEvents.value = emptyList()
        _nowPlayingEvent.value = null
        alarmNotificationKey = null
        clearAudioRecording()
    }

    fun clearAudioRecording() {
        recorderGraceJob?.cancel()
        recorderGraceJob = null
        recording = null
        recordingDismissed = false
        _audioRecordingEvent.value = null
        recorderPackage = null
        recorderNotifKey = null
        pauseStartMs = 0L
        accumulatedPauseMs = 0L
    }

    fun dismissNotification(event: IslandEvent.Notification) {
        synchronized(notificationLock) {
            activeNotificationKeys.remove(event.sbn.key)
            _notificationEvents.update { list -> list.filter { it.id != event.id } }
        }
    }

    fun coalesceNotification(event: IslandEvent.Notification) {
        if (!listening) return
        synchronized(notificationLock) {
            if (event.sbn.key !in activeNotificationKeys) return
            _notificationEvents.update { list ->
                listOf(event) + list.filter { it.id != event.id }
            }
        }
    }

    fun dismissAudioRecording() {
        if (recording == null) return
        recordingDismissed = true
        _audioRecordingEvent.value = null
    }

    private fun publishRecording(event: IslandEvent.AudioRecording) {
        recording = event
        _audioRecordingEvent.value = if (recordingDismissed) null else event
    }

    fun clearTimer() {
        timerDismissedKey = timerNotificationKey
        _timerEvent.value = null
    }

    private fun resetTimerState() {
        timerDismissedKey = null
        lastTimer = null
        timerOriginalDurationMs = 0L
        _timerEvent.value = null
    }

    fun clearStopwatch() {
        stopwatchDismissedKey = stopwatchNotificationKey
        _stopwatchEvent.value = null
    }

    fun clearAlarm() {
        _alarmEvent.value = null
    }

    fun clearCall(key: String) {
        _callEvents.update { list -> list.filter { it.sbn.key != key } }
    }

    private fun handleTimer(
        sbn: StatusBarNotification,
        extras: Bundle,
        actionLabels: List<String> = emptyList(),
        actionIntents: List<String> = emptyList(),
    ) {
        val label = extras.getText("android.title") ?: context.getString(R.string.ax_dynamic_bar_timer)
        val icon = appIcon(sbn.packageName)

        val hasPauseIntent = actionIntents.any { it == DeskClockActions.PAUSE_TIMER }
        val hasStartIntent = actionIntents.any { it == DeskClockActions.START_TIMER }
        val isPaused = when {
            hasStartIntent -> true
            hasPauseIntent -> false
            else -> {
                val hasPauseLabel = actionLabels.any { it.contains("pause") }
                val hasResumeLabel = actionLabels.any {
                    it.contains("resume") || it.contains("play") ||
                        (it.contains("start") && !it.contains("stop"))
                }
                hasResumeLabel || (actionLabels.isNotEmpty() && !hasPauseLabel)
            }
        }

        var endTimeMs = sbn.notification.`when`
        if (endTimeMs <= System.currentTimeMillis()) {
            val chronoBase = extractChronometerBase(sbn)
            if (chronoBase > 0L) {
                val remaining = chronoBase - SystemClock.elapsedRealtime()
                endTimeMs = if (remaining > 0L) System.currentTimeMillis() + remaining else 0L
            } else {
                endTimeMs = 0L
            }
        }

        if (isPaused && endTimeMs > System.currentTimeMillis()) {
            val existing = lastTimer
            if (existing != null && existing.endTimeMs > 0L) {
                endTimeMs = existing.endTimeMs
            }
        }

        val actions = extractNotificationActions(sbn)
        val isNewTimer = timerNotificationKey != sbn.key
        if (isNewTimer && endTimeMs > 0L) {
            timerOriginalDurationMs = (endTimeMs - System.currentTimeMillis()).coerceAtLeast(1000L)
        }
        val event =
            IslandEvent.Timer(
                label = label,
                endTimeMs = endTimeMs,
                originalDurationMs = timerOriginalDurationMs,
                appIcon = icon,
                isPaused = isPaused,
                actions = actions,
                contentIntent = sbn.notification?.contentIntent,
            )
        timerNotificationKey = sbn.key
        lastTimer = event
        val isFiring = sbn.notification?.channelId?.contains("firing", ignoreCase = true) == true
        if (isFiring) timerDismissedKey = null
        if (sbn.key != timerDismissedKey) {
            _timerEvent.value = event
            onTimerEvent?.invoke(event)
        }

        timerJob?.cancel()
        if (endTimeMs > 0L && !isPaused) {
            val remainingMs = endTimeMs - System.currentTimeMillis()
            timerJob =
                applicationScope.launch {
                    delay((remainingMs + 3_000L).coerceAtLeast(3_000L))
                    // Expired: the dismissal ends with this run of the timer.
                    timerDismissedKey = null
                    lastTimer = null
                    _timerEvent.value = null
                }
        }
    }

    private fun handleStopwatch(
        sbn: StatusBarNotification,
        extras: Bundle,
        actionLabels: List<String> = emptyList(),
        actionIntents: List<String> = emptyList(),
    ) {
        val label = extras.getText("android.title") ?: ""
        val icon = appIcon(sbn.packageName)

        val hasPauseIntent = actionIntents.any { it == DeskClockActions.PAUSE_STOPWATCH }
        val hasStartIntent = actionIntents.any { it == DeskClockActions.START_STOPWATCH }
        val hasLapIntent = actionIntents.any { it == DeskClockActions.LAP_STOPWATCH }
        val isRunning = when {
            hasPauseIntent || hasLapIntent -> true
            hasStartIntent -> false
            else -> actionLabels.any { it.contains("pause") || it.contains("lap") }
        }

        var startTimeMs = System.currentTimeMillis()
        val chronoBase = extractChronometerBase(sbn)
        if (chronoBase > 0L) {
            val elapsed = SystemClock.elapsedRealtime() - chronoBase
            if (elapsed > 0L) startTimeMs = System.currentTimeMillis() - elapsed
        }

        val actions = extractNotificationActions(sbn)
        val event =
            IslandEvent.Stopwatch(
                label = label,
                startTimeMs = startTimeMs,
                isRunning = isRunning,
                appIcon = icon,
                actions = actions,
                contentIntent = sbn.notification?.contentIntent,
            )
        stopwatchNotificationKey = sbn.key
        if (sbn.key != stopwatchDismissedKey) _stopwatchEvent.value = event
    }

    private fun extractChronometerBase(sbn: StatusBarNotification): Long {
        try {
            val rv = sbn.notification.contentView ?: sbn.notification.bigContentView ?: return 0L
            val pkgCtx =
                packageContextCache.get(sbn.packageName)
                    ?: context.createPackageContext(sbn.packageName, Context.CONTEXT_RESTRICTED)
                        .also { packageContextCache.put(sbn.packageName, it) }
            val container = FrameLayout(context)
            val inflated = rv.apply(pkgCtx, container) ?: return 0L
            return findChronometer(inflated)?.base ?: 0L
        } catch (e: Exception) {
            Log.w(TAG, "Failed to extract chronometer base from ${sbn.packageName}", e)
            return 0L
        }
    }

    private fun findChronometer(view: View): Chronometer? {
        if (view is Chronometer) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findChronometer(view.getChildAt(i))?.let {
                    return it
                }
            }
        }
        return null
    }

    private fun extractNotificationActions(
        sbn: StatusBarNotification
    ): List<IslandEvent.NotificationAction> {
        return sbn.notification
            ?.actions
            ?.filter { a -> a.remoteInputs.isNullOrEmpty() && a.actionIntent != null }
            ?.take(3)
            ?.mapNotNull { a ->
                a.title?.let { IslandEvent.NotificationAction(label = it, action = a) }
            } ?: emptyList()
    }

    private fun handleAlarm(sbn: StatusBarNotification, extras: Bundle) {
        val label = extras.getText("android.title") ?: context.getString(R.string.ax_dynamic_bar_alarm)
        val isRinging = sbn.notification.category == Notification.CATEGORY_ALARM
        val icon = appIcon(sbn.packageName)
        val event =
            IslandEvent.Alarm(
                label = label,
                triggerTimeMs = sbn.notification.`when`,
                isRinging = isRinging,
                appIcon = icon,
                contentIntent = sbn.notification?.contentIntent,
            )
        alarmNotificationKey = sbn.key
        _alarmEvent.value = event
        onAlarmEvent?.invoke(event)
    }

    private fun resolveAppName(packageName: String): String = appLabel(packageName) ?: ""

    private fun appLabel(pkg: String): String? {
        appLabelCache.get(pkg)?.let { return it }
        return try {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                .also { appLabelCache.put(pkg, it) }
        } catch (_: Exception) {
            null
        }
    }

    private fun appIcon(pkg: String): Drawable? {
        appIconCache.get(pkg)?.let { return it }
        return try {
            context.packageManager.getApplicationIcon(pkg).also { appIconCache.put(pkg, it) }
        } catch (_: Exception) {
            null
        }
    }

    /** CallStyle keeps its answer, decline and hang up buttons in extras, not in its actions. */
    private fun callStyleActions(extras: Bundle): List<Notification.Action> =
        listOf(
                Triple(
                    Notification.EXTRA_DECLINE_INTENT,
                    com.android.internal.R.string.call_notification_decline_action,
                    com.android.internal.R.drawable.ic_call_decline,
                ),
                Triple(
                    Notification.EXTRA_HANG_UP_INTENT,
                    com.android.internal.R.string.call_notification_hang_up_action,
                    com.android.internal.R.drawable.ic_call_decline,
                ),
                Triple(
                    Notification.EXTRA_ANSWER_INTENT,
                    com.android.internal.R.string.call_notification_answer_action,
                    com.android.internal.R.drawable.ic_call_answer,
                ),
            )
            .mapNotNull { (key, label, icon) ->
                val intent = extras.getParcelable(key, PendingIntent::class.java)
                    ?: return@mapNotNull null
                Notification.Action.Builder(
                        Icon.createWithResource("android", icon),
                        context.getString(label),
                        intent,
                    )
                    .build()
            }

    private fun handleCallNotification(sbn: StatusBarNotification, extras: Bundle) {
        val callerName = extras.getText("android.title")
        val number = extras.getText("android.text")
        val callerPhoto =
            try {
                sbn.notification?.getLargeIcon()?.loadDrawable(context)
            } catch (_: Exception) {
                null
            }

        val allActions = sbn.notification?.actions ?: emptyArray()
        val byIntent = allActions.associateBy { actionIntentString(it) }
        fun find(names: Set<String>) = names.firstNotNullOfOrNull { byIntent[it] }
        val speaker = callToggle(find(DIALER_SPEAKER_OFF), find(DIALER_SPEAKER_ON))
        val mute = callToggle(find(DIALER_UNMUTE), find(DIALER_MUTE))
        val toggleActions = DIALER_TOGGLES.mapNotNullTo(HashSet()) { byIntent[it] }
        val actions =
            (callStyleActions(extras) + allActions)
                .filter { a -> a.remoteInputs.isNullOrEmpty() && a.actionIntent != null }
                .filter { a -> a !in toggleActions }
                .distinctBy { it.actionIntent }
                .take(3)
                .mapNotNull { a ->
                    a.title?.let { IslandEvent.NotificationAction(label = it, action = a) }
                }

        val androidCallType = extras.getInt(
            Notification.EXTRA_CALL_TYPE,
            Notification.CallStyle.CALL_TYPE_UNKNOWN,
        )
        val callType =
            if (androidCallType == Notification.CallStyle.CALL_TYPE_INCOMING)
                "Phone:incoming"
            else "Phone:active"

        val icon = appIcon(sbn.packageName)

        // The timer starts once the call connects; until then the first-seen time is kept, so
        // updates while ringing or dialling do not reset it.
        val callWhen = sbn.notification?.`when` ?: 0L
        val connected =
            callType == "Phone:active" && extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER)
        val previous = _callEvents.value.firstOrNull { it.sbn.key == sbn.key }
        val callStart =
            when {
                connected && callWhen > 0L -> callWhen
                previous != null && previous.callType == callType &&
                    previous.connected == connected -> previous.callStartTimeMs
                else -> System.currentTimeMillis()
            }

        val event =
            IslandEvent.Call(
                sbn = sbn,
                callerName = callerName,
                number = number,
                appIcon = icon,
                callerPhoto = callerPhoto,
                callType = callType,
                callStartTimeMs = callStart,
                connected = connected,
                actions = actions,
                speaker = speaker,
                mute = mute,
            )

        _callEvents.update { list -> listOf(event) + list.filter { it.sbn.key != sbn.key } }
    }

    private fun actionIconResName(action: Notification.Action, pkg: String): String? {
        val icon = action.getIcon() ?: return null
        val resId = try { icon.resId } catch (_: Exception) { 0 }
        if (resId == 0) return null
        val key = "$pkg:$resId"
        iconResNameCache.get(key)?.let { return it.ifEmpty { null } }
        val name =
            try {
                context.packageManager.getResourcesForApplication(pkg).getResourceEntryName(resId)
            } catch (_: Exception) {
                null
            }
        iconResNameCache.put(key, name ?: "")
        return name
    }

    // The dialer offers the action that leaves the current state, so turnOff means it is on.
    private fun callToggle(
        turnOff: Notification.Action?,
        turnOn: Notification.Action?,
    ): IslandEvent.CallToggle? {
        turnOff?.actionIntent?.let { return IslandEvent.CallToggle(on = true, intent = it) }
        turnOn?.actionIntent?.let { return IslandEvent.CallToggle(on = false, intent = it) }
        return null
    }

    private fun actionIntentString(action: Notification.Action): String? {
        val pi = action.actionIntent ?: return null
        return try {
            pi.intent?.action
        } catch (_: Exception) {
            null
        }
    }

    private fun parseRecorderElapsedMs(extras: Bundle): Long? {
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: return null
        val match = ELAPSED_PATTERN.find(text) ?: return null
        val a = match.groupValues[1].toLongOrNull() ?: return null
        val b = match.groupValues[2].toLongOrNull() ?: return null
        val c = match.groupValues[3].toLongOrNull()
        val secs = if (c != null) a * 3600 + b * 60 + c else a * 60 + b
        return secs * 1000L
    }

    private enum class MaterialIconSet(val patterns: List<String>) {
        Play(listOf("play_arrow", "media_play", "play_circle", "play")),
        Pause(listOf("pause_circle", "media_pause", "pause")),
        Stop(listOf("stop_circle", "media_stop", "stop")),
    }

    private object DeskClockActions {
        private const val PREFIX = "com.android.deskclock.action."
        const val START_TIMER = PREFIX + "START_TIMER"
        const val PAUSE_TIMER = PREFIX + "PAUSE_TIMER"
        const val RESET_TIMER = PREFIX + "RESET_TIMER"
        const val ADD_MINUTE_TIMER = PREFIX + "ADD_MINUTE_TIMER"
        const val SHOW_TIMER = PREFIX + "SHOW_TIMER"
        const val START_STOPWATCH = PREFIX + "START_STOPWATCH"
        const val PAUSE_STOPWATCH = PREFIX + "PAUSE_STOPWATCH"
        const val RESET_STOPWATCH = PREFIX + "RESET_STOPWATCH"
        const val LAP_STOPWATCH = PREFIX + "LAP_STOPWATCH"
        const val SHOW_STOPWATCH = PREFIX + "SHOW_STOPWATCH"
        const val ALARM_SNOOZE = "com.android.deskclock.ALARM_SNOOZE"
        const val ALARM_DISMISS = "com.android.deskclock.ALARM_DISMISS"
    }

    private fun String.matchesMaterial(set: MaterialIconSet): Boolean =
        set.patterns.any { this.contains(it) }

    private fun isPromotable(sbn: StatusBarNotification, extras: Bundle): Boolean {
        val notification = sbn.notification ?: return false

        if (notification.flags and Notification.FLAG_PROMOTED_ONGOING != 0) return true

        return notification.hasPromotableCharacteristics()
    }

    private fun handlePromotedOngoing(sbn: StatusBarNotification, extras: Bundle, pkg: String) {
        if (sbn.key in dismissedPromotedKeys) return
        val shortCritical =
            try {
                sbn.notification?.shortCriticalText?.toString() ?: ""
            } catch (_: Exception) {
                extras.getText("android.shortCriticalText") ?: ""
            }
        val title = extras.getText("android.title") ?: ""
        val text = extras.getText("android.text") ?: ""
        val appName = resolveAppName(pkg)
        val icon = loadNotificationIcon(sbn, pkg)

        val actions = extractNotificationActions(sbn)

        val progressRaw = extras.getInt("android.progress", -1)
        val progressMax = extras.getInt("android.progressMax", 0)
        val indeterminate = extras.getBoolean("android.progressIndeterminate", false)
        val progress =
            if (progressRaw >= 0 && progressMax > 0)
                (progressRaw.toFloat() / progressMax.toFloat()).coerceIn(0f, 1f)
            else -1f

        val event =
            IslandEvent.PromotedOngoing(
                shortText = shortCritical,
                title = title,
                text = text,
                appName = appName,
                appIcon = icon,
                sbn = sbn,
                actions = actions,
                progress = progress,
                isIndeterminate = indeterminate,
            )

        _promotedOngoingEvents.update { list ->
            listOf(event) + list.filter { it.sbn.key != sbn.key }
        }
    }

    /** Hides the ongoing notification until it is removed or stops being ongoing. */
    fun clearPromotedOngoing(key: String) {
        dismissedPromotedKeys.add(key)
        _promotedOngoingEvents.update { list -> list.filter { it.sbn.key != key } }
    }

    fun clearSportsEvent(key: String, team1: String? = null, team2: String? = null) {
        val matching =
            _sportsEvents.value.filter { e ->
                e.key == key ||
                    (team1 != null && team2 != null &&
                        e.team1Name.equals(team1, ignoreCase = true) &&
                        e.team2Name.equals(team2, ignoreCase = true))
            }
        matching.forEach { dismissedSportsKeys.add(it.key) }
        _sportsEvents.update { list -> list.filter { e -> matching.none { it.key == e.key } } }
    }

    /** Hides the current song until a different one is recognized. */
    fun clearNowPlaying() {
        dismissedNowPlayingTitle = _nowPlayingEvent.value?.sbn?.notification?.extras
            ?.getCharSequence("android.title")?.toString()
        _nowPlayingEvent.value = null
    }

    private fun handleNowPlaying(sbn: StatusBarNotification, extras: Bundle) {
        val title = extras.getCharSequence("android.title")?.toString() ?: return
        if (title == dismissedNowPlayingTitle) {
            _nowPlayingEvent.value = null
            return
        }
        dismissedNowPlayingTitle = null
        val byMatch = NOW_PLAYING_BY_PATTERN.find(title)
        val dashParts = if (byMatch == null) title.split(" - ", " – ", limit = 2) else null
        val songTitle: String
        val artist: String
        when {
            byMatch != null -> {
                songTitle = byMatch.groupValues[1].trim()
                artist = byMatch.groupValues[2].trim()
            }
            dashParts != null && dashParts.size == 2 -> {
                songTitle = dashParts[0].trim()
                artist = dashParts[1].trim()
            }
            else -> {
                songTitle = title
                artist = ""
            }
        }

        if (
            _nowPlayingEvent.value?.songTitle != songTitle &&
                ambientIndicationInteractor.isDevicePlayingMedia()
        ) {
            _nowPlayingEvent.value = null
            return
        }

        val allActions = sbn.notification?.actions ?: emptyArray()
        val notifActions = allActions.mapNotNull { a ->
            a.title?.let { IslandEvent.NotificationAction(label = it, action = a) }
        }
        val appIcon = loadNotificationIcon(sbn, sbn.packageName)

        _nowPlayingEvent.value = IslandEvent.NowPlaying(
            songTitle = songTitle,
            artist = artist,
            key = sbn.key,
            sbn = sbn,
            appIcon = appIcon,
            actions = notifActions,
        )
    }

    private fun handleSportsScore(
        sbn: StatusBarNotification,
        extras: Bundle,
        forceCapture: Boolean = false,
    ): Boolean {
        val title = extras.getCharSequence("android.title")?.toString() ?: return false
        val text = extras.getCharSequence("android.text")?.toString() ?: ""

        val allFields = listOf(title.trim(), text.trim())
        val scoreMatch = allFields.firstNotNullOfOrNull { SCORE_PATTERN.find(it) }

        var team1Name: String
        var team2Name: String
        var score1 = ""
        var score2 = ""

        if (scoreMatch != null) {
            team1Name = scoreMatch.groupValues[1].trim()
            score1 = scoreMatch.groupValues[2]
            score2 = scoreMatch.groupValues[3]
            team2Name = scoreMatch.groupValues[4].trim()
                .replace(TRAILING_SEPARATOR, "")
        } else {
            val combined = "$title $text"
            val vsMatch = VS_PATTERN.find(combined)
            if (vsMatch != null) {
                team1Name = vsMatch.groupValues[1].trim()
                    .replace(LEADING_SEPARATOR, "")
                team2Name = vsMatch.groupValues[2].trim()
                    .replace(TRAILING_SEPARATOR, "")
            } else if (forceCapture) {
                val parts = text.split("·", "•", "|", " - ", " – ")
                    .map { it.trim() }.filter { it.isNotEmpty() }
                if (parts.size >= 2) {
                    team1Name = parts[0]
                    team2Name = parts[1]
                } else {
                    team1Name = text.ifEmpty { title }
                    team2Name = ""
                }
            } else {
                return false
            }
        }

        val isOngoing = sbn.isOngoing
        val status = when {
            score1.isNotEmpty() && !isOngoing -> IslandEvent.GameStatus.FINAL
            score1.isNotEmpty() && isOngoing -> IslandEvent.GameStatus.LIVE
            isOngoing -> IslandEvent.GameStatus.PRE_GAME
            else -> IslandEvent.GameStatus.FINAL
        }

        var statusDetail = ""
        if (score1.isNotEmpty()) {
            val shortCritical = try {
                sbn.notification?.shortCriticalText?.toString() ?: ""
            } catch (_: Exception) {
                extras.getText("android.shortCriticalText") ?: ""
            }
            statusDetail = shortCritical
                .replace(score1, "").replace(score2, "")
                .replace("-", "").replace("–", "").replace(":", "")
                .trim()
        }

        val allText = "$title · $text"
        val league = allText.split("·", "•", "|")
            .map { it.trim() }
            .firstOrNull { part ->
                part.length in 2..30 &&
                    !part.any { it.isDigit() } &&
                    part != team1Name && part != team2Name
            } ?: ""

        val commentary = extras.getCharSequence("android.bigText")?.toString()
            ?: extras.getText("android.subText") ?: ""

        val appIcon = loadNotificationIcon(sbn, sbn.packageName)

        val event = IslandEvent.Sports(
            team1Name = team1Name,
            team2Name = team2Name,
            score1 = score1,
            score2 = score2,
            status = status,
            statusDetail = statusDetail,
            league = league,
            commentary = commentary,
            key = sbn.key,
            sbn = sbn,
            appIcon = appIcon,
        )

        if (sbn.key in dismissedSportsKeys) return true

        _sportsEvents.update { list -> listOf(event) + list.filter { it.key != sbn.key } }
        return true
    }

    private fun extractNotificationImage(extras: Bundle, sbn: StatusBarNotification): Drawable? {
        try {
            extras.getParcelable(Notification.EXTRA_PICTURE_ICON, Icon::class.java)
                ?.loadDrawable(context)?.let { return it }
        } catch (_: Exception) {}

        try {
            extras.getParcelable(Notification.EXTRA_PICTURE, Bitmap::class.java)
                ?.let { return BitmapDrawable(context.resources, it) }
        } catch (_: Exception) {}

        if (!sbn.notification.isStyle(Notification.MessagingStyle::class.java)) {
            try {
                sbn.notification?.getLargeIcon()?.loadDrawable(context)?.let { return it }
            } catch (_: Exception) {}
        }

        return null
    }

    private fun loadNotificationIcon(sbn: StatusBarNotification, pkg: String): Drawable? {
        val small = sbn.notification?.smallIcon
        if (small != null && small.type == Icon.TYPE_RESOURCE) {
            val key = "${small.resPackage}:${small.resId}"
            smallIconCache.get(key)?.let { return it }
            val loaded = try { small.loadDrawable(context) } catch (_: Exception) { null }
            if (loaded != null) {
                smallIconCache.put(key, loaded)
                return loaded
            }
        } else if (small != null) {
            try {
                small.loadDrawable(context)?.let { return it }
            } catch (_: Exception) {}
        }
        return appIcon(pkg)
    }

    private fun contentSignature(sbn: StatusBarNotification, extras: Bundle): Long {
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()
        val lastLine = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.lastOrNull()?.toString()
        return 31L * sbn.notification.`when` + Objects.hash(title, text, lastLine)
    }

    private fun isFromSelf(msg: Notification.MessagingStyle.Message, extras: Bundle): Boolean {
        val sender = msg.senderPerson ?: return true   // null sender == the device user
        val self = extras.getParcelable(Notification.EXTRA_MESSAGING_PERSON, Person::class.java)
        return self != null && (
            (self.key != null && self.key == sender.key) ||
                (self.key == null && self.name != null && self.name == sender.name)
        )
    }
}

private fun Bundle.getText(key: String): String? = getCharSequence(key)?.toString()

// AOSP InCallUI and Google Dialer.
private const val INCALLUI = "com.android.incallui."
private const val GOOGLE_DIALER = "com.android.dialer.incall.statusbarnotification.buttonintent"
private val DIALER_SPEAKER_ON =
    setOf("${INCALLUI}ACTION_TURN_ON_SPEAKER", "${GOOGLE_DIALER}SPEAKER_ON")
private val DIALER_SPEAKER_OFF =
    setOf("${INCALLUI}ACTION_TURN_OFF_SPEAKER", "${GOOGLE_DIALER}SPEAKER_OFF")
private val DIALER_MUTE = setOf("${INCALLUI}ACTION_MUTE", "${GOOGLE_DIALER}MUTE")
private val DIALER_UNMUTE = setOf("${INCALLUI}ACTION_UNMUTE", "${GOOGLE_DIALER}UNMUTE")
private val DIALER_TOGGLES = DIALER_SPEAKER_ON + DIALER_SPEAKER_OFF + DIALER_MUTE + DIALER_UNMUTE

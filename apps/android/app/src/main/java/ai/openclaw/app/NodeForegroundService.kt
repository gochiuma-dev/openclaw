package ai.openclaw.app

import ai.openclaw.app.i18n.nativeLocaleChanges
import ai.openclaw.app.i18n.nativeString
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Foreground service that keeps the Android node connection and voice capture visible to the OS. */
class NodeForegroundService : Service() {
  private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
  private var notificationJob: Job? = null
  private var voiceCaptureMode = VoiceCaptureMode.Off
  private var observedRuntime: NodeRuntime? = null
  private var wakeMicrophoneGranted = false

  // What the last startForeground() declared. Status text changes (Connecting…/Connected) only need
  // a notification update; re-entering startForeground() for each one shows up as another FGS start
  // in batterystats and re-evaluates while-in-use permissions every time.
  private var appliedServiceTypes: Int? = null
  private var appliedContent: Pair<String, String>? = null

  override fun onCreate() {
    super.onCreate()
    ensureChannel()
    val initial =
      buildNotification(
        title = nativeString("OpenClaw Node"),
        text = nativeString("Starting…"),
      )
    startForegroundWithTypes(notification = initial, content = nativeString("OpenClaw Node") to nativeString("Starting…"))
    running = this
  }

  private fun observeRuntime(startId: Int) {
    val app = application as NodeApp
    notificationJob?.cancel()
    notificationJob =
      scope.launch {
        val runtime =
          try {
            withContext(Dispatchers.Default) {
              if (!app.nodeServiceStartAllowed) return@withContext null
              app.ensureBackgroundRuntime()
            }
          } catch (err: CancellationException) {
            throw err
          } catch (err: Throwable) {
            Log.e("OpenClawNodeService", "Failed to restore node runtime", err)
            stopSelfResult(startId)
            return@launch
          } ?: return@launch
        observedRuntime = runtime
        if (app.nodeServiceStartAllowed) collectNotificationState(runtime)
      }
  }

  private suspend fun collectNotificationState(runtime: NodeRuntime) {
    // Keep the connection tuple atomic, then split connection and capture work so notification text
    // can update without restarting runtime-owned connection work.
    val notificationStates =
      combine(
        combine(
          runtime.gatewayConnectionDisplay,
          runtime.serverName,
          runtime.voiceCaptureMode,
          runtime.locationMode,
        ) { connection, server, mode, _ ->
          VoiceNotificationBase(
            connection = connection,
            server = server,
            mode = mode,
          )
        },
        combine(
          runtime.micEnabled,
          runtime.micIsListening,
          runtime.talkModeListening,
          runtime.talkModeSpeaking,
          ::VoiceNotificationCapture,
        ),
      ) { base, capture ->
        base to capture
      }
    refreshNotificationOnLocaleChanges(
      // Visibility changes retry a microphone grant that Android refused while backgrounded.
      states = combine(notificationStates, runtime.voiceWakeEnabled, runtime.isForeground) { state, _, _ -> state },
      localeChanges = nativeLocaleChanges,
    ).collect { update ->
      ensureChannelForLocaleRevision(update.localeRevision)
      val (state, capture) = update.state
      voiceCaptureMode = state.mode
      val title =
        when {
          state.connection.isConnected && state.mode == VoiceCaptureMode.TalkMode -> nativeString("OpenClaw Node · Talk")
          state.connection.isConnected -> nativeString("OpenClaw Node · Connected")
          else -> nativeString("OpenClaw Node")
        }
      val displayStatus = gatewayConnectionStatusForDisplay(state.connection.statusText)
      val text =
        (state.server?.let { nativeString("\$status · \$server", displayStatus, it) } ?: displayStatus) +
          voiceNotificationSuffix(
            mode = state.mode,
            manualMicEnabled = capture.micEnabled,
            manualMicListening = capture.micListening,
            talkListening = capture.talkListening,
            talkSpeaking = capture.talkSpeaking,
          )

      startForegroundWithTypes(
        notification = buildNotification(title = title, text = text),
        content = title to text,
      )
    }
  }

  private var channelLocaleRevision: Long? = null

  private fun ensureChannelForLocaleRevision(localeRevision: Long) {
    if (channelLocaleRevision == localeRevision) return
    ensureChannel()
    channelLocaleRevision = localeRevision
  }

  override fun onStartCommand(
    intent: Intent?,
    flags: Int,
    startId: Int,
  ): Int {
    val app = application as NodeApp
    when (intent?.action) {
      ACTION_STOP -> {
        notificationJob?.cancel()
        app.updateNodeServiceIntent(allowStart = false) { stopSelfResult(startId) }
        return START_NOT_STICKY
      }

      ACTION_SET_VOICE_CAPTURE_MODE -> {
        applyVoiceCaptureMode(intent.getStringExtra(EXTRA_VOICE_CAPTURE_MODE).toVoiceCaptureMode())
      }
    }
    if (!app.nodeServiceStartAllowed) {
      // A STOP can lose stopSelfResult to a newer queued start. Let the newest
      // start id close the service instead of leaving a disconnected FGS alive.
      stopSelfResult(startId)
      return START_NOT_STICKY
    }
    // START_STICKY recreates the service in a fresh process and calls this with a null intent.
    observeRuntime(startId)
    // Keep running; connection is managed by NodeRuntime (auto-reconnect + manual).
    return START_STICKY
  }

  /** Re-declares the foreground service types for [mode]; must run on the main thread. */
  private fun applyVoiceCaptureMode(mode: VoiceCaptureMode) {
    voiceCaptureMode = mode
    val title = nativeString("OpenClaw Node")
    val text =
      if (voiceCaptureMode == VoiceCaptureMode.TalkMode) {
        nativeString("Talk mode active")
      } else {
        nativeString("Connected")
      }
    startForegroundWithTypes(notification = buildNotification(title = title, text = text), content = title to text)
  }

  override fun onDestroy() {
    if (running === this) running = null
    scope.cancel()
    observedRuntime?.setVoiceWakeBackgroundListeningAllowed(false)
    observedRuntime = null
    super.onDestroy()
  }

  override fun onBind(intent: Intent?) = null

  private fun ensureChannel() {
    val mgr = getSystemService(NotificationManager::class.java)
    val channel =
      NotificationChannel(
        CHANNEL_ID,
        nativeString("Connection"),
        NotificationManager.IMPORTANCE_LOW,
      ).apply {
        description = nativeString("OpenClaw node connection status")
        setShowBadge(false)
      }
    mgr.createNotificationChannel(channel)
  }

  private fun buildNotification(
    title: String,
    text: String,
  ): Notification {
    val launchPending = mainActivityPendingIntent(this, requestCode = 1)
    val visibleText = text + backgroundLocationNotificationSuffix(isBackgroundLocationActive())

    val stopIntent = Intent(this, NodeForegroundService::class.java).setAction(ACTION_STOP)
    val stopPending =
      PendingIntent.getService(
        this,
        2,
        stopIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    return NotificationCompat
      .Builder(this, CHANNEL_ID)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle(title)
      .setContentText(visibleText)
      .setContentIntent(launchPending)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
      .addAction(0, nativeString("Disconnect"), stopPending)
      .build()
  }

  private fun startForegroundWithTypes(
    notification: Notification,
    content: Pair<String, String>,
  ) {
    val wakeRequested =
      observedRuntime?.let {
        (application as NodeApp).nodeServiceStartAllowed &&
          it.voiceWakeEnabled.value && it.voiceWakeAvailable.value && hasPermission(Manifest.permission.RECORD_AUDIO) &&
          (it.isForeground.value || wakeMicrophoneGranted)
      } == true
    val baseTypes =
      foregroundServiceTypes(
        voiceMode = voiceCaptureMode,
        backgroundLocationActive = isBackgroundLocationActive(),
      )
    val serviceTypes =
      if (wakeRequested) baseTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else baseTypes
    val retryRefusedWakeGrant = wakeRequested && !wakeMicrophoneGranted
    if (shouldOnlyUpdateForegroundNotification(appliedServiceTypes, serviceTypes, retryRefusedWakeGrant)) {
      if (appliedContent != content) {
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
        appliedContent = content
      }
      return
    }
    var wakeGranted = wakeRequested
    try {
      // Refresh while-in-use eligibility even if a sticky service was created in the background.
      if (wakeRequested && !wakeMicrophoneGranted) start(this)
      ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceTypes)
    } catch (err: RuntimeException) {
      if (serviceTypes == baseTypes) throw err
      // A sticky background restart cannot acquire while-in-use microphone permission.
      Log.w("OpenClawNodeService", "Wake microphone service type unavailable", err)
      ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, baseTypes)
      wakeGranted = false
    }
    wakeMicrophoneGranted = wakeGranted
    appliedServiceTypes = serviceTypes
    appliedContent = content
    observedRuntime?.setVoiceWakeBackgroundListeningAllowed(wakeGranted)
  }

  private fun isBackgroundLocationActive(): Boolean {
    if (!SensitiveFeatureConfig.backgroundLocationEnabled) return false
    if ((application as NodeApp).prefs.locationMode.value != LocationMode.Always) return false
    val fineGranted = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
    val coarseGranted = hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
    val backgroundGranted = hasPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    return (fineGranted || coarseGranted) && backgroundGranted
  }

  companion object {
    private const val CHANNEL_ID = "connection"
    private const val NOTIFICATION_ID = 1

    private const val ACTION_STOP = "ai.openclaw.app.action.STOP"
    private const val ACTION_RESUME = "ai.openclaw.app.action.RESUME"
    private const val ACTION_SET_VOICE_CAPTURE_MODE = "ai.openclaw.app.action.SET_VOICE_CAPTURE_MODE"
    private const val EXTRA_VOICE_CAPTURE_MODE = "ai.openclaw.app.extra.VOICE_CAPTURE_MODE"

    private const val TAG = "OpenClawNodeService"

    /** The live instance in this process; lets callers update it without a background-restricted Intent. */
    @Volatile
    private var running: NodeForegroundService? = null

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun start(context: Context) {
      if (!(context.applicationContext as NodeApp).nodeServiceStartAllowed) return
      val intent = Intent(context, NodeForegroundService::class.java)
      startRefusingInBackground("start") { context.startForegroundService(intent) }
    }

    fun stop(context: Context) {
      (context.applicationContext as NodeApp).updateNodeServiceIntent(allowStart = false) {
        context.stopService(Intent(context, NodeForegroundService::class.java))
      }
    }

    internal fun resume(
      context: Context,
      startNow: Boolean,
    ): () -> Boolean =
      (context.applicationContext as NodeApp).updateNodeServiceIntent(allowStart = true) {
        if (startNow) {
          val intent = Intent(context, NodeForegroundService::class.java).setAction(ACTION_RESUME)
          startRefusingInBackground("resume") { context.startForegroundService(intent) }
        }
      }

    /**
     * Callers include background paths (Activity.onStop, relay close, PTT end), where Android refuses
     * startService. A running service is updated in place; a stopped one is only started when the
     * mode needs a microphone, and reads the runtime's mode once it observes it.
     */
    fun setVoiceCaptureMode(
      context: Context,
      mode: VoiceCaptureMode,
    ) {
      if (!(context.applicationContext as NodeApp).nodeServiceStartAllowed) return
      running?.let { service ->
        if (Looper.myLooper() == Looper.getMainLooper()) {
          service.applyVoiceCaptureMode(mode)
        } else {
          mainHandler.post { if (running === service) service.applyVoiceCaptureMode(mode) }
        }
        return
      }
      // Nothing to downgrade, and waking the service just to say Off would fail in the background.
      if (mode == VoiceCaptureMode.Off) return
      val intent =
        Intent(context, NodeForegroundService::class.java)
          .setAction(ACTION_SET_VOICE_CAPTURE_MODE)
          .putExtra(EXTRA_VOICE_CAPTURE_MODE, mode.name)
      startRefusingInBackground("set voice capture mode ${mode.name}") {
        if (mode == VoiceCaptureMode.TalkMode) {
          // Microphone foreground service type must be declared before Talk capture starts.
          ContextCompat.startForegroundService(context, intent)
        } else {
          context.startService(intent)
        }
      }
    }

    // BackgroundServiceStartNotAllowedException and ForegroundServiceStartNotAllowedException are
    // IllegalStateExceptions. The next foreground start (MainActivity) brings the service back and it
    // re-reads runtime state, so a refused start only delays the notification.
    private inline fun startRefusingInBackground(
      what: String,
      start: () -> Unit,
    ): Boolean =
      try {
        start()
        true
      } catch (err: IllegalStateException) {
        Log.w(TAG, "Android refused to $what NodeForegroundService from the background", err)
        false
      }
  }
}

/**
 * True when the service is already foreground with the same declared types, so only the visible
 * notification may need to change. A refused microphone grant is retried by a full start.
 */
internal fun shouldOnlyUpdateForegroundNotification(
  appliedServiceTypes: Int?,
  requestedServiceTypes: Int,
  retryRefusedWakeGrant: Boolean,
): Boolean = appliedServiceTypes == requestedServiceTypes && !retryRefusedWakeGrant

internal fun foregroundServiceTypes(
  voiceMode: VoiceCaptureMode,
  backgroundLocationActive: Boolean,
): Int {
  var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
  if (voiceMode != VoiceCaptureMode.Off) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
  if (backgroundLocationActive) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
  return types
}

internal fun backgroundLocationNotificationSuffix(active: Boolean): String =
  if (active) {
    nativeString(" · Location: Always")
  } else {
    ""
  }

internal fun voiceNotificationSuffix(
  mode: VoiceCaptureMode,
  manualMicEnabled: Boolean,
  manualMicListening: Boolean,
  talkListening: Boolean,
  talkSpeaking: Boolean,
): String =
  when (mode) {
    VoiceCaptureMode.TalkMode -> {
      when {
        talkSpeaking -> nativeString(" · Talk: Speaking")
        talkListening -> nativeString(" · Talk: Listening")
        else -> nativeString(" · Talk: On")
      }
    }

    VoiceCaptureMode.ManualMic -> {
      when {
        !manualMicEnabled -> ""
        manualMicListening -> nativeString(" · Mic: Listening")
        else -> nativeString(" · Mic: Pending")
      }
    }

    VoiceCaptureMode.Off -> {
      ""
    }
  }

private fun String?.toVoiceCaptureMode(): VoiceCaptureMode =
  VoiceCaptureMode.entries.firstOrNull {
    it.name == this
  } ?: VoiceCaptureMode.Off

private data class VoiceNotificationBase(
  val connection: GatewayConnectionDisplay,
  val server: String?,
  val mode: VoiceCaptureMode,
)

private data class VoiceNotificationCapture(
  val micEnabled: Boolean,
  val micListening: Boolean,
  val talkListening: Boolean,
  val talkSpeaking: Boolean,
)

/** Re-emits stable runtime state when app-owned notification copy changes locale. */
internal data class LocaleAwareNotificationState<T>(
  val state: T,
  val localeRevision: Long,
)

internal fun <T> refreshNotificationOnLocaleChanges(
  states: Flow<T>,
  localeChanges: Flow<Long>,
): Flow<LocaleAwareNotificationState<T>> =
  combine(states, localeChanges) { state, localeRevision ->
    LocaleAwareNotificationState(state = state, localeRevision = localeRevision)
  }

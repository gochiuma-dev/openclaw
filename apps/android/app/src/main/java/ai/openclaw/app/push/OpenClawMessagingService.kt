package ai.openclaw.app.push

import ai.openclaw.app.NodeApp
import ai.openclaw.app.NodeForegroundService
import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/** fork: receives Gateway wakes and token rotations from FCM. */
class OpenClawMessagingService : FirebaseMessagingService() {
  override fun onNewToken(token: String) {
    // Re-register on the live node connection; otherwise the next connect registers it.
    (application as? NodeApp)?.peekRuntime()?.registerPushTokenIfConnected()
  }

  override fun onMessageReceived(message: RemoteMessage) {
    val type = message.data["type"]
    if (type != "wake") return
    val reason = message.data["reason"].orEmpty()
    Log.i(TAG, "wake received reason=$reason priority=${message.priority}")
    val app = application as? NodeApp ?: return
    // The user's Disconnect keeps the node offline; a push must not override it.
    if (!app.nodeServiceStartAllowed) return
    // A high-priority message may start a foreground service from the background.
    NodeForegroundService.start(this)
    app.ensureBackgroundRuntime().handlePushWake(reason)
  }

  private companion object {
    const val TAG = "OpenClaw/FcmPush"
  }
}

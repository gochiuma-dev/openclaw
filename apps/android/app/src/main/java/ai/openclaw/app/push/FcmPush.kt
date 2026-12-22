package ai.openclaw.app.push

import ai.openclaw.app.BuildConfig
import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.coroutines.resume

/**
 * fork: Firebase Cloud Messaging wakes for the node.
 *
 * The Gateway reaches a disconnected node by sending a high-priority data message
 * (`{"type":"wake"}`); [OpenClawMessagingService] then restores the node connection. The node
 * registers its token with the `push.fcm.register` node event after every connect.
 * Firebase is initialized from BuildConfig instead of google-services.json so the public fork
 * repository carries no project configuration; an unconfigured build simply has no push.
 */
internal object FcmPush {
  const val REGISTER_EVENT = "push.fcm.register"
  private const val TAG = "OpenClaw/FcmPush"

  val isConfigured: Boolean
    get() =
      BuildConfig.FCM_APP_ID.isNotBlank() &&
        BuildConfig.FCM_API_KEY.isNotBlank() &&
        BuildConfig.FCM_PROJECT_ID.isNotBlank() &&
        BuildConfig.FCM_SENDER_ID.isNotBlank()

  val projectId: String get() = BuildConfig.FCM_PROJECT_ID

  /** Initializes the default FirebaseApp once; returns false when push is not configured. */
  fun ensureInitialized(context: Context): Boolean {
    if (!isConfigured) return false
    return try {
      if (FirebaseApp.getApps(context).isEmpty()) {
        FirebaseApp.initializeApp(
          context.applicationContext,
          FirebaseOptions
            .Builder()
            .setApplicationId(BuildConfig.FCM_APP_ID)
            .setApiKey(BuildConfig.FCM_API_KEY)
            .setProjectId(BuildConfig.FCM_PROJECT_ID)
            .setGcmSenderId(BuildConfig.FCM_SENDER_ID)
            .build(),
        )
      }
      true
    } catch (err: Throwable) {
      Log.w(TAG, "Firebase init failed: ${err.message ?: err::class.java.simpleName}")
      false
    }
  }

  /** Current registration token, or null when push is unavailable (no Play services, offline). */
  suspend fun currentToken(context: Context): String? {
    if (!ensureInitialized(context)) return null
    return suspendCancellableCoroutine { cont ->
      try {
        FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
          val token = if (task.isSuccessful) task.result?.trim()?.takeIf { it.isNotEmpty() } else null
          if (!task.isSuccessful) {
            Log.w(TAG, "FCM token unavailable: ${task.exception?.message ?: "unknown"}")
          }
          if (cont.isActive) cont.resume(token)
        }
      } catch (err: Throwable) {
        Log.w(TAG, "FCM token request failed: ${err.message ?: err::class.java.simpleName}")
        if (cont.isActive) cont.resume(null)
      }
    }
  }

  fun registrationPayload(token: String): String =
    buildJsonObject {
      put("token", JsonPrimitive(token))
      put("projectId", JsonPrimitive(projectId))
    }.toString()
}

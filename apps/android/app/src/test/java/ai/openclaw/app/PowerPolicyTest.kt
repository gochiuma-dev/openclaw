package ai.openclaw.app

import android.content.pm.ServiceInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerPolicyTest {
  @Test
  fun unchangedServiceTypesOnlyUpdateTheNotification() {
    val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
    assertTrue(shouldOnlyUpdateForegroundNotification(types, types, retryRefusedWakeGrant = false))
  }

  @Test
  fun firstStartTypeChangeOrRefusedMicrophoneRestartsForeground() {
    val base = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
    val mic = base or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    assertFalse(shouldOnlyUpdateForegroundNotification(null, base, retryRefusedWakeGrant = false))
    assertFalse(shouldOnlyUpdateForegroundNotification(base, mic, retryRefusedWakeGrant = false))
    assertFalse(shouldOnlyUpdateForegroundNotification(mic, mic, retryRefusedWakeGrant = true))
  }
}

package ai.openclaw.app

import android.content.pm.ServiceInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerPolicyTest {
  @Test
  fun connectedGatewayDoesNotBrowseInBackgroundOrForeground() {
    assertFalse(gatewayDiscoveryShouldRun(foreground = false, connected = true, uiRequested = false, burstActive = false))
    assertFalse(gatewayDiscoveryShouldRun(foreground = true, connected = true, uiRequested = false, burstActive = false))
    // A post-drop burst that outlives a quick reconnect must not keep browsing.
    assertFalse(gatewayDiscoveryShouldRun(foreground = false, connected = true, uiRequested = false, burstActive = true))
  }

  @Test
  fun visiblePickerBrowsesEvenWhenConnected() {
    assertTrue(gatewayDiscoveryShouldRun(foreground = true, connected = true, uiRequested = true, burstActive = false))
  }

  @Test
  fun disconnectedAppBrowsesWhileVisibleOrDuringABurstOnly() {
    assertTrue(gatewayDiscoveryShouldRun(foreground = true, connected = false, uiRequested = false, burstActive = false))
    assertTrue(gatewayDiscoveryShouldRun(foreground = false, connected = false, uiRequested = false, burstActive = true))
    assertFalse(gatewayDiscoveryShouldRun(foreground = false, connected = false, uiRequested = false, burstActive = false))
  }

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

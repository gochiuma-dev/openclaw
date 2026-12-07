package ai.openclaw.app.gateway

import ai.openclaw.app.BuildConfig
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Debug-build histogram of inbound gateway events, logged every [REPORT_INTERVAL_MS].
 *
 * Radio cost tracks packet count, not bytes: a stream of small events keeps Wi-Fi and the modem
 * out of their low-power states. `adb logcat -s OpenClaw/GatewayTraffic` shows which events
 * dominate so their senders can be throttled. Release builds skip all bookkeeping.
 */
internal object GatewayTrafficStats {
  private const val TAG = "OpenClaw/GatewayTraffic"
  private const val REPORT_INTERVAL_MS = 10 * 60_000L

  private val counts = ConcurrentHashMap<String, AtomicLong>()
  private val windowStartNanos = AtomicLong(System.nanoTime())

  fun recordEvent(event: String) {
    if (!BuildConfig.DEBUG) return
    counts.computeIfAbsent(event) { AtomicLong() }.incrementAndGet()
    val start = windowStartNanos.get()
    val now = System.nanoTime()
    if ((now - start) / 1_000_000L < REPORT_INTERVAL_MS) return
    if (!windowStartNanos.compareAndSet(start, now)) return
    val snapshot =
      counts
        .mapValues { (_, count) -> count.getAndSet(0L) }
        .filterValues { it > 0L }
        .entries
        .sortedByDescending { it.value }
    val total = snapshot.sumOf { it.value }
    val minutes = (now - start) / 60_000_000_000L
    Log.i(TAG, "events in last ${minutes}m: total=$total " + snapshot.joinToString { "${it.key}=${it.value}" })
  }
}

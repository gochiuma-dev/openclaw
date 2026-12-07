package ai.openclaw.app.gateway

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.CancellationSignal
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.xbill.DNS.AAAARecord
import org.xbill.DNS.ARecord
import org.xbill.DNS.DClass
import org.xbill.DNS.ExtendedResolver
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.PTRRecord
import org.xbill.DNS.Rcode
import org.xbill.DNS.Record
import org.xbill.DNS.Resolver
import org.xbill.DNS.SRVRecord
import org.xbill.DNS.Section
import org.xbill.DNS.SimpleResolver
import org.xbill.DNS.TXTRecord
import org.xbill.DNS.TextParseException
import org.xbill.DNS.Type
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private fun createDnsResolver(context: Context): DnsResolver =
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
    createContextDnsResolver(context)
  } else {
    createLegacyDnsResolver()
  }

@RequiresApi(Build.VERSION_CODES.CINNAMON_BUN)
private fun createContextDnsResolver(context: Context): DnsResolver = DnsResolver(context, null)

@Suppress("DEPRECATION")
private fun createLegacyDnsResolver(): DnsResolver = DnsResolver.getInstance()

/**
 * Watches local DNS-SD and optional wide-area DNS-SD for reachable OpenClaw gateways.
 *
 * Discovery is demand-driven: nothing is browsed until [setActive] turns it on, and turning it off
 * stops the NSD browse, releases every per-service resolution, and ends wide-area polling. An NSD
 * browse keeps the platform's mDNS sockets and Wi-Fi multicast lock alive and queries every ~20s,
 * so leaving it running for the process lifetime costs radio wakeups even while a gateway is
 * already connected.
 */
class GatewayDiscovery(
  context: Context,
  private val scope: CoroutineScope,
  /** Called when the default network changes; lets the owner open a short discovery window. */
  private val onActiveNetworkChanged: () -> Unit = {},
) {
  private val nsd = context.getSystemService(NsdManager::class.java)
  private val connectivity = context.getSystemService(ConnectivityManager::class.java)
  private val dns = createDnsResolver(context)
  private val serviceType = "_openclaw-gw._tcp."
  private val wideAreaDomain = System.getenv("OPENCLAW_WIDE_AREA_DOMAIN")
  private val logTag = "OpenClaw/GatewayDiscovery"

  private val discoveryLock = Any()
  private val localById = mutableMapOf<String, GatewayEndpoint>()
  private val unicastById = mutableMapOf<String, GatewayEndpoint>()
  private val _gateways = MutableStateFlow<List<GatewayEndpoint>>(emptyList())

  /** Current discovered gateway list, merged from local DNS-SD and optional wide-area DNS-SD. */
  val gateways: StateFlow<List<GatewayEndpoint>> = _gateways.asStateFlow()

  private val dnsExecutor: Executor = Executors.newCachedThreadPool()
  private val serviceInfoExecutor = context.mainExecutor
  private val availableNetworks = ConcurrentHashMap.newKeySet<Network>()
  private val serviceInfoCallbacks = mutableMapOf<String, Any>()

  // Legacy NSD callbacks share one handler and one resolve slot, which only a terminal callback releases.
  private val legacyResolutions = ArrayDeque<LegacyResolution>()

  // Guarded by discoveryLock.
  private var active = false
  private var localListener: NsdManager.DiscoveryListener? = null
  private var localDiscoveryNetwork: Network? = null
  private var unicastJob: Job? = null
  private var networkRestartJob: Job? = null
  private var lastDefaultNetwork: Network? = null

  private val networkCallback =
    object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) {
        availableNetworks.add(network)
        onNetworksChanged()
      }

      override fun onLost(network: Network) {
        availableNetworks.remove(network)
        onNetworksChanged()
      }
    }

  /** True while an NSD browse (and wide-area polling, if configured) is running. */
  val isActive: Boolean
    get() = synchronized(discoveryLock) { active }

  init {
    startNetworkTracking()
  }

  /**
   * Starts or stops discovery. Idempotent; safe from any thread. Stopping keeps the last resolved
   * endpoints so a known gateway stays selectable, but releases every OS-side mDNS registration.
   */
  fun setActive(value: Boolean) {
    synchronized(discoveryLock) {
      if (active == value) return
      active = value
      if (value) {
        startLocalDiscoveryLocked()
        if (!wideAreaDomain.isNullOrBlank()) startUnicastDiscovery(wideAreaDomain)
      } else {
        networkRestartJob?.cancel()
        networkRestartJob = null
        stopLocalDiscoveryLocked()
        unicastJob?.cancel()
        unicastJob = null
      }
    }
  }

  private fun onNetworksChanged() {
    val current = connectivity?.activeNetwork
    val changed =
      synchronized(discoveryLock) {
        if (current == lastDefaultNetwork) return
        lastDefaultNetwork = current
        if (active) scheduleNetworkRestartLocked()
        true
      }
    if (changed) {
      try {
        onActiveNetworkChanged()
      } catch (err: Throwable) {
        Log.w(logTag, "network change callback threw: ${err.message ?: err::class.java.simpleName}")
      }
    }
  }

  private fun scheduleNetworkRestartLocked() {
    networkRestartJob?.cancel()
    // Network callbacks arrive in bursts (lost + available + capabilities); restart once they settle.
    networkRestartJob =
      scope.launch {
        delay(NETWORK_RESTART_SETTLE_MS)
        synchronized(discoveryLock) {
          if (!active) return@synchronized
          if (localListener != null && localDiscoveryNetwork == connectivity?.activeNetwork) return@synchronized
          // The browse is bound to sockets on the old network; stop it before browsing the new one so
          // the platform does not keep polling a closed per-network socket.
          stopLocalDiscoveryLocked()
          updateDiscoveryLocked { localById.clear() }
          startLocalDiscoveryLocked()
        }
      }
  }

  private fun startNetworkTracking() {
    val cm = connectivity ?: return
    cm.activeNetwork?.let(availableNetworks::add)
    lastDefaultNetwork = cm.activeNetwork
    try {
      // Track app-visible networks, including VPNs, so wide-area DNS can prefer split-DNS
      // answers even when Android's active network is not the VPN.
      cm.registerNetworkCallback(gatewayNetworkRequest(), networkCallback)
    } catch (_: Throwable) {
      // ignore (best-effort)
    }
  }

  private fun newDiscoveryListener(): NsdManager.DiscoveryListener =
    object : NsdManager.DiscoveryListener {
      override fun onStartDiscoveryFailed(
        serviceType: String,
        errorCode: Int,
      ) {
        // A failed start never registered; forget it so the next activation can retry.
        synchronized(discoveryLock) { if (localListener === this) localListener = null }
        Log.w(logTag, "mDNS discovery failed to start: $errorCode")
      }

      override fun onStopDiscoveryFailed(
        serviceType: String,
        errorCode: Int,
      ) {
        Log.w(logTag, "mDNS discovery failed to stop: $errorCode")
      }

      override fun onDiscoveryStarted(serviceType: String) {}

      override fun onDiscoveryStopped(serviceType: String) {}

      override fun onServiceFound(serviceInfo: NsdServiceInfo) {
        if (serviceInfo.serviceType != this@GatewayDiscovery.serviceType) return
        updateDiscovery {
          // Callbacks from a stopped browse may still be queued on the NSD handler.
          if (localListener === this) resolve(serviceInfo)
        }
      }

      override fun onServiceLost(serviceInfo: NsdServiceInfo) =
        updateDiscovery {
          if (localListener !== this) return@updateDiscovery
          val serviceName = BonjourEscapes.decode(serviceInfo.serviceName)
          val id = stableId(serviceName, "local.")
          localById.remove(id)
          unregisterServiceInfoCallback(id)
        }
    }

  private fun startLocalDiscoveryLocked() {
    if (localListener != null) return
    // A listener object cannot be registered twice; each browse gets a fresh one.
    val listener = newDiscoveryListener()
    localListener = listener
    localDiscoveryNetwork = connectivity?.activeNetwork
    try {
      nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
    } catch (err: Throwable) {
      if (localListener === listener) localListener = null
      Log.w(logTag, "mDNS discovery start threw: ${err.message ?: err::class.java.simpleName}")
    }
  }

  private fun stopLocalDiscoveryLocked() {
    val listener = localListener ?: return
    localListener = null
    localDiscoveryNetwork = null
    try {
      nsd.stopServiceDiscovery(listener)
    } catch (_: Throwable) {
      // Not registered (start failed or already stopped by the platform).
    }
    // Per-service callbacks keep their own mDNS queries running; release them with the browse.
    serviceInfoCallbacks.keys.toList().forEach(::unregisterServiceInfoCallback)
  }

  private fun startUnicastDiscovery(domain: String) {
    unicastJob?.cancel()
    unicastJob =
      scope.launch(Dispatchers.IO) {
        while (true) {
          try {
            refreshUnicast(domain)
          } catch (err: kotlinx.coroutines.CancellationException) {
            throw err
          } catch (_: Throwable) {
            // ignore (best-effort)
          }
          delay(UNICAST_REFRESH_INTERVAL_MS)
        }
      }
  }

  private fun resolve(serviceInfo: NsdServiceInfo) {
    val id = stableId(BonjourEscapes.decode(serviceInfo.serviceName), "local.")
    if (serviceInfoCallbacks.containsKey(id)) return
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      // Android 14+ streams service updates; older releases require one-shot resolve calls.
      resolveWithServiceInfoCallback(id, serviceInfo)
    } else {
      val resolution = LegacyResolution(id, serviceInfo)
      serviceInfoCallbacks[id] = resolution
      legacyResolutions.addLast(resolution)
      if (legacyResolutions.size == 1) startNextLegacyResolution()
    }
  }

  @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
  private fun resolveWithServiceInfoCallback(
    id: String,
    serviceInfo: NsdServiceInfo,
  ) {
    val callback =
      object : NsdManager.ServiceInfoCallback {
        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = updateDiscovery { serviceInfoCallbacks.remove(id, this) }

        override fun onServiceInfoCallbackUnregistered() = updateDiscovery { serviceInfoCallbacks.remove(id, this) }

        override fun onServiceLost() =
          updateDiscovery {
            if (serviceInfoCallbacks[id] === this) localById.remove(id)
          }

        override fun onServiceUpdated(serviceInfo: NsdServiceInfo) =
          updateDiscovery {
            // Unregister does not cancel callbacks that Android already handed to the executor.
            if (serviceInfoCallbacks[id] === this) upsertResolvedService(serviceInfo)
          }
      }

    serviceInfoCallbacks[id] = callback
    try {
      // A serial executor preserves update/loss order within the same live registration.
      nsd.registerServiceInfoCallback(serviceInfo, serviceInfoExecutor, callback)
    } catch (_: Throwable) {
      serviceInfoCallbacks.remove(id, callback)
    }
  }

  private fun unregisterServiceInfoCallback(id: String) {
    val callback = serviceInfoCallbacks.remove(id) ?: return
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      // A lost active service still occupies the OS slot; queued services can be discarded immediately.
      if (callback !== legacyResolutions.firstOrNull()) legacyResolutions.remove(callback as LegacyResolution)
      return
    }
    try {
      nsd.unregisterServiceInfoCallback(callback as NsdManager.ServiceInfoCallback)
    } catch (_: Throwable) {
      // ignore (best-effort)
    }
  }

  @Suppress("DEPRECATION")
  private fun startNextLegacyResolution() {
    while (legacyResolutions.isNotEmpty()) {
      val next = legacyResolutions.first()
      try {
        nsd.resolveService(next.serviceInfo, next)
        return
      } catch (_: Exception) {
        serviceInfoCallbacks.remove(next.id, next)
        legacyResolutions.removeFirst()
      }
    }
  }

  private inner class LegacyResolution(
    val id: String,
    val serviceInfo: NsdServiceInfo,
  ) : NsdManager.ResolveListener {
    override fun onResolveFailed(
      serviceInfo: NsdServiceInfo,
      errorCode: Int,
    ) {
      finish(null)
    }

    override fun onServiceResolved(resolved: NsdServiceInfo) {
      finish(resolved)
    }

    private fun finish(resolved: NsdServiceInfo?) =
      updateDiscovery {
        // Loss/rediscovery may replace this identity while the old OS request is still completing.
        if (serviceInfoCallbacks.remove(id, this) && resolved != null) upsertResolvedService(resolved)
        legacyResolutions.removeFirst()
        startNextLegacyResolution()
      }
  }

  private fun upsertResolvedService(resolved: NsdServiceInfo) {
    val host = resolvedHostAddress(resolved) ?: return
    val port = resolved.port
    if (port <= 0) return

    // Local NSD gives the socket host/port; TXT ports are retained as gateway metadata only.
    val endpoint = discoveredEndpoint(BonjourEscapes.decode(resolved.serviceName), "local.", host, port) { txt(resolved, it) }
    localById[endpoint.stableId] = endpoint
  }

  private fun discoveredEndpoint(
    serviceName: String,
    domain: String,
    host: String,
    port: Int,
    readTxt: (String) -> String?,
  ): GatewayEndpoint =
    GatewayEndpoint(
      stableId = stableId(serviceName, domain),
      name = readTxt("displayName") ?: serviceName,
      host = host,
      port = port,
      lanHost = readTxt("lanHost"),
      tailnetDns = readTxt("tailnetDns"),
      gatewayPort = readTxt("gatewayPort")?.toIntOrNull(),
      tlsEnabled = parseTxtBool(readTxt("gatewayTls")),
      tlsFingerprintSha256 = readTxt("gatewayTlsSha256"),
    )

  private fun resolvedHostAddress(resolved: NsdServiceInfo): String? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      return resolved.hostAddresses.firstOrNull { it.hostAddress?.contains('%') == false }?.hostAddress
    }
    return legacyHostAddress(resolved)
  }

  private fun legacyHostAddress(resolved: NsdServiceInfo): String? =
    try {
      val host = NsdServiceInfo::class.java.getMethod("getHost").invoke(resolved) as? InetAddress
      host?.hostAddress
    } catch (_: Throwable) {
      null
    }

  private fun updateDiscovery(update: () -> Unit) {
    // Registration authority, endpoint mutations and publication are one transition across all producers.
    synchronized(discoveryLock) { updateDiscoveryLocked(update) }
  }

  private fun updateDiscoveryLocked(update: () -> Unit) {
    update()
    _gateways.value =
      // Merge local and wide-area results deterministically for stable UI selection.
      (localById.values + unicastById.values).sortedBy { it.name.lowercase() }
  }

  private fun stableId(
    serviceName: String,
    domain: String,
  ): String = "$serviceType|$domain|${normalizeName(serviceName)}"

  private companion object {
    const val NETWORK_RESTART_SETTLE_MS = 1_500L
    const val UNICAST_REFRESH_INTERVAL_MS = 15_000L
  }

  private fun normalizeName(raw: String): String = raw.trim().split(Regex("\\s+")).joinToString(" ")

  private fun txt(
    info: NsdServiceInfo,
    key: String,
  ): String? {
    val bytes = info.attributes[key] ?: return null
    return String(bytes, Charsets.UTF_8).trim().ifEmpty { null }
  }

  private fun parseTxtBool(value: String?): Boolean {
    val raw = value?.trim()?.lowercase() ?: return false
    return raw == "1" || raw == "true" || raw == "yes"
  }

  private suspend fun refreshUnicast(domain: String) {
    val ptrName = "${serviceType}$domain"
    val ptrMsg = lookupUnicastMessage(ptrName, Type.PTR) ?: return
    val ptrRecords = records(ptrMsg, Section.ANSWER).mapNotNull { it as? PTRRecord }

    val next = LinkedHashMap<String, GatewayEndpoint>()
    for (ptr in ptrRecords) {
      val instanceFqdn = ptr.target.toString()
      var srvMessage: Message? = null
      val srv =
        recordByName(ptrMsg, instanceFqdn, Type.SRV) as? SRVRecord
          ?: run {
            val msg = lookupUnicastMessage(instanceFqdn, Type.SRV) ?: return@run null
            srvMessage = msg
            recordByName(msg, instanceFqdn, Type.SRV) as? SRVRecord
          }
          ?: continue
      val port = srv.port
      if (port <= 0) continue

      val targetFqdn = srv.target.toString()
      val host =
        resolveHostFromMessage(ptrMsg, targetFqdn)
          ?: resolveHostFromMessage(srvMessage ?: lookupUnicastMessage(instanceFqdn, Type.SRV), targetFqdn)
          ?: resolveHostUnicast(targetFqdn)
          ?: continue

      // Wide-area DNS-SD may put TXT in additional records; fall back to a direct TXT query.
      val txtFromPtr =
        recordsForName(ptrMsg, Section.ADDITIONAL, instanceFqdn)
          .mapNotNull { it as? TXTRecord }
      val txt =
        if (txtFromPtr.isNotEmpty()) {
          txtFromPtr
        } else {
          val msg = lookupUnicastMessage(instanceFqdn, Type.TXT)
          records(msg, Section.ANSWER).mapNotNull { it as? TXTRecord }
        }
      val instanceName = BonjourEscapes.decode(decodeInstanceName(instanceFqdn, domain))
      val endpoint = discoveredEndpoint(instanceName, domain, host, port) { gatewayDnsTxtValue(txt, it) }
      next[endpoint.stableId] = endpoint
    }

    updateDiscovery {
      unicastById.clear()
      unicastById.putAll(next)
    }

    if (next.isEmpty()) {
      Log.d(
        logTag,
        "wide-area discovery: 0 results for $ptrName (rcode=${Rcode.string(ptrMsg.header.rcode)})",
      )
    }
  }

  private fun decodeInstanceName(
    instanceFqdn: String,
    domain: String,
  ): String {
    val suffix = "${serviceType}$domain"
    val withoutSuffix =
      if (instanceFqdn.endsWith(suffix)) {
        instanceFqdn.removeSuffix(suffix)
      } else {
        instanceFqdn.substringBefore(serviceType)
      }
    return normalizeName(withoutSuffix.removeSuffix("."))
  }

  private suspend fun lookupUnicastMessage(
    name: String,
    type: Int,
  ): Message? {
    val query =
      try {
        Message.newQuery(
          org.xbill.DNS.Record.newRecord(
            Name.fromString(name),
            type,
            DClass.IN,
          ),
        )
      } catch (_: TextParseException) {
        return null
      }

    val system = queryViaSystemDns(query)
    if (records(system, Section.ANSWER).any { it.type == type }) return system

    // Android's DnsResolver can miss split-DNS answers; retry with dnsjava against network DNS servers.
    val direct = createDirectResolver() ?: return system
    return try {
      val msg = direct.send(query)
      if (records(msg, Section.ANSWER).any { it.type == type }) msg else system
    } catch (_: Throwable) {
      system
    }
  }

  private suspend fun queryViaSystemDns(query: Message): Message? {
    val network = preferredDnsNetwork()
    val bytes =
      try {
        rawQuery(network, query.toWire())
      } catch (_: Throwable) {
        return null
      }

    return try {
      Message(bytes)
    } catch (_: IOException) {
      null
    }
  }

  private fun records(
    msg: Message?,
    section: Int,
  ): List<Record> = msg?.getSection(section).orEmpty()

  private fun keyName(raw: String): String = raw.trim().lowercase()

  private fun recordsForName(
    msg: Message?,
    section: Int,
    fqdn: String,
  ): List<Record> {
    val key = keyName(fqdn)
    return records(msg, section).filter { it.name?.toString()?.let(::keyName) == key }
  }

  private fun recordByName(
    msg: Message,
    fqdn: String,
    type: Int,
  ): Record? =
    recordsForName(msg, Section.ANSWER, fqdn).firstOrNull { it.type == type }
      ?: recordsForName(msg, Section.ADDITIONAL, fqdn).firstOrNull { it.type == type }

  private fun resolveHostFromMessage(
    msg: Message?,
    hostname: String,
  ): String? {
    val additional = recordsForName(msg, Section.ADDITIONAL, hostname)
    val a = additional.mapNotNull { it as? ARecord }.mapNotNull { it.address?.hostAddress }
    val aaaa = additional.mapNotNull { it as? AAAARecord }.mapNotNull { it.address?.hostAddress }
    return a.firstOrNull() ?: aaaa.firstOrNull()
  }

  private fun preferredDnsNetwork(): android.net.Network? {
    val cm = connectivity ?: return null
    // Prefer VPN (Tailscale) when present; otherwise use the active network.
    return preferredVpnNetwork(cm) ?: cm.activeNetwork
  }

  private fun preferredVpnNetwork(cm: ConnectivityManager): Network? =
    trackedNetworks(cm).firstOrNull { network ->
      cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }

  private fun trackedNetworks(cm: ConnectivityManager): List<Network> =
    buildList {
      cm.activeNetwork?.let(::add)
      addAll(availableNetworks)
    }.distinct()

  private fun createDirectResolver(): Resolver? {
    val cm = connectivity ?: return null

    val candidateNetworks =
      buildList {
        // Put VPN DNS first so Tailscale split-horizon names win over public DNS.
        preferredVpnNetwork(cm)?.let(::add)
        cm.activeNetwork?.let(::add)
      }.distinct()

    val servers =
      candidateNetworks
        .asSequence()
        .flatMap { n ->
          cm.getLinkProperties(n)?.dnsServers?.asSequence() ?: emptySequence()
        }.distinctBy { it.hostAddress ?: it.toString() }
        .toList()
    if (servers.isEmpty()) return null

    val resolvers =
      servers.map { address ->
        SimpleResolver(InetSocketAddress(address, 53)).apply { setTimeout(Duration.ofSeconds(3)) }
      }
    return ExtendedResolver(resolvers).apply { setTimeout(Duration.ofSeconds(3)) }
  }

  private suspend fun rawQuery(
    network: android.net.Network?,
    wireQuery: ByteArray,
  ): ByteArray =
    suspendCancellableCoroutine { cont ->
      val signal = CancellationSignal()
      cont.invokeOnCancellation { signal.cancel() }

      dns.rawQuery(
        network,
        wireQuery,
        DnsResolver.FLAG_EMPTY,
        dnsExecutor,
        signal,
        object : DnsResolver.Callback<ByteArray> {
          override fun onAnswer(
            answer: ByteArray,
            rcode: Int,
          ) {
            cont.resume(answer)
          }

          override fun onError(error: DnsResolver.DnsException) {
            cont.resumeWithException(error)
          }
        },
      )
    }

  private suspend fun resolveHostUnicast(hostname: String): String? {
    val a =
      records(lookupUnicastMessage(hostname, Type.A), Section.ANSWER)
        .mapNotNull { it as? ARecord }
        .mapNotNull { it.address?.hostAddress }
    val aaaa =
      records(lookupUnicastMessage(hostname, Type.AAAA), Section.ANSWER)
        .mapNotNull { it as? AAAARecord }
        .mapNotNull { it.address?.hostAddress }

    return a.firstOrNull() ?: aaaa.firstOrNull()
  }
}

internal fun gatewayDnsTxtValue(
  records: List<TXTRecord>,
  key: String,
): String? {
  val prefix = "$key="
  for (record in records) {
    // The default getter escapes DNS presentation text instead of decoding the advertised UTF-8 value.
    val strings: List<String> = record.getStrings(false)
    for (value in strings) {
      val trimmed = value.trim()
      if (trimmed.startsWith(prefix)) return trimmed.removePrefix(prefix).trim().ifEmpty { null }
    }
  }
  return null
}

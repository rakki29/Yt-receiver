package com.linkradar.receiver

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class ReceiverLogEntry(
  val id: Long,
  val timestamp: String,
  val source: String,
  val message: String,
  val isError: Boolean = false,
)

data class ReceiverState(
  val isRunning: Boolean = false,
  val multicastLockHeld: Boolean = false,
  val localIpAddress: String = "0.0.0.0",
  val dialPort: Int = DialHttpServer.DEFAULT_PORT,
  val ssdpPort: Int = SsdpResponder.SSDP_PORT,
  val discoveryResponsesSent: Int = 0,
  val castRequestsHandled: Int = 0,
  val lastVideoId: String? = null,
  val lastCastTimestamp: String? = null,
  val statusMessage: String = "Standby — Press Start to listen on the local network",
  val logs: List<ReceiverLogEntry> = emptyList(),
)

object ReceiverTelemetry {
  private const val MAX_LOG_ENTRIES = 40
  private val _state = MutableStateFlow(ReceiverState())
  val state: StateFlow<ReceiverState> = _state.asStateFlow()

  private var logSequence = 0L
  private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

  fun markServiceStarting(ipAddress: String) {
    _state.update {
      it.copy(
        isRunning = true,
        localIpAddress = ipAddress,
        statusMessage = "Listening on $ipAddress:${it.dialPort} (SSDP :${it.ssdpPort})",
      )
    }
    appendLog("SERVICE", "Cast background service started on $ipAddress")
  }

  fun markServiceStopped() {
    _state.update {
      it.copy(
        isRunning = false,
        multicastLockHeld = false,
        statusMessage = "Standby — Press Start to listen on the local network",
      )
    }
    appendLog("SERVICE", "Cast background service stopped")
  }

  fun setMulticastLockHeld(held: Boolean) {
    _state.update { it.copy(multicastLockHeld = held) }
    appendLog("WIFI", if (held) "MulticastLock acquired" else "MulticastLock released")
  }

  fun updateLocalIp(ipAddress: String) {
    _state.update { current ->
      val status =
        if (current.isRunning) {
          "Listening on $ipAddress:${current.dialPort} (SSDP :${current.ssdpPort})"
        } else {
          current.statusMessage
        }
      current.copy(localIpAddress = ipAddress, statusMessage = status)
    }
  }

  fun recordDiscoveryResponse(remoteHost: String) {
    _state.update { it.copy(discoveryResponsesSent = it.discoveryResponsesSent + 1) }
    appendLog("SSDP", "Responded to M-SEARCH from $remoteHost")
  }

  fun recordCastLaunch(targetLabel: String, launcherDetail: String) {
    val now = synchronized(timeFormat) { timeFormat.format(Date()) }
    _state.update {
      it.copy(
        castRequestsHandled = it.castRequestsHandled + 1,
        lastVideoId = targetLabel,
        lastCastTimestamp = now,
      )
    }
    appendLog("DIAL", "Cast '$targetLabel' -> $launcherDetail")
  }

  fun appendLog(source: String, message: String, isError: Boolean = false) {
    val now = synchronized(timeFormat) { timeFormat.format(Date()) }
    _state.update { current ->
      val entry =
        ReceiverLogEntry(
          id = ++logSequence,
          timestamp = now,
          source = source,
          message = message,
          isError = isError,
        )
      val updatedLogs = (listOf(entry) + current.logs).take(MAX_LOG_ENTRIES)
      current.copy(logs = updatedLogs)
    }
  }
}

object NetworkUtils {
  private val IGNORED_INTERFACE_PREFIXES =
    listOf("lo", "tun", "tap", "ppp", "p2p", "rmnet", "ccmni", "dummy", "docker", "veth", "ap")

  fun resolveLocalIpv4Address(context: Context? = null): String {
    return findActiveNetworkInterfaceAndIp(context)?.second ?: "127.0.0.1"
  }

  fun findActiveNetworkInterfaceAndIp(context: Context? = null): Pair<NetworkInterface, String>? {
    if (context != null) {
      resolveFromConnectivityManager(context)?.let { return it }
    }
    return findAllMulticastIpv4Interfaces().firstOrNull()
  }

  fun findAllMulticastIpv4Interfaces(): List<Pair<NetworkInterface, String>> {
    return try {
      val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
      val candidates = mutableListOf<Pair<NetworkInterface, String>>()
      for (networkInterface in interfaces) {
        if (!networkInterface.isUp || networkInterface.isLoopback || networkInterface.isVirtual) {
          continue
        }
        val nameLower = networkInterface.name.lowercase(Locale.US)
        if (IGNORED_INTERFACE_PREFIXES.any { nameLower.startsWith(it) }) {
          continue
        }
        if (!runCatching { networkInterface.supportsMulticast() }.getOrDefault(true)) {
          continue
        }
        val addresses = Collections.list(networkInterface.inetAddresses)
        for (address in addresses) {
          if (address is Inet4Address && !address.isLoopbackAddress && address.isSiteLocalAddress) {
            val hostAddress = address.hostAddress ?: continue
            candidates.add(networkInterface to hostAddress)
          }
        }
      }
      candidates.sortedBy { (iface, _) ->
        val name = iface.name.lowercase(Locale.US)
        when {
          name.startsWith("wlan") -> 0
          name.startsWith("eth") -> 1
          else -> 2
        }
      }
    } catch (_: Exception) {
      emptyList()
    }
  }

  private fun resolveFromConnectivityManager(context: Context): Pair<NetworkInterface, String>? {
    return try {
      val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        ?: return null
      val networks = cm.allNetworks
      var fallback: Pair<NetworkInterface, String>? = null
      for (network in networks) {
        val caps = cm.getNetworkCapabilities(network) ?: continue
        val isLanTransport =
          caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        if (!isLanTransport) continue

        val linkProps = cm.getLinkProperties(network) ?: continue
        val ifaceName = linkProps.interfaceName ?: continue
        val netIf = NetworkInterface.getByName(ifaceName) ?: continue
        if (!netIf.isUp || netIf.isLoopback) continue

        val ipv4 =
          linkProps.linkAddresses
            .mapNotNull { it.address as? Inet4Address }
            .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
            ?.hostAddress ?: continue

        val pair = netIf to ipv4
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
          return pair
        }
        if (fallback == null) {
          fallback = pair
        }
      }
      fallback
    } catch (_: Exception) {
      null
    }
  }

  fun getStableDeviceUuid(context: Context): String {
    val prefs = context.getSharedPreferences("linkradar_receiver_prefs", Context.MODE_PRIVATE)
    val existing = prefs.getString("device_uuid", null)
    if (!existing.isNullOrBlank()) {
      return existing
    }
    val androidId =
      Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        ?: UUID.randomUUID().toString()
    val generated = UUID.nameUUIDFromBytes("linkradar-$androidId".toByteArray()).toString()
    prefs.edit().putString("device_uuid", generated).apply()
    return generated
  }
}

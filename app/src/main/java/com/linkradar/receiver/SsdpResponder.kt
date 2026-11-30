package com.linkradar.receiver

import android.content.Context
import android.util.Log
import java.io.IOException
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Listens for UPnP/SSDP M-SEARCH multicast discovery packets on 239.255.255.250:1900 and responds
 * with DIAL device description headers so mobile YouTube apps discover Linkradar Receiver.
 */
class SsdpResponder(
  private val deviceUuid: String,
  private val httpPort: Int = DialHttpServer.DEFAULT_PORT,
  private val context: Context? = null,
  private val localIpProvider: () -> String = { NetworkUtils.resolveLocalIpv4Address(context) },
) {
  companion object {
    private const val TAG = "SsdpResponder"
    const val SSDP_MULTICAST_ADDRESS = "239.255.255.250"
    const val SSDP_PORT = 1900
    const val DIAL_SERVICE_TYPE = "urn:dial-multiscreen-org:service:dial:1"
    const val UPNP_ROOT_DEVICE = "upnp:rootdevice"
    const val SSDP_ALL = "ssdp:all"
    private const val SOCKET_TIMEOUT_MS = 3000
    private const val ALIVE_INTERVAL_MS = 25_000L
    private const val RECEIVE_BUFFER_SIZE = 4096
  }

  private val running = AtomicBoolean(false)
  private var socket: MulticastSocket? = null
  private val joinedInterfaces = mutableListOf<NetworkInterface>()
  private var primaryInterface: NetworkInterface? = null
  private var listenerJob: Job? = null
  private var announcerJob: Job? = null

  fun start(scope: CoroutineScope) {
    if (!running.compareAndSet(false, true)) {
      return
    }

    listenerJob =
      scope.launch(Dispatchers.IO) {
        try {
          openMulticastSocket()
          val ifaceName = primaryInterface?.name ?: "default"
          ReceiverTelemetry.appendLog(
            "SSDP",
            "Listening on $SSDP_MULTICAST_ADDRESS:$SSDP_PORT ($ifaceName)",
          )
          listenLoop()
        } catch (e: Exception) {
          if (running.get()) {
            Log.e(TAG, "SSDP listener error", e)
            ReceiverTelemetry.appendLog("SSDP", "Listener error: ${e.message}", isError = true)
          }
        } finally {
          closeSocketSafely()
        }
      }

    announcerJob =
      scope.launch(Dispatchers.IO) {
        delay(800L)
        while (isActive && running.get()) {
          sendNotifyAnnouncement(nts = "ssdp:alive")
          delay(ALIVE_INTERVAL_MS)
        }
      }
  }

  fun stop() {
    if (!running.compareAndSet(true, false)) {
      return
    }
    try {
      sendNotifyAnnouncement(nts = "ssdp:byebye")
    } catch (_: Exception) {
    }
    announcerJob?.cancel()
    listenerJob?.cancel()
    announcerJob = null
    listenerJob = null
    closeSocketSafely()
  }

  fun refreshNetworkBinding(scope: CoroutineScope) {
    if (!running.get()) return
    scope.launch(Dispatchers.IO) {
      try {
        val activeSocket = socket
        if (activeSocket == null || activeSocket.isClosed) {
          stop()
          start(scope)
          return@launch
        }
        val group = InetAddress.getByName(SSDP_MULTICAST_ADDRESS)
        val groupSocketAddr = InetSocketAddress(group, SSDP_PORT)
        val preferred = NetworkUtils.findActiveNetworkInterfaceAndIp(context)?.first ?: return@launch
        if (primaryInterface?.name != preferred.name) {
          primaryInterface = preferred
          runCatching { activeSocket.networkInterface = preferred }
        }
        if (joinedInterfaces.none { it.name == preferred.name }) {
          runCatching {
            activeSocket.joinGroup(groupSocketAddr, preferred)
            joinedInterfaces.add(preferred)
          }
        }
        sendNotifyAnnouncement(nts = "ssdp:alive")
      } catch (e: Exception) {
        Log.w(TAG, "refreshNetworkBinding warning: ${e.message}")
      }
    }
  }

  private fun openMulticastSocket() {
    val group = InetAddress.getByName(SSDP_MULTICAST_ADDRESS)
    val groupSocketAddr = InetSocketAddress(group, SSDP_PORT)

    val multicastSocket =
      MulticastSocket(null).apply {
        reuseAddress = true
        soTimeout = SOCKET_TIMEOUT_MS
        timeToLive = 4
        bind(InetSocketAddress(SSDP_PORT))
      }

    val preferred = NetworkUtils.findActiveNetworkInterfaceAndIp(context)?.first
    val allInterfaces = NetworkUtils.findAllMulticastIpv4Interfaces().map { it.first }
    val targetInterfaces =
      buildList {
        if (preferred != null) add(preferred)
        for (iface in allInterfaces) {
          if (none { it.name == iface.name }) {
            add(iface)
          }
        }
      }

    joinedInterfaces.clear()
    primaryInterface = preferred ?: targetInterfaces.firstOrNull()

    // Bind outgoing multicast/unicast interface explicitly for Wi-Fi/Ethernet
    primaryInterface?.let { activeIf ->
      try {
        multicastSocket.networkInterface = activeIf
      } catch (e: IOException) {
        Log.w(TAG, "setNetworkInterface(${activeIf.name}) failed", e)
      }
    }

    var joinedAny = false
    for (iface in targetInterfaces) {
      try {
        multicastSocket.joinGroup(groupSocketAddr, iface)
        joinedInterfaces.add(iface)
        joinedAny = true
      } catch (e: IOException) {
        Log.w(TAG, "joinGroup failed on ${iface.name}: ${e.message}")
      }
    }

    if (!joinedAny) {
      @Suppress("DEPRECATION")
      multicastSocket.joinGroup(group)
    }

    socket = multicastSocket
  }

  private fun listenLoop() {
    val buffer = ByteArray(RECEIVE_BUFFER_SIZE)
    while (running.get()) {
      val activeSocket = socket ?: break
      val packet = DatagramPacket(buffer, buffer.size)
      try {
        activeSocket.receive(packet)
        val payload = String(packet.data, 0, packet.length, StandardCharsets.UTF_8)
        handleIncomingPacket(payload, packet.address, packet.port)
      } catch (_: SocketTimeoutException) {
      } catch (e: IOException) {
        if (running.get()) {
          Log.w(TAG, "Receive failed: ${e.message}")
        }
        break
      }
    }
  }

  private fun handleIncomingPacket(payload: String, senderAddress: InetAddress, senderPort: Int) {
    val trimmed = payload.trimStart()
    if (!trimmed.startsWith("M-SEARCH", ignoreCase = true)) {
      return
    }

    val searchTarget = extractHeader(trimmed, "ST") ?: return
    val isDialSearch = searchTarget.equals(DIAL_SERVICE_TYPE, ignoreCase = true)
    val isSsdpAll = searchTarget.equals(SSDP_ALL, ignoreCase = true)
    val isRootDevice = searchTarget.equals(UPNP_ROOT_DEVICE, ignoreCase = true)

    if (!isDialSearch && !isSsdpAll && !isRootDevice) {
      return
    }

    val localIp = localIpProvider()
    ReceiverTelemetry.updateLocalIp(localIp)

    val targetsToRespond =
      when {
        isSsdpAll -> listOf(DIAL_SERVICE_TYPE, UPNP_ROOT_DEVICE)
        isRootDevice -> listOf(UPNP_ROOT_DEVICE, DIAL_SERVICE_TYPE)
        else -> listOf(DIAL_SERVICE_TYPE)
      }

    for (target in targetsToRespond) {
      val response = buildSearchResponse(localIp, target)
      val responseBytes = response.toByteArray(StandardCharsets.UTF_8)
      val replyPacket = DatagramPacket(responseBytes, responseBytes.size, senderAddress, senderPort)
      try {
        socket?.send(replyPacket)
      } catch (e: IOException) {
        Log.w(TAG, "Failed to send M-SEARCH response to ${senderAddress.hostAddress}", e)
        return
      }
    }

    ReceiverTelemetry.recordDiscoveryResponse(
      "${senderAddress.hostAddress ?: "unknown"} (ST=$searchTarget)",
    )
  }

  private fun sendNotifyAnnouncement(nts: String) {
    val activeSocket = socket ?: return
    if (activeSocket.isClosed) return

    val localIp = localIpProvider()
    val group = InetAddress.getByName(SSDP_MULTICAST_ADDRESS)
    val message =
      buildString {
        append("NOTIFY * HTTP/1.1\r\n")
        append("HOST: $SSDP_MULTICAST_ADDRESS:$SSDP_PORT\r\n")
        append("CACHE-CONTROL: max-age=1800\r\n")
        append("LOCATION: http://$localIp:$httpPort/ssdp/device-desc.xml\r\n")
        append("NT: $DIAL_SERVICE_TYPE\r\n")
        append("NTS: $nts\r\n")
        append("SERVER: Linux/5.4 UPnP/1.0 LinkradarReceiver/1.0\r\n")
        append("USN: uuid:$deviceUuid::$DIAL_SERVICE_TYPE\r\n")
        append("BOOTID.UPNP.ORG: 1\r\n")
        append("CONFIGID.UPNP.ORG: 1\r\n")
        append("\r\n")
      }
    val bytes = message.toByteArray(StandardCharsets.UTF_8)
    val packet = DatagramPacket(bytes, bytes.size, group, SSDP_PORT)
    try {
      activeSocket.send(packet)
    } catch (_: Exception) {
    }
  }

  private fun buildSearchResponse(localIp: String, searchTarget: String): String {
    val usn =
      if (searchTarget == UPNP_ROOT_DEVICE) {
        "uuid:$deviceUuid::$UPNP_ROOT_DEVICE"
      } else {
        "uuid:$deviceUuid::$DIAL_SERVICE_TYPE"
      }

    return buildString {
      append("HTTP/1.1 200 OK\r\n")
      append("CACHE-CONTROL: max-age=1800\r\n")
      append("EXT:\r\n")
      append("LOCATION: http://$localIp:$httpPort/ssdp/device-desc.xml\r\n")
      append("OPT: \"http://schemas.upnp.org/upnp/1/0/\"; ns=01\r\n")
      append("01-NLS: 1\r\n")
      append("SERVER: Linux/5.4 UPnP/1.0 LinkradarReceiver/1.0\r\n")
      append("ST: $searchTarget\r\n")
      append("USN: $usn\r\n")
      append("BOOTID.UPNP.ORG: 1\r\n")
      append("CONFIGID.UPNP.ORG: 1\r\n")
      append("\r\n")
    }
  }

  private fun extractHeader(rawMessage: String, headerName: String): String? {
    val lines = rawMessage.split("\r\n", "\n")
    for (line in lines) {
      val colonIndex = line.indexOf(':')
      if (colonIndex > 0) {
        val name = line.substring(0, colonIndex).trim()
        if (name.equals(headerName, ignoreCase = true)) {
          return line.substring(colonIndex + 1).trim()
        }
      }
    }
    return null
  }

  private fun closeSocketSafely() {
    val activeSocket = socket ?: return
    socket = null
    try {
      val group = InetAddress.getByName(SSDP_MULTICAST_ADDRESS)
      val groupAddr = InetSocketAddress(group, SSDP_PORT)
      if (joinedInterfaces.isNotEmpty()) {
        for (iface in joinedInterfaces) {
          runCatching { activeSocket.leaveGroup(groupAddr, iface) }
        }
      } else {
        @Suppress("DEPRECATION")
        runCatching { activeSocket.leaveGroup(group) }
      }
    } catch (_: Exception) {
    }
    joinedInterfaces.clear()
    try {
      activeSocket.close()
    } catch (_: Exception) {
    }
  }
}

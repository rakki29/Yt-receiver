package com.linkradar.receiver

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
  private val localIpProvider: () -> String = { NetworkUtils.resolveLocalIpv4Address() },
) {
  companion object {
    private const val TAG = "SsdpResponder"
    const val SSDP_MULTICAST_ADDRESS = "239.255.255.250"
    const val SSDP_PORT = 1900
    const val DIAL_SERVICE_TYPE = "urn:dial-multiscreen-org:service:dial:1"
    private const val SOCKET_TIMEOUT_MS = 3000
    private const val ALIVE_INTERVAL_MS = 30_000L
    private const val RECEIVE_BUFFER_SIZE = 4096
  }

  private val running = AtomicBoolean(false)
  private var socket: MulticastSocket? = null
  private var boundNetworkInterface: NetworkInterface? = null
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
          ReceiverTelemetry.appendLog(
            "SSDP",
            "Listening on $SSDP_MULTICAST_ADDRESS:$SSDP_PORT",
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
        delay(1000L)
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
      // Best-effort ssdp:byebye on shutdown
    }
    announcerJob?.cancel()
    listenerJob?.cancel()
    announcerJob = null
    listenerJob = null
    closeSocketSafely()
  }

  private fun openMulticastSocket() {
    val group = InetAddress.getByName(SSDP_MULTICAST_ADDRESS)
    val multicastSocket =
      MulticastSocket(null).apply {
        reuseAddress = true
        soTimeout = SOCKET_TIMEOUT_MS
        bind(InetSocketAddress(SSDP_PORT))
      }

    val activeInterface = NetworkUtils.findActiveNetworkInterfaceAndIp()?.first
    boundNetworkInterface = activeInterface

    try {
      if (activeInterface != null) {
        multicastSocket.networkInterface = activeInterface
        multicastSocket.joinGroup(InetSocketAddress(group, SSDP_PORT), activeInterface)
      } else {
        @Suppress("DEPRECATION")
        multicastSocket.joinGroup(group)
      }
    } catch (e: IOException) {
      Log.w(TAG, "Interface-bound joinGroup failed, falling back to default group join", e)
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
        // Expected periodic wakeup to check running state
      } catch (e: IOException) {
        if (running.get()) {
          Log.w(TAG, "Receive failed: ${e.message}")
        }
        break
      }
    }
  }

  private fun handleIncomingPacket(payload: String, senderAddress: InetAddress, senderPort: Int) {
    if (!payload.startsWith("M-SEARCH", ignoreCase = true)) {
      return
    }

    val searchTarget = extractHeader(payload, "ST") ?: return
    val matchesDial =
      searchTarget.equals(DIAL_SERVICE_TYPE, ignoreCase = true) ||
        searchTarget.equals("ssdp:all", ignoreCase = true) ||
        searchTarget.equals("upnp:rootdevice", ignoreCase = true)

    if (!matchesDial) {
      return
    }

    val localIp = localIpProvider()
    ReceiverTelemetry.updateLocalIp(localIp)

    val responseTarget =
      if (searchTarget.equals("upnp:rootdevice", ignoreCase = true)) {
        "upnp:rootdevice"
      } else {
        DIAL_SERVICE_TYPE
      }

    val response = buildSearchResponse(localIp, responseTarget)
    val responseBytes = response.toByteArray(StandardCharsets.UTF_8)
    val replyPacket = DatagramPacket(responseBytes, responseBytes.size, senderAddress, senderPort)

    try {
      socket?.send(replyPacket)
      ReceiverTelemetry.recordDiscoveryResponse(senderAddress.hostAddress ?: "unknown")
    } catch (e: IOException) {
      Log.w(TAG, "Failed to send M-SEARCH response to ${senderAddress.hostAddress}", e)
    }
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
      // Ignore transient send errors when network interface transitions
    }
  }

  private fun buildSearchResponse(localIp: String, searchTarget: String): String {
    return buildString {
      append("HTTP/1.1 200 OK\r\n")
      append("CACHE-CONTROL: max-age=1800\r\n")
      append("EXT:\r\n")
      append("LOCATION: http://$localIp:$httpPort/ssdp/device-desc.xml\r\n")
      append("OPT: \"http://schemas.upnp.org/upnp/1/0/\"; ns=01\r\n")
      append("01-NLS: 1\r\n")
      append("SERVER: Linux/5.4 UPnP/1.0 LinkradarReceiver/1.0\r\n")
      append("ST: $searchTarget\r\n")
      append("USN: uuid:$deviceUuid::$DIAL_SERVICE_TYPE\r\n")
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
      val netIf = boundNetworkInterface
      if (netIf != null) {
        activeSocket.leaveGroup(InetSocketAddress(group, SSDP_PORT), netIf)
      } else {
        @Suppress("DEPRECATION")
        activeSocket.leaveGroup(group)
      }
    } catch (_: Exception) {
      // Ignore during cleanup
    }
    try {
      activeSocket.close()
    } catch (_: Exception) {
      // Ignore during cleanup
    }
  }
}

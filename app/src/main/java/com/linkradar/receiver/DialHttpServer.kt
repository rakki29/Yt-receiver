package com.linkradar.receiver

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight DIAL (Discovery and Launch) HTTP server running on port 8008 via NanoHTTPD.
 * Serves UPnP device description XML and intercepts /apps/YouTube cast launches.
 */
class DialHttpServer(
  port: Int = DEFAULT_PORT,
  private val deviceUuid: String,
  private val friendlyName: String = "Linkradar Receiver",
  private val localIpProvider: () -> String = { NetworkUtils.resolveLocalIpv4Address() },
  private val onYouTubeCastRequest: (videoId: String, startSeconds: Int) -> Unit,
) : NanoHTTPD("0.0.0.0", port) {

  companion object {
    private const val TAG = "DialHttpServer"
    const val DEFAULT_PORT = 8008
    private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{4,64}$")
  }

  private val currentAppState = AtomicReference("stopped")
  private val activeVideoId = AtomicReference<String?>(null)

  override fun serve(session: IHTTPSession): Response {
    val uri = session.uri.trimEnd('/').ifEmpty { "/" }
    val method = session.method
    val localIp = localIpProvider()
    val baseAppUrl = "http://$localIp:$listeningPort/apps/"

    return try {
      when {
        method == Method.GET && uri == "/ssdp/device-desc.xml" -> {
          serveDeviceDescription(baseAppUrl)
        }

        method == Method.GET && (uri == "/apps/YouTube" || uri == "/apps/YouTube/run") -> {
          serveYouTubeStatus()
        }

        method == Method.POST && (uri == "/apps/YouTube" || uri == "/apps/YouTube/run") -> {
          handleYouTubeLaunch(session, localIp)
        }

        method == Method.DELETE && (uri == "/apps/YouTube" || uri == "/apps/YouTube/run") -> {
          currentAppState.set("stopped")
          activeVideoId.set(null)
          ReceiverTelemetry.appendLog("DIAL", "Received DELETE /apps/YouTube/run (stopped)")
          newFixedLengthResponse(Response.Status.OK, "text/plain", "Stopped")
        }

        method == Method.GET && (uri == "/" || uri == "/health") -> {
          val json =
            """{"service":"Linkradar Receiver","dialPort":$listeningPort,"state":"${currentAppState.get()}"}"""
          newFixedLengthResponse(Response.Status.OK, "application/json", json)
        }

        else -> {
          newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not Found: $uri")
        }
      }
    } catch (e: Exception) {
      Log.e(TAG, "Error handling DIAL request $method $uri", e)
      ReceiverTelemetry.appendLog("DIAL", "HTTP error on $uri: ${e.message}", isError = true)
      newFixedLengthResponse(
        Response.Status.INTERNAL_ERROR,
        "text/plain",
        "Internal server error",
      )
    }
  }

  private fun serveDeviceDescription(baseAppUrl: String): Response {
    val xml =
      """<?xml version="1.0" encoding="UTF-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <specVersion>
    <major>1</major>
    <minor>0</minor>
  </specVersion>
  <device>
    <deviceType>urn:schemas-upnp-org:device:Basic:1</deviceType>
    <friendlyName>$friendlyName</friendlyName>
    <manufacturer>Linkradar</manufacturer>
    <manufacturerURL>https://linkradar.local</manufacturerURL>
    <modelDescription>Android TV Background DIAL Receiver</modelDescription>
    <modelName>Linkradar TV Receiver</modelName>
    <modelNumber>1.0</modelNumber>
    <UDN>uuid:$deviceUuid</UDN>
  </device>
</root>"""

    return newFixedLengthResponse(Response.Status.OK, "application/xml", xml).apply {
      addHeader("Application-URL", baseAppUrl)
      addHeader("Access-Control-Expose-Headers", "Application-URL")
      addHeader("Cache-Control", "no-cache")
    }
  }

  private fun serveYouTubeStatus(): Response {
    val state = currentAppState.get()
    val runLink =
      if (state == "running") {
        """  <link rel="run" href="run"/>"""
      } else {
        ""
      }

    val xml =
      """<?xml version="1.0" encoding="UTF-8"?>
<service xmlns="urn:dial-multiscreen-org:schemas:dial" dialVer="1.7">
  <name>YouTube</name>
  <options allowStop="true"/>
  <state>$state</state>
$runLink
</service>"""

    return newFixedLengthResponse(Response.Status.OK, "application/xml", xml).apply {
      addHeader("Cache-Control", "no-cache")
    }
  }

  private fun handleYouTubeLaunch(session: IHTTPSession, localIp: String): Response {
    val bodyMap = HashMap<String, String>()
    try {
      session.parseBody(bodyMap)
    } catch (e: Exception) {
      Log.w(TAG, "parseBody warning: ${e.message}")
    }

    val rawBody = bodyMap["postData"].orEmpty()
    val queryString = session.queryParameterString.orEmpty()
    val params = parseDialParameters(rawBody, queryString, session.parameters)

    val rawVideoId = params["v"]?.trim()
    val startSeconds = params["t"]?.removeSuffix("s")?.toIntOrNull()?.coerceAtLeast(0) ?: 0

    if (rawVideoId.isNullOrBlank() || !VIDEO_ID_REGEX.matches(rawVideoId)) {
      ReceiverTelemetry.appendLog(
        "DIAL",
        "POST /apps/YouTube rejected: missing or invalid 'v' parameter",
        isError = true,
      )
      return newFixedLengthResponse(
        Response.Status.BAD_REQUEST,
        "text/plain",
        "Missing or invalid YouTube video parameter 'v'",
      )
    }

    activeVideoId.set(rawVideoId)
    currentAppState.set("running")

    onYouTubeCastRequest(rawVideoId, startSeconds)

    return newFixedLengthResponse(Response.Status.CREATED, "text/plain", "").apply {
      addHeader("LOCATION", "http://$localIp:$listeningPort/apps/YouTube/run")
    }
  }

  private fun parseDialParameters(
    rawBody: String,
    queryString: String,
    sessionParams: Map<String, List<String>>,
  ): Map<String, String> {
    val merged = LinkedHashMap<String, String>()

    fun ingestFormEncoded(encoded: String) {
      if (encoded.isBlank()) return
      for (pair in encoded.split("&")) {
        val eqIdx = pair.indexOf('=')
        if (eqIdx > 0) {
          val key = URLDecoder.decode(pair.substring(0, eqIdx), StandardCharsets.UTF_8.name())
          val value = URLDecoder.decode(pair.substring(eqIdx + 1), StandardCharsets.UTF_8.name())
          merged[key] = value
        }
      }
    }

    ingestFormEncoded(queryString)
    ingestFormEncoded(rawBody)

    for ((key, values) in sessionParams) {
      val first = values.firstOrNull()
      if (!first.isNullOrBlank() && !merged.containsKey(key)) {
        merged[key] = first
      }
    }

    // Fallback: extract v=<id> even if payload was wrapped inside a YouTube URL or custom text body
    if (!merged.containsKey("v") && rawBody.contains("v=")) {
      val match = Regex("""[?&]?v=([A-Za-z0-9_-]{4,64})""").find(rawBody)
      if (match != null) {
        merged["v"] = match.groupValues[1]
      }
    }

    return merged
  }
}

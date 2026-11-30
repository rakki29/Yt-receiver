package com.linkradar.receiver

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

data class YouTubeDialLaunchRequest(
  val videoId: String? = null,
  val pairingCode: String? = null,
  val startSeconds: Int = 0,
  val rawPayload: String = "",
)

/**
 * Lightweight DIAL (Discovery and Launch) HTTP server running on port 8008 via NanoHTTPD.
 * Serves UPnP device description XML with Application-URL header and handles /apps/YouTube
 * status and launch/pairing requests without rejecting valid DIAL payloads.
 */
class DialHttpServer(
  port: Int = DEFAULT_PORT,
  private val deviceUuid: String,
  private val friendlyName: String = "Linkradar Receiver",
  private val localIpProvider: () -> String = { NetworkUtils.resolveLocalIpv4Address() },
  private val onYouTubeCastRequest: (YouTubeDialLaunchRequest) -> Unit,
) : NanoHTTPD("0.0.0.0", port) {

  companion object {
    private const val TAG = "DialHttpServer"
    const val DEFAULT_PORT = 8008
    private val VIDEO_ID_EXACT_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
    private val VIDEO_ID_PARAM_REGEX =
      Regex("""(?:^|[?&\s,"'])(?:v|videoId|video_id)[=:"'\s]+([A-Za-z0-9_-]{11})""")
    private val YOUTUBE_URL_REGEX =
      Regex("""(?:youtube\.com/(?:watch\?[^"\s]*v=|shorts/|embed/)|youtu\.be/)([A-Za-z0-9_-]{11})""")
    private val STANDALONE_VIDEO_ID_REGEX = Regex("""(?<![A-Za-z0-9_-])([A-Za-z0-9_-]{11})(?![A-Za-z0-9_-])""")
    private val PAIRING_CODE_REGEX =
      Regex("""(?:^|[?&\s,"'])(?:pairingCode|pairing_code)[=:"'\s]+([A-Za-z0-9_-]{4,128})""")
    private val IGNORED_11_CHAR_TOKENS =
      setOf("pairingCode", "pairing_code", "application", "dial_launch")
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
        (method == Method.GET || method == Method.HEAD) && uri == "/ssdp/device-desc.xml" -> {
          serveDeviceDescription(baseAppUrl, headOnly = method == Method.HEAD)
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

        method == Method.OPTIONS -> {
          newFixedLengthResponse(Response.Status.OK, "text/plain", "").apply {
            addHeader("Access-Control-Allow-Origin", "*")
            addHeader("Access-Control-Allow-Methods", "GET, POST, DELETE, HEAD, OPTIONS")
            addHeader("Access-Control-Allow-Headers", "Content-Type, Authorization")
          }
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

  private fun serveDeviceDescription(baseAppUrl: String, headOnly: Boolean = false): Response {
    val safeName = escapeXml(friendlyName)
    val xml =
      """<?xml version="1.0" encoding="UTF-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <specVersion>
    <major>1</major>
    <minor>0</minor>
  </specVersion>
  <device>
    <deviceType>urn:schemas-upnp-org:device:Basic:1</deviceType>
    <friendlyName>$safeName</friendlyName>
    <manufacturer>Linkradar</manufacturer>
    <manufacturerURL>https://linkradar.local</manufacturerURL>
    <modelDescription>Android TV Background DIAL Receiver</modelDescription>
    <modelName>Linkradar TV Receiver</modelName>
    <modelNumber>1.0</modelNumber>
    <UDN>uuid:$deviceUuid</UDN>
  </device>
</root>"""

    ReceiverTelemetry.appendLog("DIAL", "Served /ssdp/device-desc.xml (Application-URL=$baseAppUrl)")

    val body = if (headOnly) "" else xml
    return newFixedLengthResponse(Response.Status.OK, "application/xml", body).apply {
      addHeader("Application-URL", baseAppUrl)
      addHeader("Access-Control-Expose-Headers", "Application-URL")
      addHeader("Cache-Control", "no-cache")
    }
  }

  private fun serveYouTubeStatus(): Response {
    val state = currentAppState.get()
    val runLink =
      if (state == "running") {
        "\n  <link rel=\"run\" href=\"run\"/>"
      } else {
        ""
      }

    val xml =
      """<?xml version="1.0" encoding="UTF-8"?>
<service xmlns="urn:dial-multiscreen-org:schemas:dial"><name>YouTube</name><options allowStop="true"/><state>$state</state>$runLink</service>"""

    ReceiverTelemetry.appendLog("DIAL", "Served GET /apps/YouTube (state=$state)")

    return newFixedLengthResponse(Response.Status.OK, "application/xml", xml).apply {
      addHeader("Cache-Control", "no-cache")
    }
  }

  private fun handleYouTubeLaunch(session: IHTTPSession, localIp: String): Response {
    val rawBody = readRequestBodySafely(session)
    val queryString = session.queryParameterString.orEmpty()
    val params = parseDialParameters(rawBody, queryString, session.parameters)

    val combinedPayload =
      listOf(queryString, rawBody, reconstructQueryFromParams(session.parameters))
        .filter { it.isNotBlank() }
        .joinToString("&")

    val extractedPairingCode = extractPairingCode(params, combinedPayload)
    val extractedVideoId = extractVideoId(params, combinedPayload, extractedPairingCode)
    val startSeconds = params["t"]?.removeSuffix("s")?.toIntOrNull()?.coerceAtLeast(0) ?: 0

    activeVideoId.set(extractedVideoId ?: extractedPairingCode ?: "YouTube")
    currentAppState.set("running")

    ReceiverTelemetry.appendLog(
      "DIAL",
      "POST /apps/YouTube -> v=${extractedVideoId ?: "none"}, pairingCode=${extractedPairingCode ?: "none"}",
    )

    onYouTubeCastRequest(
      YouTubeDialLaunchRequest(
        videoId = extractedVideoId,
        pairingCode = extractedPairingCode,
        startSeconds = startSeconds,
        rawPayload = combinedPayload,
      ),
    )

    return newFixedLengthResponse(Response.Status.CREATED, "text/plain", "").apply {
      addHeader("LOCATION", "http://$localIp:$listeningPort/apps/YouTube/run")
    }
  }

  private fun readRequestBodySafely(session: IHTTPSession): String {
    val bodyMap = HashMap<String, String>()
    try {
      session.parseBody(bodyMap)
    } catch (e: Exception) {
      Log.w(TAG, "parseBody warning: ${e.message}")
    }

    val parsedPostData = bodyMap["postData"].orEmpty()
    if (parsedPostData.isNotBlank()) {
      return parsedPostData
    }

    // Fallback: if Content-Length is present and parseBody didn't populate postData
    val contentLength = session.headers["content-length"]?.toIntOrNull() ?: 0
    if (contentLength > 0 && session.parameters.isEmpty()) {
      return try {
        val stream = session.inputStream
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(minOf(contentLength, 4096))
        var remaining = contentLength
        while (remaining > 0) {
          val read = stream.read(chunk, 0, minOf(chunk.size, remaining))
          if (read <= 0) break
          buffer.write(chunk, 0, read)
          remaining -= read
        }
        buffer.toString(StandardCharsets.UTF_8.name())
      } catch (_: Exception) {
        ""
      }
    }
    return ""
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
          val key =
            runCatching {
                URLDecoder.decode(pair.substring(0, eqIdx), StandardCharsets.UTF_8.name())
              }
              .getOrDefault(pair.substring(0, eqIdx))
              .trim()
          val value =
            runCatching {
                URLDecoder.decode(pair.substring(eqIdx + 1), StandardCharsets.UTF_8.name())
              }
              .getOrDefault(pair.substring(eqIdx + 1))
              .trim()
          if (key.isNotEmpty() && value.isNotEmpty()) {
            merged[key] = value
          }
        }
      }
    }

    ingestFormEncoded(queryString)
    ingestFormEncoded(rawBody)

    for ((key, values) in sessionParams) {
      val first = values.firstOrNull()?.trim()
      if (!first.isNullOrEmpty() && !merged.containsKey(key)) {
        merged[key] = first
      }
    }

    return merged
  }

  private fun reconstructQueryFromParams(sessionParams: Map<String, List<String>>): String {
    if (sessionParams.isEmpty()) return ""
    return sessionParams.entries.joinToString("&") { (key, values) ->
      "$key=${values.firstOrNull().orEmpty()}"
    }
  }

  private fun extractPairingCode(
    params: Map<String, String>,
    combinedPayload: String,
  ): String? {
    val direct = (params["pairingCode"] ?: params["pairing_code"])?.trim()
    if (!direct.isNullOrBlank()) {
      return direct
    }
    return PAIRING_CODE_REGEX.find(combinedPayload)?.groupValues?.getOrNull(1)
  }

  private fun extractVideoId(
    params: Map<String, String>,
    combinedPayload: String,
    pairingCode: String?,
  ): String? {
    val candidateKeys = listOf("v", "videoId", "video_id")
    for (key in candidateKeys) {
      val value = params[key]?.trim() ?: continue
      if (VIDEO_ID_EXACT_REGEX.matches(value)) {
        return value
      }
      YOUTUBE_URL_REGEX.find(value)?.groupValues?.getOrNull(1)?.let { return it }
    }

    // Check explicit URL/param patterns anywhere in raw body or query string
    YOUTUBE_URL_REGEX.find(combinedPayload)?.groupValues?.getOrNull(1)?.let { return it }
    VIDEO_ID_PARAM_REGEX.find(combinedPayload)?.groupValues?.getOrNull(1)?.let { return it }

    // Fallback: extract standalone 11-character YouTube video ID from raw body if no pairingCode
    if (pairingCode == null) {
      for (match in STANDALONE_VIDEO_ID_REGEX.findAll(combinedPayload)) {
        val candidate = match.groupValues[1]
        if (candidate !in IGNORED_11_CHAR_TOKENS && !params.containsKey(candidate)) {
          return candidate
        }
      }
    }

    return null
  }

  private fun escapeXml(input: String): String {
    return input
      .replace("&", "&amp;")
      .replace("<", "&lt;")
      .replace(">", "&gt;")
      .replace("\"", "&quot;")
      .replace("'", "&apos;")
  }
}

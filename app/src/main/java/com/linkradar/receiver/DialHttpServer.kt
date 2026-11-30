package com.linkradar.receiver

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class YouTubeDialAction {
  PLAY_OR_CAST,
  PAUSE,
  RESUME_WAKE,
  STOP,
}

data class YouTubeDialLaunchRequest(
  val videoId: String? = null,
  val pairingCode: String? = null,
  val playlistId: String? = null,
  val startSeconds: Int = 0,
  val action: YouTubeDialAction = YouTubeDialAction.PLAY_OR_CAST,
  val rawPayload: String = "",
)

/**
 * Lightweight DIAL (Discovery and Launch) HTTP server running on port 8008 via NanoHTTPD.
 * Serves UPnP device description XML with Application-URL header, handles /apps/YouTube
 * status and launch/pairing requests, and forces YouTube (cold or backgrounded) into the
 * foreground with the requested video ID.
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
    private val STANDALONE_VIDEO_ID_REGEX =
      Regex("""(?<![A-Za-z0-9_-])([A-Za-z0-9_-]{11})(?![A-Za-z0-9_-])""")
    private val PAIRING_CODE_REGEX =
      Regex("""(?:^|[?&\s,"'])(?:pairingCode|pairing_code)[=:"'\s]+([A-Za-z0-9_-]{4,128})""")
    private val IGNORED_11_CHAR_TOKENS =
      setOf("pairingCode", "pairing_code", "application", "dial_launch")

    private val YOUTUBE_TV_PACKAGES =
      listOf(
        "com.google.android.youtube.tv",
        "com.google.android.youtube",
        "com.teamsmart.videomanager.tv",
        "com.liskovsoft.smarttubetv.beta",
        "com.liskovsoft.smarttubetv",
      )

    private val PLAYLIST_ID_REGEX =
      Regex("""(?:^|[?&\s,"'])(?:list|playlistId|playlist_id)[=:"'\s]+([A-Za-z0-9_-]{4,64})""")
    private val PAUSE_HINT_REGEX =
      Regex("""(?:^|[?&\s,"'{])(?:cmd|command|action|state|event)[=:"'\s]+(?:pause|paused)(?:$|[&,\s"'}])""", RegexOption.IGNORE_CASE)
    private val PLAY_HINT_REGEX =
      Regex("""(?:^|[?&\s,"'{])(?:cmd|command|action|state|event)[=:"'\s]+(?:play|playing|resume)(?:$|[&,\s"'}])""", RegexOption.IGNORE_CASE)

    /**
     * Resolves the official TV system launcher intent for [targetPackage] using the exact APIs
     * invoked by the Android TV Leanback Launcher and hardware remote YouTube button:
     * 1) PackageManager.getLeanbackLaunchIntentForPackage
     * 2) Explicit ACTION_MAIN + CATEGORY_LEANBACK_LAUNCHER query
     * 3) PackageManager.getLaunchIntentForPackage fallback
     */
    @Suppress("DEPRECATION")
    fun resolveLeanbackLauncherIntent(context: Context, targetPackage: String): Intent? {
      val pm = context.packageManager

      pm.getLeanbackLaunchIntentForPackage(targetPackage)?.let { return it }

      val leanbackQuery =
        Intent(Intent.ACTION_MAIN)
          .addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
          .setPackage(targetPackage)
      val resolveInfos = pm.queryIntentActivities(leanbackQuery, 0)
      val activityInfo = resolveInfos.firstOrNull()?.activityInfo
      if (activityInfo != null) {
        return Intent(Intent.ACTION_MAIN)
          .addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
          .setClassName(activityInfo.packageName, activityInfo.name)
      }

      return pm.getLaunchIntentForPackage(targetPackage)
    }

    fun findInstalledYouTubePackage(context: Context): String? {
      val pm = context.packageManager
      val probeUri = Uri.parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
      for (pkg in YOUTUBE_TV_PACKAGES) {
        if (resolveLeanbackLauncherIntent(context, pkg) != null) {
          return pkg
        }
        val probe = Intent(Intent.ACTION_VIEW, probeUri).apply { setPackage(pkg) }
        if (probe.resolveActivity(pm) != null) {
          return pkg
        }
      }
      return null
    }

    /**
     * Builds the YouTube launch Intent using the system Leanback/launcher resolver
     * (ACTION_MAIN + CATEGORY_LEANBACK_LAUNCHER / getLaunchIntentForPackage) and attaches the
     * incoming video ID or pairing payload along with FLAG_ACTIVITY_NEW_TASK |
     * FLAG_ACTIVITY_REORDER_TO_FRONT | FLAG_ACTIVITY_SINGLE_TOP so minimized YouTube tasks wake
     * immediately to the foreground like the hardware YouTube remote button without breaking
     * the existing account or Lounge pairing session.
     */
    fun buildYouTubeLaunchIntent(
      context: Context,
      request: YouTubeDialLaunchRequest,
    ): Pair<Intent, String?> {
      val resolvedPackage = findInstalledYouTubePackage(context)
      val flags =
        Intent.FLAG_ACTIVITY_NEW_TASK or
          Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
          Intent.FLAG_ACTIVITY_SINGLE_TOP

      val watchUrl =
        if (!request.videoId.isNullOrBlank()) {
          buildString {
            append("https://www.youtube.com/watch?v=").append(request.videoId)
            if (!request.playlistId.isNullOrBlank()) {
              append("&list=").append(Uri.encode(request.playlistId))
            }
            if (request.startSeconds > 0) {
              append("&t=").append(request.startSeconds).append("s")
            }
          }
        } else {
          null
        }

      val pairingUrl =
        if (watchUrl == null && !request.pairingCode.isNullOrBlank()) {
          "https://www.youtube.com/tv?pairingCode=${Uri.encode(request.pairingCode)}"
        } else {
          null
        }

      val systemLauncherIntent =
        resolvedPackage?.let { pkg -> resolveLeanbackLauncherIntent(context, pkg) }

      val intent =
        if (systemLauncherIntent != null) {
          systemLauncherIntent.apply {
            if (watchUrl != null) {
              data = Uri.parse(watchUrl)
              putExtra(Intent.EXTRA_TEXT, watchUrl)
              putExtra("v", request.videoId)
            } else if (pairingUrl != null) {
              data = Uri.parse(pairingUrl)
            }
            if (!request.playlistId.isNullOrBlank()) {
              putExtra("list", request.playlistId)
            }
            if (!request.pairingCode.isNullOrBlank()) {
              putExtra("pairingCode", request.pairingCode)
            }
          }
        } else {
          val fallbackUri = Uri.parse(watchUrl ?: pairingUrl ?: "https://www.youtube.com")
          Intent(Intent.ACTION_VIEW, fallbackUri).apply {
            if (resolvedPackage != null) {
              setPackage(resolvedPackage)
            }
            if (watchUrl != null) {
              putExtra(Intent.EXTRA_TEXT, watchUrl)
              putExtra("v", request.videoId)
            }
            if (!request.playlistId.isNullOrBlank()) {
              putExtra("list", request.playlistId)
            }
            if (!request.pairingCode.isNullOrBlank()) {
              putExtra("pairingCode", request.pairingCode)
            }
          }
        }.apply {
          addFlags(flags)
        }

      return intent to resolvedPackage
    }

    /**
     * Launches YouTube (or brings an existing backgrounded YouTube task cleanly to the foreground)
     * in a single step using FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_REORDER_TO_FRONT |
     * FLAG_ACTIVITY_SINGLE_TOP plus ActivityManager task reordering when permitted.
     */
    fun launchYouTubeToForeground(
      context: Context,
      request: YouTubeDialLaunchRequest,
    ): Boolean {
      val targetLabel = request.videoId ?: request.pairingCode ?: "YouTube App"
      val (youtubeIntent, resolvedPackage) = buildYouTubeLaunchIntent(context, request)

      if (resolvedPackage != null) {
        tryMovePackageTaskToFront(context, resolvedPackage)
      }

      val dispatched = dispatchIntent(context, youtubeIntent)
      if (dispatched) {
        val pkgLabel = resolvedPackage ?: "default handler"
        ReceiverTelemetry.recordCastLaunch(targetLabel, "Foreground launch -> $pkgLabel")
      }
      return dispatched
    }

    private fun dispatchIntent(context: Context, intent: Intent): Boolean {
      return try {
        if (context is Activity) {
          context.startActivity(intent)
          return true
        }

        val requestCode = (System.currentTimeMillis() and 0x7FFFFFFF).toInt()
        val pendingIntent =
          PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE,
          )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
          val options =
            ActivityOptions.makeBasic()
              .setPendingIntentBackgroundActivityStartMode(
                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
              )
          pendingIntent.send(options.toBundle())
        } else {
          context.startActivity(intent)
        }
        true
      } catch (e: PendingIntent.CanceledException) {
        Log.w(TAG, "PendingIntent canceled; falling back to startActivity", e)
        runCatching {
          context.startActivity(intent)
          true
        }
          .getOrElse { false }
      } catch (e: ActivityNotFoundException) {
        Log.w(TAG, "No activity available to handle YouTube intent", e)
        ReceiverTelemetry.appendLog("DIAL", "No YouTube player installed on device", isError = true)
        false
      } catch (e: SecurityException) {
        Log.w(TAG, "Background launch blocked by OS policy", e)
        false
      } catch (e: Exception) {
        Log.w(TAG, "YouTube launch error: ${e.message}")
        false
      }
    }

    @Suppress("DEPRECATION")
    private fun tryMovePackageTaskToFront(context: Context, targetPackage: String) {
      try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val runningTasks = am.getRunningTasks(12) ?: return
        for (task in runningTasks) {
          val basePackage = task.baseActivity?.packageName
          val topPackage = task.topActivity?.packageName
          if (basePackage == targetPackage || topPackage == targetPackage) {
            am.moveTaskToFront(task.id, ActivityManager.MOVE_TASK_WITH_HOME)
            break
          }
        }
      } catch (_: Exception) {
      }
    }
  }

  private val currentAppState = AtomicReference("stopped")
  private val activeVideoId = AtomicReference<String?>(null)
  private val activePairingCode = AtomicReference<String?>(null)
  private val isSessionPaused = AtomicBoolean(false)

  fun hasActiveSession(): Boolean = currentAppState.get() == "running"

  fun isPaused(): Boolean = isSessionPaused.get()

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
          activePairingCode.set(null)
          isSessionPaused.set(false)
          ReceiverTelemetry.appendLog("DIAL", "Received DELETE /apps/YouTube/run (stopped)")
          onYouTubeCastRequest(YouTubeDialLaunchRequest(action = YouTubeDialAction.STOP))
          newFixedLengthResponse(Response.Status.OK, "text/plain", "Stopped")
        }

        method == Method.GET && (uri == "/" || uri == "/health") -> {
          val json =
            """{"service":"Linkradar Receiver","dialPort":$listeningPort,"state":"${currentAppState.get()}","paused":${isSessionPaused.get()}}"""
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
    val extractedPlaylistId = extractPlaylistId(params, combinedPayload)
    val startSeconds = params["t"]?.removeSuffix("s")?.toIntOrNull()?.coerceAtLeast(0) ?: 0
    val wasRunning = currentAppState.get() == "running"
    val action = resolveDialAction(params, combinedPayload, extractedVideoId, extractedPairingCode, wasRunning)

    if (!extractedPairingCode.isNullOrBlank()) {
      activePairingCode.set(extractedPairingCode)
    }
    if (!extractedVideoId.isNullOrBlank()) {
      activeVideoId.set(extractedVideoId)
    } else if (activeVideoId.get() == null) {
      activeVideoId.set(extractedPairingCode ?: "YouTube")
    }

    currentAppState.set("running")
    isSessionPaused.set(action == YouTubeDialAction.PAUSE)

    ReceiverTelemetry.appendLog(
      "DIAL",
      "POST /apps/YouTube -> action=$action, v=${extractedVideoId ?: "none"}, pairingCode=${extractedPairingCode ?: "none"}",
    )

    onYouTubeCastRequest(
      YouTubeDialLaunchRequest(
        videoId = extractedVideoId,
        pairingCode = extractedPairingCode,
        playlistId = extractedPlaylistId,
        startSeconds = startSeconds,
        action = action,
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

  private fun extractPlaylistId(
    params: Map<String, String>,
    combinedPayload: String,
  ): String? {
    val direct = (params["list"] ?: params["playlistId"] ?: params["playlist_id"])?.trim()
    if (!direct.isNullOrBlank()) {
      return direct
    }
    return PLAYLIST_ID_REGEX.find(combinedPayload)?.groupValues?.getOrNull(1)
  }

  private fun resolveDialAction(
    params: Map<String, String>,
    combinedPayload: String,
    videoId: String?,
    pairingCode: String?,
    wasRunning: Boolean,
  ): YouTubeDialAction {
    val stateHint =
      (params["cmd"] ?: params["command"] ?: params["action"] ?: params["state"] ?: params["event"])
        ?.trim()
        ?.lowercase(Locale.US)

    val requestsPause =
      stateHint in setOf("pause", "paused") ||
        (videoId == null && PAUSE_HINT_REGEX.containsMatchIn(combinedPayload))
    if (requestsPause) {
      return YouTubeDialAction.PAUSE
    }

    val requestsResumeOnly =
      wasRunning &&
        videoId == null &&
        pairingCode == null &&
        (stateHint in setOf("play", "playing", "resume") ||
          PLAY_HINT_REGEX.containsMatchIn(combinedPayload) ||
          combinedPayload.isBlank())
    if (requestsResumeOnly) {
      return YouTubeDialAction.RESUME_WAKE
    }

    return YouTubeDialAction.PLAY_OR_CAST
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

    YOUTUBE_URL_REGEX.find(combinedPayload)?.groupValues?.getOrNull(1)?.let { return it }
    VIDEO_ID_PARAM_REGEX.find(combinedPayload)?.groupValues?.getOrNull(1)?.let { return it }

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

package com.linkradar.receiver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.R
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Foreground Service keeping the Wi-Fi MulticastLock active while running the SSDP responder
 * (UDP :1900) and DIAL HTTP server (TCP :8008) on background threads.
 */
class CastBackgroundService : Service() {

  companion object {
    private const val TAG = "CastBackgroundService"
    private const val NOTIFICATION_ID = 1001
    private const val CHANNEL_ID = "linkradar_cast_channel"

    const val ACTION_START = "com.linkradar.receiver.action.START"
    const val ACTION_STOP = "com.linkradar.receiver.action.STOP"

    private val YOUTUBE_TV_PACKAGES =
      listOf(
        "com.google.android.youtube.tv",
        "com.google.android.youtube",
        "com.teamsmart.videomanager.tv",
        "com.liskovsoft.smarttubetv.beta",
        "com.liskovsoft.smarttubetv",
      )
  }

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val mainHandler = Handler(Looper.getMainLooper())

  private var multicastLock: WifiManager.MulticastLock? = null
  private var wakeLock: PowerManager.WakeLock? = null
  private var ssdpResponder: SsdpResponder? = null
  private var dialHttpServer: DialHttpServer? = null
  private var isStarted = false

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    if (intent?.action == ACTION_STOP) {
      stopSelf()
      return START_NOT_STICKY
    }

    val localIp = NetworkUtils.resolveLocalIpv4Address(applicationContext)
    promoteToForeground(localIp)

    if (!isStarted) {
      isStarted = true
      acquireMulticastAndWakeLocks()
      startReceiverServers(localIp)
    }

    return START_STICKY
  }

  override fun onDestroy() {
    isStarted = false
    try {
      ssdpResponder?.stop()
    } catch (e: Exception) {
      Log.w(TAG, "Error stopping SSDP responder", e)
    }
    ssdpResponder = null

    try {
      dialHttpServer?.stop()
    } catch (e: Exception) {
      Log.w(TAG, "Error stopping DIAL HTTP server", e)
    }
    dialHttpServer = null

    releaseLocks()
    serviceScope.cancel()
    ReceiverTelemetry.markServiceStopped()
    super.onDestroy()
  }

  private fun promoteToForeground(localIp: String) {
    val notification = buildNotification(localIp)
    val serviceType =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
      } else {
        0
      }
    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
  }

  private fun acquireMulticastAndWakeLocks() {
    try {
      val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
      val lock =
        wifiManager.createMulticastLock("LinkradarMulticastLock").apply {
          setReferenceCounted(false)
          acquire()
        }
      multicastLock = lock
      ReceiverTelemetry.setMulticastLockHeld(lock.isHeld)
    } catch (e: Exception) {
      Log.e(TAG, "Failed to acquire WifiManager.MulticastLock", e)
      ReceiverTelemetry.appendLog("WIFI", "MulticastLock error: ${e.message}", isError = true)
    }

    try {
      val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
      wakeLock =
        powerManager
          .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LinkradarReceiver::CastWakeLock")
          .apply {
            setReferenceCounted(false)
            acquire()
          }
    } catch (e: Exception) {
      Log.w(TAG, "Failed to acquire WakeLock", e)
    }
  }

  private fun releaseLocks() {
    try {
      multicastLock?.let { lock ->
        if (lock.isHeld) {
          lock.release()
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "Error releasing MulticastLock", e)
    }
    multicastLock = null

    try {
      wakeLock?.let { lock ->
        if (lock.isHeld) {
          lock.release()
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "Error releasing WakeLock", e)
    }
    wakeLock = null
  }

  private fun startReceiverServers(initialIp: String) {
    val deviceUuid = NetworkUtils.getStableDeviceUuid(applicationContext)
    ReceiverTelemetry.markServiceStarting(initialIp)

    val server =
      DialHttpServer(
        port = DialHttpServer.DEFAULT_PORT,
        deviceUuid = deviceUuid,
        friendlyName = getString(R.string.app_name),
        localIpProvider = { NetworkUtils.resolveLocalIpv4Address(applicationContext) },
        onYouTubeCastRequest = { request ->
          mainHandler.post { launchYouTubeInForeground(request) }
        },
      )

    try {
      server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
      dialHttpServer = server
      ReceiverTelemetry.appendLog(
        "DIAL",
        "HTTP server listening on 0.0.0.0:${DialHttpServer.DEFAULT_PORT}",
      )
    } catch (e: Exception) {
      Log.e(TAG, "Failed to start DIAL HTTP server", e)
      ReceiverTelemetry.appendLog(
        "DIAL",
        "Failed to bind port ${DialHttpServer.DEFAULT_PORT}: ${e.message}",
        isError = true,
      )
    }

    val responder =
      SsdpResponder(
        deviceUuid = deviceUuid,
        httpPort = DialHttpServer.DEFAULT_PORT,
        context = applicationContext,
        localIpProvider = { NetworkUtils.resolveLocalIpv4Address(applicationContext) },
      )
    responder.start(serviceScope)
    ssdpResponder = responder
  }

  private fun launchYouTubeInForeground(request: YouTubeDialLaunchRequest) {
    val resolvedPackage = findInstalledYouTubePackage()
    val targetLabel = request.videoId ?: request.pairingCode ?: "YouTube App"

    val launchIntent =
      when {
        request.videoId != null -> {
          val watchUrl =
            buildString {
              append("https://www.youtube.com/watch?v=").append(request.videoId)
              if (request.startSeconds > 0) {
                append("&t=").append(request.startSeconds).append("s")
              }
            }
          Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl)).apply {
            if (resolvedPackage != null) {
              setPackage(resolvedPackage)
            }
            putExtra(Intent.EXTRA_TEXT, watchUrl)
          }
        }

        request.pairingCode != null -> {
          val pairingUri =
            Uri.parse("https://www.youtube.com/tv?pairingCode=${Uri.encode(request.pairingCode)}")
          Intent(Intent.ACTION_VIEW, pairingUri).apply {
            if (resolvedPackage != null) {
              setPackage(resolvedPackage)
            }
            putExtra("pairingCode", request.pairingCode)
          }
        }

        else -> {
          val launchByPkg =
            resolvedPackage?.let { pkg ->
              packageManager.getLeanbackLaunchIntentForPackage(pkg)
                ?: packageManager.getLaunchIntentForPackage(pkg)
            }
          launchByPkg ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com"))
        }
      }.apply {
        addFlags(
          Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
      }

    try {
      startActivity(launchIntent)
      val pkgLabel = resolvedPackage ?: "default handler"
      ReceiverTelemetry.recordCastLaunch(targetLabel, "Launched via $pkgLabel")
    } catch (e: ActivityNotFoundException) {
      Log.w(TAG, "No activity available to handle YouTube intent", e)
      ReceiverTelemetry.recordCastLaunch(targetLabel, "No YouTube player installed on device")
    } catch (e: SecurityException) {
      Log.e(TAG, "Background activity launch blocked by OS policy", e)
      ReceiverTelemetry.recordCastLaunch(
        targetLabel,
        "Launch blocked — grant Overlay permission via Settings or ADB",
      )
    } catch (e: Exception) {
      Log.e(TAG, "Unexpected error launching YouTube", e)
      ReceiverTelemetry.appendLog("DIAL", "Launch error: ${e.message}", isError = true)
    }
  }

  private fun findInstalledYouTubePackage(): String? {
    val pm = packageManager
    for (pkg in YOUTUBE_TV_PACKAGES) {
      val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
      probe.setPackage(pkg)
      if (probe.resolveActivity(pm) != null ||
        pm.getLeanbackLaunchIntentForPackage(pkg) != null ||
        pm.getLaunchIntentForPackage(pkg) != null
      ) {
        return pkg
      }
    }
    return null
  }

  private fun createNotificationChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val channel =
        NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
          )
          .apply { description = getString(R.string.notification_channel_description) }
      val manager = getSystemService(NotificationManager::class.java)
      manager?.createNotificationChannel(channel)
    }
  }

  private fun buildNotification(localIp: String): Notification {
    val openAppIntent =
      PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val stopServiceIntent =
      PendingIntent.getService(
        this,
        1,
        Intent(this, CastBackgroundService::class.java).apply { action = ACTION_STOP },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle(getString(R.string.notification_title))
      .setContentText(getString(R.string.notification_text_template, localIp))
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setContentIntent(openAppIntent)
      .addAction(
        android.R.drawable.ic_media_pause,
        getString(R.string.notification_action_stop),
        stopServiceIntent,
      )
      .build()
  }
}

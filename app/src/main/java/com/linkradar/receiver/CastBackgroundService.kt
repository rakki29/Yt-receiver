package com.linkradar.receiver

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.R
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Persistent Foreground Service keeping the Wi-Fi MulticastLock and WakeLock active while running
 * the SSDP responder (UDP :1900) and DIAL HTTP server (TCP :8008) on background threads.
 *
 * Uses SYSTEM_ALERT_WINDOW + transparent YouTubeLaunchBridgeActivity + Android 14+
 * ActivityOptions to launch YouTube into the foreground even when Linkradar Receiver is minimized,
 * falling back to an IMPORTANCE_HIGH heads-up notification if blocked by OS policy.
 */
class CastBackgroundService : Service() {

  companion object {
    private const val TAG = "CastBackgroundService"
    private const val NOTIFICATION_ID = 1001
    private const val HEADS_UP_NOTIFICATION_ID = 1002
    private const val CHANNEL_ID = "linkradar_cast_channel"
    private const val HEADS_UP_CHANNEL_ID = "linkradar_cast_heads_up"
    private const val OVERLAY_HOLD_MS = 1400L
    private const val BRIDGE_VERIFY_DELAY_MS = 900L
    private const val PAIRING_COALESCE_DELAY_MS = 120L

    const val ACTION_START = "com.linkradar.receiver.action.START"
    const val ACTION_STOP = "com.linkradar.receiver.action.STOP"
  }

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val mainHandler = Handler(Looper.getMainLooper())

  private var multicastLock: WifiManager.MulticastLock? = null
  private var wakeLock: PowerManager.WakeLock? = null
  private var ssdpResponder: SsdpResponder? = null
  private var dialHttpServer: DialHttpServer? = null
  private var networkCallback: ConnectivityManager.NetworkCallback? = null
  private var isStarted = false
  private var pendingLaunchRunnable: Runnable? = null
  private var pendingWakeRequest: YouTubeDialLaunchRequest? = null
  private var lastActiveLabel: String? = null
  private var currentSessionStatusLine: String? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    createNotificationChannels()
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
      registerNetworkCallback()
    }

    return START_STICKY
  }

  override fun onDestroy() {
    isStarted = false
    unregisterNetworkCallback()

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

    mainHandler.removeCallbacksAndMessages(null)
    pendingLaunchRunnable = null
    pendingWakeRequest = null
    lastActiveLabel = null
    currentSessionStatusLine = null
    releaseLocks()
    serviceScope.cancel()
    ReceiverTelemetry.markServiceStopped()
    super.onDestroy()
  }

  private fun promoteToForeground(localIp: String) {
    val notification = buildNotification(localIp, currentSessionStatusLine)
    val serviceType =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
      } else {
        0
      }
    ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
  }

  private fun refreshNotification(localIp: String, sessionStatusLine: String? = currentSessionStatusLine) {
    currentSessionStatusLine = sessionStatusLine
    val manager = getSystemService(NotificationManager::class.java) ?: return
    manager.notify(NOTIFICATION_ID, buildNotification(localIp, sessionStatusLine))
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
          mainHandler.post { handleYouTubeCastEvent(request) }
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

  private fun registerNetworkCallback() {
    val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
    val request =
      NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
        .build()

    val callback =
      object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
          handleNetworkUpdate()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
          handleNetworkUpdate()
        }
      }

    try {
      cm.registerNetworkCallback(request, callback)
      networkCallback = callback
    } catch (e: Exception) {
      Log.w(TAG, "Failed to register NetworkCallback", e)
    }
  }

  private fun unregisterNetworkCallback() {
    val callback = networkCallback ?: return
    networkCallback = null
    try {
      val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
      cm?.unregisterNetworkCallback(callback)
    } catch (_: Exception) {
    }
  }

  private fun handleNetworkUpdate() {
    val updatedIp = NetworkUtils.resolveLocalIpv4Address(applicationContext)
    ReceiverTelemetry.updateLocalIp(updatedIp)
    refreshNotification(updatedIp)
    ssdpResponder?.refreshNetworkBinding(serviceScope)
  }

  private fun handleYouTubeCastEvent(request: YouTubeDialLaunchRequest) {
    val localIp = NetworkUtils.resolveLocalIpv4Address(applicationContext)

    when (request.action) {
      YouTubeDialAction.STOP -> {
        pendingLaunchRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingLaunchRunnable = null
        pendingWakeRequest = null
        lastActiveLabel = null
        getSystemService(NotificationManager::class.java)?.cancel(HEADS_UP_NOTIFICATION_ID)
        refreshNotification(localIp, sessionStatusLine = null)
        return
      }

      YouTubeDialAction.PAUSE -> {
        pendingLaunchRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingLaunchRunnable = null
        val label = request.videoId ?: lastActiveLabel ?: request.pairingCode ?: "YouTube"
        lastActiveLabel = label
        refreshNotification(
          localIp,
          sessionStatusLine = "Paused ($label) • Keeping phone paired ($localIp)",
        )
        ReceiverTelemetry.appendLog(
          "DIAL",
          "Paused in background ($label) — keeping DIAL pairing session active",
        )
        return
      }

      YouTubeDialAction.PLAY_OR_CAST,
      YouTubeDialAction.RESUME_WAKE -> {
        val label = request.videoId ?: lastActiveLabel ?: request.pairingCode ?: "YouTube"
        lastActiveLabel = label
        refreshNotification(
          localIp,
          sessionStatusLine = "Active cast ($label) • Listening on $localIp",
        )

        if (!request.videoId.isNullOrBlank()) {
          // Cancel any queued pairing-only wake and promote immediately with the video ID.
          val bufferedPairing = pendingWakeRequest?.pairingCode
          pendingLaunchRunnable?.let { mainHandler.removeCallbacks(it) }
          pendingLaunchRunnable = null
          pendingWakeRequest = null

          val mergedRequest =
            if (request.pairingCode.isNullOrBlank() && !bufferedPairing.isNullOrBlank()) {
              request.copy(pairingCode = bufferedPairing)
            } else {
              request
            }
          launchYouTubeInForeground(mergedRequest)
          return
        }

        // Briefly coalesce bare pairing/wake POSTs in case a video ID arrives right behind it.
        val mergedWake =
          pendingWakeRequest?.let { previous ->
            request.copy(
              pairingCode = request.pairingCode ?: previous.pairingCode,
              playlistId = request.playlistId ?: previous.playlistId,
            )
          } ?: request
        pendingWakeRequest = mergedWake
        pendingLaunchRunnable?.let { mainHandler.removeCallbacks(it) }
        val wakeRunnable =
          Runnable {
            pendingLaunchRunnable = null
            val toDispatch = pendingWakeRequest ?: mergedWake
            pendingWakeRequest = null
            launchYouTubeInForeground(toDispatch)
          }
        pendingLaunchRunnable = wakeRunnable
        mainHandler.postDelayed(wakeRunnable, PAIRING_COALESCE_DELAY_MS)
      }
    }
  }

  private fun launchYouTubeInForeground(request: YouTubeDialLaunchRequest) {
    val targetLabel = request.videoId ?: request.pairingCode ?: "YouTube App"
    val hasOverlayPermission =
      Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)

    // Briefly attach a 1x1 invisible overlay window when SYSTEM_ALERT_WINDOW is granted so
    // OEM Android TV firmwares recognize an active visible window during background launch.
    if (hasOverlayPermission) {
      pulseInvisibleOverlayWindow()
    }

    val token = LaunchBridgeTracker.createToken()
    val bridgeIntent = YouTubeLaunchBridgeActivity.createBridgeIntent(this, request, token)

    val launched = tryStartViaBridge(bridgeIntent)
    if (!launched) {
      LaunchBridgeTracker.consumeIfStillPending(token)
      val directSuccess = DialHttpServer.launchYouTubeToForeground(this, request)
      if (!directSuccess) {
        postHeadsUpLaunchNotification(request)
      }
      return
    }

    // Verify the bridge Activity actually came to the foreground; Android 14+ may drop BAL silently.
    mainHandler.postDelayed(
      {
        if (LaunchBridgeTracker.consumeIfStillPending(token)) {
          ReceiverTelemetry.appendLog(
            "DIAL",
            "OS suppressed background launch for '$targetLabel'; posting heads-up shortcut",
            isError = true,
          )
          postHeadsUpLaunchNotification(request)
        }
      },
      BRIDGE_VERIFY_DELAY_MS,
    )
  }

  private fun tryStartViaBridge(bridgeIntent: Intent): Boolean {
    return try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        val pendingIntent =
          PendingIntent.getActivity(
            this,
            (System.currentTimeMillis() and 0x7FFFFFFF).toInt(),
            bridgeIntent,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE,
          )
        val options =
          ActivityOptions.makeBasic()
            .setPendingIntentBackgroundActivityStartMode(
              ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
            )
        pendingIntent.send(options.toBundle())
      } else {
        startActivity(bridgeIntent)
      }
      true
    } catch (e: PendingIntent.CanceledException) {
      Log.w(TAG, "Bridge PendingIntent canceled, trying direct startActivity", e)
      runCatching { startActivity(bridgeIntent) }.isSuccess
    } catch (e: SecurityException) {
      Log.w(TAG, "Bridge startActivity blocked by BAL policy", e)
      false
    } catch (e: Exception) {
      Log.w(TAG, "Bridge launch error: ${e.message}")
      false
    }
  }

  private fun pulseInvisibleOverlayWindow() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
      return
    }
    try {
      val windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
      val overlayView = View(applicationContext)
      val windowType =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
          WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
          @Suppress("DEPRECATION")
          WindowManager.LayoutParams.TYPE_PHONE
        }

      val params =
        WindowManager.LayoutParams(
            1,
            1,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
              WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
              WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
              WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
          )
          .apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
          }

      windowManager.addView(overlayView, params)
      mainHandler.postDelayed(
        {
          runCatching {
            if (overlayView.isAttachedToWindow) {
              windowManager.removeViewImmediate(overlayView)
            }
          }
        },
        OVERLAY_HOLD_MS,
      )
    } catch (e: Exception) {
      Log.w(TAG, "Transient overlay window skipped: ${e.message}")
    }
  }

  private fun postHeadsUpLaunchNotification(request: YouTubeDialLaunchRequest) {
    val (youtubeIntent, _) = DialHttpServer.buildYouTubeLaunchIntent(this, request)

    val launchPendingIntent =
      PendingIntent.getActivity(
        this,
        (System.currentTimeMillis() and 0x7FFFFFFF).toInt(),
        youtubeIntent,
        PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val contentText =
      if (!request.videoId.isNullOrBlank()) {
        getString(R.string.heads_up_text_video, request.videoId)
      } else {
        getString(R.string.heads_up_text_generic)
      }

    val notification =
      NotificationCompat.Builder(this, HEADS_UP_CHANNEL_ID)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle(getString(R.string.heads_up_title))
        .setContentText(contentText)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
        .setDefaults(NotificationCompat.DEFAULT_ALL)
        .setAutoCancel(true)
        .setContentIntent(launchPendingIntent)
        .addAction(
          android.R.drawable.ic_media_play,
          getString(R.string.heads_up_action_open),
          launchPendingIntent,
        )
        .build()

    val manager = getSystemService(NotificationManager::class.java) ?: return
    manager.notify(HEADS_UP_NOTIFICATION_ID, notification)
    ReceiverTelemetry.recordCastLaunch(
      request.videoId ?: request.pairingCode ?: "YouTube App",
      "Posted high-priority shortcut notification",
    )
  }

  private fun createNotificationChannels() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val manager = getSystemService(NotificationManager::class.java) ?: return

      val serviceChannel =
        NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
          )
          .apply { description = getString(R.string.notification_channel_description) }

      val headsUpChannel =
        NotificationChannel(
            HEADS_UP_CHANNEL_ID,
            getString(R.string.heads_up_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
          )
          .apply {
            description = getString(R.string.heads_up_channel_description)
            enableVibration(true)
          }

      manager.createNotificationChannel(serviceChannel)
      manager.createNotificationChannel(headsUpChannel)
    }
  }

  private fun buildNotification(
    localIp: String,
    sessionStatusLine: String? = null,
  ): Notification {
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

    val bodyText =
      sessionStatusLine ?: getString(R.string.notification_text_template, localIp)

    return NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(R.mipmap.ic_launcher)
      .setContentTitle(getString(R.string.notification_title))
      .setContentText(bodyText)
      .setCategory(NotificationCompat.CATEGORY_SERVICE)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
      .setContentIntent(openAppIntent)
      .addAction(
        android.R.drawable.ic_media_pause,
        getString(R.string.notification_action_stop),
        stopServiceIntent,
      )
      .build()
  }
}

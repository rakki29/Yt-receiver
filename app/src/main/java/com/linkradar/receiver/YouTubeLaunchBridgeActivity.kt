package com.linkradar.receiver

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks whether YouTubeLaunchBridgeActivity actually entered the foreground, allowing
 * CastBackgroundService to detect silent Android 14+ background launch blocks and fall back
 * to a high-priority heads-up notification.
 */
object LaunchBridgeTracker {
  private val nextToken = AtomicLong(1L)
  private val pendingTokens = ConcurrentHashMap.newKeySet<Long>()

  fun createToken(): Long {
    val token = nextToken.getAndIncrement()
    pendingTokens.add(token)
    return token
  }

  fun markEntered(token: Long) {
    pendingTokens.remove(token)
  }

  fun consumeIfStillPending(token: Long): Boolean {
    return pendingTokens.remove(token)
  }
}

object YouTubeLaunchHelper {
  private val YOUTUBE_TV_PACKAGES =
    listOf(
      "com.google.android.youtube.tv",
      "com.google.android.youtube",
      "com.teamsmart.videomanager.tv",
      "com.liskovsoft.smarttubetv.beta",
      "com.liskovsoft.smarttubetv",
    )

  fun findInstalledYouTubePackage(context: Context): String? {
    val pm = context.packageManager
    val probeUri = Uri.parse("https://www.youtube.com/watch?v=dQw4w9WgXcQ")
    for (pkg in YOUTUBE_TV_PACKAGES) {
      val probe = Intent(Intent.ACTION_VIEW, probeUri).apply { setPackage(pkg) }
      if (
        probe.resolveActivity(pm) != null ||
          pm.getLeanbackLaunchIntentForPackage(pkg) != null ||
          pm.getLaunchIntentForPackage(pkg) != null
      ) {
        return pkg
      }
    }
    return null
  }

  fun buildYouTubeLaunchIntent(
    context: Context,
    videoId: String?,
    pairingCode: String?,
    startSeconds: Int,
  ): Pair<Intent, String?> {
    val resolvedPackage = findInstalledYouTubePackage(context)

    val intent =
      when {
        !videoId.isNullOrBlank() -> {
          val watchUrl =
            buildString {
              append("https://www.youtube.com/watch?v=").append(videoId)
              if (startSeconds > 0) {
                append("&t=").append(startSeconds).append("s")
              }
            }
          Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl)).apply {
            if (resolvedPackage != null) {
              setPackage(resolvedPackage)
            }
            putExtra(Intent.EXTRA_TEXT, watchUrl)
          }
        }

        !pairingCode.isNullOrBlank() -> {
          val pairingUri =
            Uri.parse("https://www.youtube.com/tv?pairingCode=${Uri.encode(pairingCode)}")
          Intent(Intent.ACTION_VIEW, pairingUri).apply {
            if (resolvedPackage != null) {
              setPackage(resolvedPackage)
            }
            putExtra("pairingCode", pairingCode)
          }
        }

        else -> {
          val pkgLauncher =
            resolvedPackage?.let { pkg ->
              context.packageManager.getLeanbackLaunchIntentForPackage(pkg)
                ?: context.packageManager.getLaunchIntentForPackage(pkg)
            }
          pkgLauncher ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com"))
        }
      }.apply {
        addFlags(
          Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_SINGLE_TOP or
            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
        )
      }

    return intent to resolvedPackage
  }
}

/**
 * Transparent trampoline Activity used by CastBackgroundService when SYSTEM_ALERT_WINDOW is
 * granted. Because this Activity briefly holds foreground focus, starting YouTube from inside
 * onCreate() bypasses OEM restrictions on launching third-party apps from a background Service.
 */
class YouTubeLaunchBridgeActivity : Activity() {

  companion object {
    private const val TAG = "YouTubeLaunchBridge"
    const val EXTRA_VIDEO_ID = "extra_video_id"
    const val EXTRA_PAIRING_CODE = "extra_pairing_code"
    const val EXTRA_START_SECONDS = "extra_start_seconds"
    const val EXTRA_LAUNCH_TOKEN = "extra_launch_token"

    fun createBridgeIntent(
      context: Context,
      request: YouTubeDialLaunchRequest,
      token: Long,
    ): Intent {
      return Intent(context, YouTubeLaunchBridgeActivity::class.java).apply {
        putExtra(EXTRA_VIDEO_ID, request.videoId)
        putExtra(EXTRA_PAIRING_CODE, request.pairingCode)
        putExtra(EXTRA_START_SECONDS, request.startSeconds)
        putExtra(EXTRA_LAUNCH_TOKEN, token)
        addFlags(
          Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_NO_ANIMATION,
        )
      }
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    handleBridgeIntent(intent)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    handleBridgeIntent(intent)
  }

  private fun handleBridgeIntent(incoming: Intent?) {
    val token = incoming?.getLongExtra(EXTRA_LAUNCH_TOKEN, -1L) ?: -1L
    if (token > 0L) {
      LaunchBridgeTracker.markEntered(token)
    }

    val videoId = incoming?.getStringExtra(EXTRA_VIDEO_ID)
    val pairingCode = incoming?.getStringExtra(EXTRA_PAIRING_CODE)
    val startSeconds = incoming?.getIntExtra(EXTRA_START_SECONDS, 0) ?: 0
    val targetLabel = videoId ?: pairingCode ?: "YouTube App"

    val (youtubeIntent, resolvedPackage) =
      YouTubeLaunchHelper.buildYouTubeLaunchIntent(
        context = this,
        videoId = videoId,
        pairingCode = pairingCode,
        startSeconds = startSeconds,
      )

    try {
      startActivity(youtubeIntent)
      val pkgLabel = resolvedPackage ?: "default handler"
      ReceiverTelemetry.recordCastLaunch(targetLabel, "Foreground bridge -> $pkgLabel")
    } catch (e: ActivityNotFoundException) {
      Log.w(TAG, "No YouTube player installed", e)
      ReceiverTelemetry.recordCastLaunch(targetLabel, "No YouTube player installed on device")
    } catch (e: Exception) {
      Log.e(TAG, "Bridge launch failed", e)
      ReceiverTelemetry.appendLog("DIAL", "Bridge launch failed: ${e.message}", isError = true)
    } finally {
      finishWithoutAnimation()
    }
  }

  private fun finishWithoutAnimation() {
    finish()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
      overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
      overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
    } else {
      @Suppress("DEPRECATION")
      overridePendingTransition(0, 0)
    }
  }
}

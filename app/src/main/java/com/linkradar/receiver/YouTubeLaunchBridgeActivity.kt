package com.linkradar.receiver

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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

/**
 * Transparent trampoline Activity used by CastBackgroundService when SYSTEM_ALERT_WINDOW is
 * granted. Holds foreground focus briefly while launching or reordering YouTube's task to the
 * front, and finishes only once YouTube pauses it (or after a short safety timeout) so the TV
 * launcher cannot reclaim focus during a warm resume.
 */
class YouTubeLaunchBridgeActivity : Activity() {

  companion object {
    private const val FINISH_TIMEOUT_MS = 900L
    const val EXTRA_VIDEO_ID = "extra_video_id"
    const val EXTRA_PAIRING_CODE = "extra_pairing_code"
    const val EXTRA_PLAYLIST_ID = "extra_playlist_id"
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
        putExtra(EXTRA_PLAYLIST_ID, request.playlistId)
        putExtra(EXTRA_START_SECONDS, request.startSeconds)
        putExtra(EXTRA_LAUNCH_TOKEN, token)
        addFlags(
          Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
            Intent.FLAG_ACTIVITY_SINGLE_TOP or
            Intent.FLAG_ACTIVITY_NO_ANIMATION,
        )
      }
    }
  }

  private val mainHandler = Handler(Looper.getMainLooper())
  private val finishRunnable = Runnable { finishWithoutAnimation() }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    handleBridgeIntent(intent)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    handleBridgeIntent(intent)
  }

  override fun onStop() {
    super.onStop()
    mainHandler.removeCallbacks(finishRunnable)
    finishWithoutAnimation()
  }

  override fun onDestroy() {
    mainHandler.removeCallbacks(finishRunnable)
    super.onDestroy()
  }

  private fun handleBridgeIntent(incoming: Intent?) {
    val token = incoming?.getLongExtra(EXTRA_LAUNCH_TOKEN, -1L) ?: -1L
    if (token > 0L) {
      LaunchBridgeTracker.markEntered(token)
    }

    val request =
      YouTubeDialLaunchRequest(
        videoId = incoming?.getStringExtra(EXTRA_VIDEO_ID),
        pairingCode = incoming?.getStringExtra(EXTRA_PAIRING_CODE),
        playlistId = incoming?.getStringExtra(EXTRA_PLAYLIST_ID),
        startSeconds = incoming?.getIntExtra(EXTRA_START_SECONDS, 0) ?: 0,
      )

    val launched = DialHttpServer.launchYouTubeToForeground(this, request)
    mainHandler.removeCallbacks(finishRunnable)
    if (!launched) {
      finishWithoutAnimation()
    } else {
      // Wait briefly for YouTube's warm/cold task to take foreground focus before closing bridge.
      mainHandler.postDelayed(finishRunnable, FINISH_TIMEOUT_MS)
    }
  }

  private fun finishWithoutAnimation() {
    if (isFinishing) return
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

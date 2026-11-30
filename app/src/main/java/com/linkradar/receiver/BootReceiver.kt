package com.linkradar.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Starts CastBackgroundService automatically in the foreground when the Android TV Box finishes
 * booting or resumes from quickboot, without requiring MainActivity to be opened.
 */
class BootReceiver : BroadcastReceiver() {

  companion object {
    private const val TAG = "BootReceiver"
    private const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
    private const val ACTION_HTC_QUICKBOOT_POWERON = "com.htc.intent.action.QUICKBOOT_POWERON"
  }

  override fun onReceive(context: Context, intent: Intent?) {
    val action = intent?.action ?: return
    val isBootAction =
      action == Intent.ACTION_BOOT_COMPLETED ||
        action == ACTION_QUICKBOOT_POWERON ||
        action == ACTION_HTC_QUICKBOOT_POWERON

    if (!isBootAction) {
      return
    }

    Log.i(TAG, "Received boot broadcast ($action); starting CastBackgroundService")
    ReceiverTelemetry.appendLog("BOOT", "Device boot detected ($action) — starting receiver")

    val serviceIntent =
      Intent(context, CastBackgroundService::class.java).apply {
        this.action = CastBackgroundService.ACTION_START
      }

    try {
      ContextCompat.startForegroundService(context, serviceIntent)
    } catch (e: Exception) {
      Log.e(TAG, "Unable to start CastBackgroundService on boot", e)
      ReceiverTelemetry.appendLog(
        "BOOT",
        "Auto-start blocked by OS policy: ${e.message}",
        isError = true,
      )
    }
  }
}

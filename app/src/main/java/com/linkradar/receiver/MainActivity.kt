package com.linkradar.receiver

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.R
import com.example.ui.theme.AmberContainer
import com.example.ui.theme.AmberWarning
import com.example.ui.theme.CrimsonStop
import com.example.ui.theme.DeepObsidian
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.ElectricCyanContainer
import com.example.ui.theme.EmeraldContainer
import com.example.ui.theme.EmeraldLive
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LinkradarReceiverTheme
import com.example.ui.theme.RadarBlue
import com.example.ui.theme.SlateBorder
import com.example.ui.theme.SlateSurface
import com.example.ui.theme.SlateSurfaceElevated
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.flow.StateFlow

class ReceiverViewModel : ViewModel() {
  val receiverState: StateFlow<ReceiverState> = ReceiverTelemetry.state

  fun refreshNetworkAddress(context: Context) {
    val ip = NetworkUtils.resolveLocalIpv4Address(context.applicationContext)
    ReceiverTelemetry.updateLocalIp(ip)
  }

  fun startReceiver(context: Context) {
    val intent =
      Intent(context, CastBackgroundService::class.java).apply {
        action = CastBackgroundService.ACTION_START
      }
    ContextCompat.startForegroundService(context, intent)
  }

  fun stopReceiver(context: Context) {
    val intent =
      Intent(context, CastBackgroundService::class.java).apply {
        action = CastBackgroundService.ACTION_STOP
      }
    context.stopService(intent)
  }
}

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      LinkradarReceiverTheme {
        val receiverViewModel: ReceiverViewModel = viewModel()
        ReceiverDashboardScreen(viewModel = receiverViewModel)
      }
    }
  }
}

@Composable
fun ReceiverDashboardScreen(viewModel: ReceiverViewModel) {
  val state by viewModel.receiverState.collectAsStateWithLifecycle()
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current

  var canDrawOverlays by remember { mutableStateOf(checkOverlayPermission(context)) }
  var overlaySettingsSupported by remember { mutableStateOf(isOverlaySettingsSupported(context)) }
  var hideUnsupportedBanner by remember { mutableStateOf(!overlaySettingsSupported && !canDrawOverlays) }

  DisposableEffect(lifecycleOwner) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) {
        canDrawOverlays = checkOverlayPermission(context)
        overlaySettingsSupported = isOverlaySettingsSupported(context)
        if (!overlaySettingsSupported && !canDrawOverlays) {
          hideUnsupportedBanner = true
        }
        viewModel.refreshNetworkAddress(context)
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }

  val notificationPermissionLauncher =
    rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
      viewModel.startReceiver(context)
    }

  val onStartClick: () -> Unit = {
    if (
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
          PackageManager.PERMISSION_GRANTED
    ) {
      notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    } else {
      viewModel.startReceiver(context)
    }
  }

  val onStopClick: () -> Unit = { viewModel.stopReceiver(context) }

  val onOpenOverlaySettings: () -> Unit = {
    val adbHint =
      "Overlay settings unsupported on this TV. Grant via ADB: adb shell appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow"

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      val packageIntent =
        Intent(
          Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
          Uri.parse("package:${context.packageName}"),
        )
      val genericIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
      val pm = context.packageManager

      val targetIntent =
        when {
          packageIntent.resolveActivity(pm) != null -> packageIntent
          genericIntent.resolveActivity(pm) != null -> genericIntent
          else -> null
        }

      if (targetIntent == null) {
        hideUnsupportedBanner = true
        ReceiverTelemetry.appendLog("PERMS", adbHint)
        Toast.makeText(context, adbHint, Toast.LENGTH_LONG).show()
      } else {
        try {
          context.startActivity(targetIntent)
        } catch (_: ActivityNotFoundException) {
          hideUnsupportedBanner = true
          ReceiverTelemetry.appendLog("PERMS", adbHint)
          Toast.makeText(context, adbHint, Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
          hideUnsupportedBanner = true
          ReceiverTelemetry.appendLog("PERMS", adbHint)
          Toast.makeText(context, adbHint, Toast.LENGTH_LONG).show()
        }
      }
    }
  }

  Scaffold(
    containerColor = DeepObsidian,
    contentWindowInsets = WindowInsets.safeDrawing,
  ) { innerPadding ->
    Box(
      modifier =
        Modifier.fillMaxSize()
          .background(
            Brush.radialGradient(
              colors = listOf(Color(0xFF0E1B33), DeepObsidian),
            )
          )
          .padding(innerPadding)
    ) {
      BoxWithConstraints(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 20.dp)
      ) {
        val isWideTvLayout = maxWidth >= 760.dp

        if (isWideTvLayout) {
          Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
          ) {
            Column(
              modifier = Modifier.weight(1.05f).fillMaxHeight().verticalScroll(rememberScrollState()),
              verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
              ReceiverHeroCard(state = state)
              ReceiverControlRow(
                isRunning = state.isRunning,
                onStartClick = onStartClick,
                onStopClick = onStopClick,
              )
              TelemetryGrid(state = state)
              if (canDrawOverlays || !hideUnsupportedBanner) {
                OverlayPermissionCard(
                  canDrawOverlays = canDrawOverlays,
                  onGrantClick = onOpenOverlaySettings,
                )
              }
            }

            LiveTelemetryLogCard(
              logs = state.logs,
              modifier = Modifier.weight(0.95f).fillMaxHeight(),
            )
          }
        } else {
          Column(
            modifier =
              Modifier.widthIn(max = 600.dp)
                .align(Alignment.TopCenter)
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
          ) {
            ReceiverHeroCard(state = state)
            ReceiverControlRow(
              isRunning = state.isRunning,
              onStartClick = onStartClick,
              onStopClick = onStopClick,
            )
            TelemetryGrid(state = state)
            if (canDrawOverlays || !hideUnsupportedBanner) {
              OverlayPermissionCard(
                canDrawOverlays = canDrawOverlays,
                onGrantClick = onOpenOverlaySettings,
              )
            }
            LiveTelemetryLogCard(
              logs = state.logs,
              modifier = Modifier.fillMaxWidth().height(260.dp),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun ReceiverHeroCard(state: ReceiverState) {
  val statusColor by
    animateColorAsState(
      targetValue = if (state.isRunning) EmeraldLive else TextSecondary,
      label = "statusColor",
    )
  val badgeContainer by
    animateColorAsState(
      targetValue = if (state.isRunning) EmeraldContainer else SlateSurfaceElevated,
      label = "badgeContainer",
    )

  Card(
    colors = CardDefaults.cardColors(containerColor = SlateSurface),
    border = BorderStroke(1.dp, if (state.isRunning) ElectricCyan.copy(alpha = 0.45f) else SlateBorder),
    shape = MaterialTheme.shapes.large,
    modifier = Modifier.fillMaxWidth().testTag("hero_status_card"),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(20.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(18.dp),
    ) {
      RadarPulseIndicator(isActive = state.isRunning)

      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Surface(
          color = badgeContainer,
          shape = RoundedCornerShape(999.dp),
        ) {
          Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Box(
              modifier = Modifier.size(8.dp).clip(CircleShape).background(statusColor)
            )
            Text(
              text =
                if (state.isRunning) {
                  stringResource(R.string.service_status_active)
                } else {
                  stringResource(R.string.service_status_stopped)
                },
              style = MaterialTheme.typography.labelMedium,
              color = statusColor,
              modifier = Modifier.testTag("service_status_label"),
            )
          }
        }

        Text(
          text = stringResource(R.string.app_name),
          style = MaterialTheme.typography.headlineMedium,
          color = TextPrimary,
        )
        Text(
          text = state.statusMessage,
          style = MaterialTheme.typography.bodyMedium,
          color = TextSecondary,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

@Composable
private fun RadarPulseIndicator(isActive: Boolean) {
  val infiniteTransition = rememberInfiniteTransition(label = "radarPulse")
  val pulseProgress by
    infiniteTransition.animateFloat(
      initialValue = 0f,
      targetValue = 1f,
      animationSpec =
        infiniteRepeatable(
          animation = tween(durationMillis = 1900, easing = FastOutSlowInEasing),
          repeatMode = RepeatMode.Restart,
        ),
      label = "pulseProgress",
    )

  Box(modifier = Modifier.size(64.dp), contentAlignment = Alignment.Center) {
    Canvas(modifier = Modifier.fillMaxSize()) {
      val maxRadius = size.minDimension / 2f
      drawCircle(
        color = if (isActive) ElectricCyanContainer else SlateSurfaceElevated,
        radius = maxRadius * 0.72f,
      )
      if (isActive) {
        drawCircle(
          color = ElectricCyan.copy(alpha = (1f - pulseProgress) * 0.55f),
          radius = maxRadius * (0.5f + 0.5f * pulseProgress),
          style = Stroke(width = 2.5.dp.toPx()),
        )
      }
    }
    Icon(
      imageVector = if (isActive) Icons.Rounded.CastConnected else Icons.Rounded.Radar,
      contentDescription = stringResource(R.string.app_name),
      tint = if (isActive) ElectricCyan else TextSecondary,
      modifier = Modifier.size(28.dp),
    )
  }
}

@Composable
private fun ReceiverControlRow(
  isRunning: Boolean,
  onStartClick: () -> Unit,
  onStopClick: () -> Unit,
) {
  val startInteraction = remember { MutableInteractionSource() }
  val startFocused by startInteraction.collectIsFocusedAsState()

  val stopInteraction = remember { MutableInteractionSource() }
  val stopFocused by stopInteraction.collectIsFocusedAsState()

  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Button(
      onClick = onStartClick,
      enabled = !isRunning,
      interactionSource = startInteraction,
      contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
      colors =
        ButtonDefaults.buttonColors(
          containerColor = ElectricCyan,
          contentColor = DeepObsidian,
          disabledContainerColor = SlateSurfaceElevated,
          disabledContentColor = TextMuted,
        ),
      border = if (startFocused) BorderStroke(2.5.dp, TextPrimary) else null,
      shape = MaterialTheme.shapes.medium,
      modifier =
        Modifier.weight(1f)
          .minimumInteractiveComponentSize()
          .testTag("start_receiver_button"),
    ) {
      Icon(
        imageVector = Icons.Rounded.PlayArrow,
        contentDescription = null,
        modifier = Modifier.size(20.dp),
      )
      Spacer(modifier = Modifier.width(8.dp))
      Text(
        text = stringResource(R.string.action_start_service),
        style = MaterialTheme.typography.labelLarge,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }

    OutlinedButton(
      onClick = onStopClick,
      enabled = isRunning,
      interactionSource = stopInteraction,
      contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
      colors =
        ButtonDefaults.outlinedButtonColors(
          containerColor = if (isRunning) CrimsonStop.copy(alpha = 0.14f) else Color.Transparent,
          contentColor = if (isRunning) CrimsonStop else TextMuted,
          disabledContentColor = TextMuted,
        ),
      border =
        BorderStroke(
          width = if (stopFocused) 2.5.dp else 1.dp,
          color =
            when {
              stopFocused -> TextPrimary
              isRunning -> CrimsonStop.copy(alpha = 0.65f)
              else -> SlateBorder
            },
        ),
      shape = MaterialTheme.shapes.medium,
      modifier =
        Modifier.weight(1f)
          .minimumInteractiveComponentSize()
          .testTag("stop_receiver_button"),
    ) {
      Icon(
        imageVector = Icons.Rounded.Stop,
        contentDescription = null,
        modifier = Modifier.size(20.dp),
      )
      Spacer(modifier = Modifier.width(8.dp))
      Text(
        text = stringResource(R.string.action_stop_service),
        style = MaterialTheme.typography.labelLarge,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
private fun TelemetryGrid(state: ReceiverState) {
  Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      TelemetryMetricCard(
        icon = Icons.Rounded.Wifi,
        label = stringResource(R.string.label_dial_endpoint),
        value = "http://${state.localIpAddress}:${state.dialPort}",
        accent = ElectricCyan,
        modifier = Modifier.weight(1f),
      )
      TelemetryMetricCard(
        icon = Icons.Rounded.Sensors,
        label = stringResource(R.string.label_ssdp_multicast),
        value = "239.255.255.250:${state.ssdpPort}",
        accent = if (state.multicastLockHeld) EmeraldLive else RadarBlue,
        modifier = Modifier.weight(1f),
      )
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      TelemetryMetricCard(
        icon = Icons.Rounded.Radar,
        label = stringResource(R.string.label_discovery_hits),
        value = "${state.discoveryResponsesSent} M-SEARCH",
        accent = RadarBlue,
        modifier = Modifier.weight(1f),
      )
      TelemetryMetricCard(
        icon = Icons.Rounded.CastConnected,
        label = stringResource(R.string.label_last_video),
        value = state.lastVideoId ?: stringResource(R.string.none_yet),
        accent = if (state.lastVideoId != null) EmeraldLive else TextSecondary,
        modifier = Modifier.weight(1f),
      )
    }
  }
}

@Composable
private fun TelemetryMetricCard(
  icon: ImageVector,
  label: String,
  value: String,
  accent: Color,
  modifier: Modifier = Modifier,
) {
  Card(
    colors = CardDefaults.cardColors(containerColor = SlateSurface),
    border = BorderStroke(1.dp, SlateBorder),
    shape = MaterialTheme.shapes.medium,
    modifier = modifier,
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Icon(
          imageVector = icon,
          contentDescription = null,
          tint = accent,
          modifier = Modifier.size(16.dp),
        )
        Text(
          text = label,
          style = MaterialTheme.typography.bodyMedium,
          color = TextSecondary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      Text(
        text = value,
        style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFontFamily),
        color = TextPrimary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
private fun OverlayPermissionCard(
  canDrawOverlays: Boolean,
  onGrantClick: () -> Unit,
) {
  val interactionSource = remember { MutableInteractionSource() }
  val isFocused by interactionSource.collectIsFocusedAsState()

  Card(
    colors =
      CardDefaults.cardColors(
        containerColor = if (canDrawOverlays) EmeraldContainer.copy(alpha = 0.55f) else AmberContainer
      ),
    border =
      BorderStroke(
        width = if (isFocused) 2.dp else 1.dp,
        color =
          when {
            isFocused -> TextPrimary
            canDrawOverlays -> EmeraldLive.copy(alpha = 0.4f)
            else -> AmberWarning.copy(alpha = 0.5f)
          },
      ),
    shape = MaterialTheme.shapes.medium,
    modifier = Modifier.fillMaxWidth().testTag("overlay_permission_card"),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth().padding(16.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Icon(
        imageVector = if (canDrawOverlays) Icons.Rounded.CheckCircle else Icons.Rounded.Layers,
        contentDescription = null,
        tint = if (canDrawOverlays) EmeraldLive else AmberWarning,
        modifier = Modifier.size(22.dp),
      )

      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = stringResource(R.string.overlay_permission_title),
          style = MaterialTheme.typography.titleMedium,
          color = TextPrimary,
        )
        Text(
          text =
            if (canDrawOverlays) {
              stringResource(R.string.overlay_permission_granted)
            } else {
              stringResource(R.string.overlay_permission_missing)
            },
          style = MaterialTheme.typography.bodyMedium,
          color = TextSecondary,
        )
      }

      if (!canDrawOverlays) {
        OutlinedButton(
          onClick = onGrantClick,
          interactionSource = interactionSource,
          border = BorderStroke(1.dp, if (isFocused) TextPrimary else AmberWarning),
          colors = ButtonDefaults.outlinedButtonColors(contentColor = AmberWarning),
          modifier =
            Modifier.minimumInteractiveComponentSize().testTag("grant_overlay_button"),
        ) {
          Text(
            text = "Allow",
            style = MaterialTheme.typography.labelLarge,
          )
        }
      }
    }
  }
}

@Composable
private fun LiveTelemetryLogCard(
  logs: List<ReceiverLogEntry>,
  modifier: Modifier = Modifier,
) {
  Card(
    colors = CardDefaults.cardColors(containerColor = SlateSurface),
    border = BorderStroke(1.dp, SlateBorder),
    shape = MaterialTheme.shapes.large,
    modifier = modifier.testTag("telemetry_log_card"),
  ) {
    Column(modifier = Modifier.fillMaxSize().padding(18.dp)) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.Terminal,
          contentDescription = null,
          tint = ElectricCyan,
          modifier = Modifier.size(18.dp),
        )
        Text(
          text = stringResource(R.string.label_activity_log),
          style = MaterialTheme.typography.titleMedium,
          color = TextPrimary,
        )
      }

      Spacer(modifier = Modifier.height(12.dp))

      if (logs.isEmpty()) {
        Box(
          modifier =
            Modifier.fillMaxSize()
              .clip(MaterialTheme.shapes.medium)
              .background(SlateSurfaceElevated.copy(alpha = 0.5f))
              .padding(20.dp),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            text = stringResource(R.string.empty_activity_log),
            style = MaterialTheme.typography.bodyMedium,
            color = TextSecondary,
          )
        }
      } else {
        LazyColumn(
          modifier = Modifier.fillMaxSize(),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          items(logs, key = { it.id }) { entry ->
            Row(
              modifier =
                Modifier.fillMaxWidth()
                  .clip(MaterialTheme.shapes.small)
                  .background(SlateSurfaceElevated.copy(alpha = 0.65f))
                  .padding(horizontal = 12.dp, vertical = 10.dp),
              horizontalArrangement = Arrangement.spacedBy(10.dp),
              verticalAlignment = Alignment.Top,
            ) {
              Text(
                text = entry.timestamp,
                style = MaterialTheme.typography.labelMedium,
                color = TextMuted,
              )
              Text(
                text = "[${entry.source}]",
                style =
                  MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = if (entry.isError) CrimsonStop else ElectricCyan,
              )
              Text(
                text = entry.message,
                style = MaterialTheme.typography.bodyMedium,
                color = if (entry.isError) CrimsonStop else TextPrimary,
                modifier = Modifier.weight(1f),
              )
            }
          }
        }
      }
    }
  }
}

private fun checkOverlayPermission(context: Context): Boolean {
  return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
    Settings.canDrawOverlays(context)
  } else {
    true
  }
}

private fun isOverlaySettingsSupported(context: Context): Boolean {
  if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
  val pm = context.packageManager
  val packageIntent =
    Intent(
      Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
      Uri.parse("package:${context.packageName}"),
    )
  if (packageIntent.resolveActivity(pm) != null) return true
  val genericIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
  return genericIntent.resolveActivity(pm) != null
}

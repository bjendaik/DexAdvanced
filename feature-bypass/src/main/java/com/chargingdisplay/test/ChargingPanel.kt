package com.chargingdisplay.test

import androidx.compose.ui.res.stringResource
import com.dexadvanced.shizuku.BilingualMessages
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.chargingdisplay.data.ChargingSample
import com.dexadvanced.notifications.HoverTooltips
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class ChargingPanel(private val host: ComponentActivity) {
    private val feature = ChargingFeature.from(host)

    @Composable
    fun Content(heading: @Composable () -> Unit, onAutoWithWiredDisplay: (Boolean) -> Unit) {
        val protection by feature.status.collectAsState()
        val preferences by feature.settings.collectAsState()
        var sample by remember { mutableStateOf<ChargingSample?>(null) }

        LaunchedEffect(host) {
            host.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    sample = withContext(Dispatchers.IO) { feature.deviceSource.read(assumeMilliamps = true) }
                    delay(2_000)
                }
            }
        }

        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 1120.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                heading()
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    if (maxWidth >= 740.dp) {
                        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            PowerCard(sample, Modifier.weight(1f))
                            ProtectionCard(preferences, protection, onAutoWithWiredDisplay, Modifier.weight(1f))
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            PowerCard(sample)
                            ProtectionCard(preferences, protection, onAutoWithWiredDisplay)
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun ProtectionCard(
        settings: BatteryProtectionPreferences,
        status: BatteryProtectionStatus,
        onAutoWithWiredDisplay: (Boolean) -> Unit,
        modifier: Modifier = Modifier,
    ) {
        val editable = !status.running && !status.stopping && !status.restorePending
        var threshold by remember(settings.threshold) { mutableIntStateOf(settings.threshold) }
        val limits = BatteryProtectionLease.LIMITS
        val thresholdLabel = stringResource(R.string.charge_threshold_control)
        Card(
            modifier = modifier.fillMaxWidth(),
            shape = RoundedCornerShape(25.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(stringResource(R.string.charge_limit), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(stringResource(R.string.charge_threshold, status.requestedLimit ?: threshold))
                ChargingTooltip(stringResource(R.string.tip_charge_slider)) {
                    Slider(
                        value = (status.requestedLimit ?: threshold).toFloat(),
                        onValueChange = { threshold = it.roundToInt() },
                        valueRange = limits.first.toFloat()..limits.last.toFloat(),
                        steps = limits.last - limits.first - 1,
                        onValueChangeFinished = {
                            feature.applySettings(feature.settings.value.copy(threshold = threshold))
                        },
                        enabled = editable,
                        modifier = Modifier.semantics { contentDescription = thresholdLabel },
                    )
                }
                Text(stringResource(R.string.charge_limit_hint),
                    style = MaterialTheme.typography.bodySmall)
                ChargingTooltip(stringResource(R.string.tip_charge_auto)) {
                    Row(
                        Modifier.fillMaxWidth().toggleable(settings.autoWithWiredDisplay, role = Role.Switch,
                            onValueChange = onAutoWithWiredDisplay).padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(stringResource(R.string.charge_limit_auto), Modifier.weight(1f))
                        Switch(checked = settings.autoWithWiredDisplay, onCheckedChange = null)
                    }
                }
                Text(when {
                    status.appliedLimit != null -> stringResource(R.string.charge_applied, status.appliedLimit)
                    status.detail.isEmpty() -> stringResource(R.string.charge_limit_inactive)
                    else -> BilingualMessages.localize(host, R.raw.bypass_messages, status.detail)
                })
                ChargingTooltip(stringResource(R.string.tip_charge_toggle)) {
                    OutlinedButton({ feature.toggleProtection(host) }, Modifier.fillMaxWidth(), enabled = !status.stopping) {
                        Text(when {
                            status.stopping -> stringResource(R.string.charge_limit_restoring)
                            status.running -> stringResource(R.string.charge_limit_stop)
                            status.restorePending -> stringResource(R.string.charge_limit_restore)
                            else -> stringResource(R.string.charge_limit_enable)
                        })
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChargingTooltip(tip: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val context = LocalContext.current
    var enabled by remember(context) { mutableStateOf(HoverTooltips.isEnabled(context)) }
    DisposableEffect(context) {
        val observer = HoverTooltips.observe(context) { enabled = it }
        enabled = HoverTooltips.isEnabled(context)
        onDispose { observer.close() }
    }
    var hovering by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(enabled, hovering, tip) {
        visible = false
        if (enabled && hovering && tip.isNotEmpty()) {
            delay(HoverTooltips.HOVER_DELAY_MS)
            visible = true
        }
    }
    val positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider()
    Box(
        modifier = modifier.pointerInput(enabled) {
            if (!enabled) return@pointerInput
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    when (event.type) {
                        PointerEventType.Enter -> hovering = true
                        PointerEventType.Exit, PointerEventType.Press -> {
                            hovering = false
                            visible = false
                        }
                    }
                }
            }
        },
        propagateMinConstraints = true,
    ) {
        content()
        if (visible && enabled) {
            Popup(
                popupPositionProvider = positionProvider,
                properties = PopupProperties(
                    focusable = false,
                    dismissOnBackPress = false,
                    dismissOnClickOutside = false,
                ),
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.inverseSurface,
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                    shadowElevation = 4.dp,
                    modifier = Modifier.widthIn(max = 260.dp),
                ) {
                    Text(
                        text = tip,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PowerCard(sample: ChargingSample?, modifier: Modifier = Modifier) {
    ChargingTooltip(stringResource(R.string.tip_charge_power), modifier = modifier) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ),
            shape = RoundedCornerShape(25.dp),
        ) {
            Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.battery_power), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(sample?.wattText ?: "— W", style = MaterialTheme.typography.displayLarge, fontWeight = FontWeight.ExtraBold)
                val capacity = sample?.batteryPercent?.let { "$it%" } ?: "—"
                val temperature = sample?.temperatureC?.let { String.format(Locale.getDefault(), "%.1f °C", it) } ?: "—"
                Text(stringResource(R.string.battery_power_level, capacity))
                Text(stringResource(R.string.battery_power_temp, temperature))
            }
        }
    }
}

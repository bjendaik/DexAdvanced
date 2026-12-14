package com.chargingdisplay.test

import com.dexadvanced.bridge.tutorialAnchor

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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.chargingdisplay.data.ChargingSample
import com.dexadvanced.lab.ResponsiveTwoColumn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

class ChargingPanel(private val host: ComponentActivity) {
    private val feature = ChargingFeature.from(host)

    @Composable
    fun Content(
        tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
        heading: @Composable () -> Unit,
        onAutoWithWiredDisplay: (Boolean) -> Unit,
    ) {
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

        ChargingDashboardLayout(
            sample = sample,
            preferences = preferences,
            protection = protection,
            tooltip = tooltip,
            heading = heading,
            onThresholdCommit = { threshold ->
                feature.applySettings(feature.settings.value.copy(threshold = threshold))
            },
            onAutoWithWiredDisplay = onAutoWithWiredDisplay,
            onToggleProtection = { feature.toggleProtection(host) },
        )
    }
}

@Composable
internal fun ChargingDashboardLayout(
    sample: ChargingSample?,
    preferences: BatteryProtectionPreferences,
    protection: BatteryProtectionStatus,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    heading: @Composable () -> Unit,
    onThresholdCommit: (Int) -> Unit,
    onAutoWithWiredDisplay: (Boolean) -> Unit,
    onToggleProtection: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val horizontalPad = if (maxWidth >= 680.dp) 24.dp else 14.dp
        Column(
            Modifier.widthIn(max = 1120.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = horizontalPad, vertical = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            heading()
            ResponsiveTwoColumn(
                breakpoint = 740.dp,
                spacing = 14.dp,
                first = { PowerCard(sample, tooltip) },
                second = {
                    ProtectionCard(
                        settings = preferences,
                        status = protection,
                        tooltip = tooltip,
                        onThresholdCommit = onThresholdCommit,
                        onAutoWithWiredDisplay = onAutoWithWiredDisplay,
                        onToggleProtection = onToggleProtection,
                    )
                },
            )
        }
    }
}

@Composable
private fun ProtectionCard(
    settings: BatteryProtectionPreferences,
    status: BatteryProtectionStatus,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    onThresholdCommit: (Int) -> Unit,
    onAutoWithWiredDisplay: (Boolean) -> Unit,
    onToggleProtection: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val editable = !status.running && !status.stopping && !status.restorePending
    var threshold by remember(settings.threshold) { mutableIntStateOf(settings.threshold) }
    val limits = BatteryProtectionLease.LIMITS
    val thresholdLabel = stringResource(R.string.charge_threshold_control)
    Card(
        modifier = modifier.fillMaxWidth().testTag("charging_protection_card"),
        shape = RoundedCornerShape(25.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(stringResource(R.string.charge_limit), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.charge_threshold, status.requestedLimit ?: threshold))
            tooltip(stringResource(R.string.tip_charge_slider)) {
                Slider(
                    value = (status.requestedLimit ?: threshold).toFloat(),
                    onValueChange = { threshold = it.roundToInt() },
                    valueRange = limits.first.toFloat()..limits.last.toFloat(),
                    steps = limits.last - limits.first - 1,
                    onValueChangeFinished = { onThresholdCommit(threshold) },
                    enabled = editable,
                    modifier = Modifier.tutorialAnchor("bypass:threshold").testTag("charging_limit_slider")
                        .semantics { contentDescription = thresholdLabel },
                )
            }
            Text(stringResource(R.string.charge_limit_hint), style = MaterialTheme.typography.bodySmall)
            Text(
                stringResource(R.string.charge_hardware_bypass_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            tooltip(stringResource(R.string.tip_charge_auto)) {
                Row(
                    Modifier.fillMaxWidth().testTag("charging_auto_switch").toggleable(
                        settings.autoWithWiredDisplay,
                        role = Role.Switch,
                        onValueChange = onAutoWithWiredDisplay,
                    ).padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(stringResource(R.string.charge_limit_auto), Modifier.weight(1f))
                    Switch(checked = settings.autoWithWiredDisplay, onCheckedChange = null)
                }
            }
            Text(
                when {
                    status.appliedLimit != null -> stringResource(R.string.charge_applied, status.appliedLimit)
                    status.detail.isEmpty() -> stringResource(R.string.charge_limit_inactive)
                    else -> status.detail
                }
            )
            tooltip(stringResource(R.string.tip_charge_toggle)) {
                OutlinedButton(
                    onToggleProtection,
                    Modifier.fillMaxWidth().testTag("charging_toggle_button"),
                    enabled = !status.stopping,
                ) {
                    Text(
                        when {
                            status.stopping -> stringResource(R.string.charge_limit_restoring)
                            status.running -> stringResource(R.string.charge_limit_stop)
                            status.restorePending -> stringResource(R.string.charge_limit_restore)
                            else -> stringResource(R.string.charge_limit_enable)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun PowerCard(
    sample: ChargingSample?,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier) {
        tooltip(stringResource(R.string.tip_charge_power)) {
            Card(
                modifier = Modifier.fillMaxWidth().testTag("charging_power_card"),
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
}

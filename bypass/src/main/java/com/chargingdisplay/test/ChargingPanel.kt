package com.chargingdisplay.test

import androidx.activity.ComponentActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.dexadvanced.bridge.tutorialAnchor
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private val CARD_BORDER_LIGHT = Color(0xFFCBD5E1)
private val CARD_BORDER_DARK = Color(0xFF3B4454)
private val CARD_CORNER = 12.dp
private val CARD_BORDER_WIDTH = 1.dp
private val CARD_PADDING = 18.dp
private val CARD_VERTICAL_SPACING = 14.dp
private val COLUMN_HORIZONTAL_SPACING = 24.dp
private val TWO_COLUMN_BREAKPOINT = 610.dp

private val CHARGING_TEXT_LIGHT = Color(0xFF15803D)
private val CHARGING_BG_LIGHT = Color(0xFFF0FDF4)
private val CHARGING_BORDER_LIGHT = Color(0xFF86EFAC)
private val CHARGING_TEXT_DARK = Color(0xFF4ADE80)
private val CHARGING_BG_DARK = Color(0xFF0E291A)
private val CHARGING_BORDER_DARK = Color(0xFF1E5A38)

private val DISCHARGING_TEXT_LIGHT = Color(0xFFC2410C)
private val DISCHARGING_BG_LIGHT = Color(0xFFFFF7ED)
private val DISCHARGING_BORDER_LIGHT = Color(0xFFFDBA74)
private val DISCHARGING_TEXT_DARK = Color(0xFFFB923C)
private val DISCHARGING_BG_DARK = Color(0xFF2D1B0E)
private val DISCHARGING_BORDER_DARK = Color(0xFF6B3A19)

class ChargingPanel(private val host: ComponentActivity) {
    private val feature = ChargingFeature.from(host)

    @Composable
    fun Content(
        dark: Boolean = isSystemInDarkTheme(),
        tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
        heading: @Composable () -> Unit,
        onAutoWithWiredDisplay: (Boolean) -> Unit,
    ) {
        val protection by feature.status.collectAsState()
        val preferences by feature.settings.collectAsState()
        var telemetry by remember { mutableStateOf(BatteryTelemetrySnapshot()) }

        LaunchedEffect(host) {
            host.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    telemetry = feature.telemetryReader.read()
                    delay(2_000)
                }
            }
        }

        ChargingDashboardLayout(
            telemetry = telemetry,
            preferences = preferences,
            protection = protection,
            dark = dark,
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
    telemetry: BatteryTelemetrySnapshot,
    preferences: BatteryProtectionPreferences,
    protection: BatteryProtectionStatus,
    dark: Boolean,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    heading: @Composable () -> Unit,
    onThresholdCommit: (Int) -> Unit,
    onAutoWithWiredDisplay: (Boolean) -> Unit,
    onToggleProtection: () -> Unit,
) {
    val cardBorder = if (dark) CARD_BORDER_DARK else CARD_BORDER_LIGHT
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val horizontalPad = if (maxWidth >= 680.dp) 24.dp else 14.dp
        Column(
            Modifier.widthIn(max = 1120.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = horizontalPad, vertical = 22.dp),
            verticalArrangement = Arrangement.spacedBy(CARD_VERTICAL_SPACING),
        ) {
            heading()
            BypassResponsiveColumns(
                breakpoint = TWO_COLUMN_BREAKPOINT,
                horizontalSpacing = COLUMN_HORIZONTAL_SPACING,
                verticalSpacing = CARD_VERTICAL_SPACING,
                first = {
                    PowerCard(
                        telemetry = telemetry,
                        dark = dark,
                        cardBorder = cardBorder,
                        tooltip = tooltip,
                    )
                },
                second = {
                    ProtectionCard(
                        settings = preferences,
                        status = protection,
                        cardBorder = cardBorder,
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
private fun BypassResponsiveColumns(
    breakpoint: Dp,
    horizontalSpacing: Dp,
    verticalSpacing: Dp,
    first: @Composable () -> Unit,
    second: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= breakpoint) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(horizontalSpacing),
            ) {
                Box(Modifier.weight(1f)) { first() }
                Box(Modifier.weight(1f)) { second() }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(verticalSpacing),
            ) {
                first()
                second()
            }
        }
    }
}

@Composable
private fun ProtectionCard(
    settings: BatteryProtectionPreferences,
    status: BatteryProtectionStatus,
    cardBorder: Color,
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
        shape = RoundedCornerShape(CARD_CORNER),
        border = BorderStroke(CARD_BORDER_WIDTH, cardBorder),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(CARD_PADDING),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.charge_module_name),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                stringResource(R.string.charge_threshold, status.requestedLimit ?: threshold),
                style = MaterialTheme.typography.bodyMedium,
            )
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
            Text(
                stringResource(R.string.charge_limit_hint),
                style = MaterialTheme.typography.bodySmall,
            )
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
                },
                style = MaterialTheme.typography.bodyMedium,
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
    telemetry: BatteryTelemetrySnapshot,
    dark: Boolean,
    cardBorder: Color,
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    val flow = telemetry.power.flow
    val powerLabel = when (flow) {
        PowerFlowState.CHARGING -> stringResource(R.string.z_bypass_power_charging)
        PowerFlowState.DISCHARGING -> stringResource(R.string.z_bypass_power_discharging)
        PowerFlowState.IDLE, PowerFlowState.UNAVAILABLE -> stringResource(R.string.z_bypass_power_neutral)
    }
    val tileContainerColor = when (flow) {
        PowerFlowState.CHARGING -> if (dark) CHARGING_BG_DARK else CHARGING_BG_LIGHT
        PowerFlowState.DISCHARGING -> if (dark) DISCHARGING_BG_DARK else DISCHARGING_BG_LIGHT
        PowerFlowState.IDLE, PowerFlowState.UNAVAILABLE ->
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (dark) 0.35f else 0.45f)
    }
    val tileBorderColor = when (flow) {
        PowerFlowState.CHARGING -> if (dark) CHARGING_BORDER_DARK else CHARGING_BORDER_LIGHT
        PowerFlowState.DISCHARGING -> if (dark) DISCHARGING_BORDER_DARK else DISCHARGING_BORDER_LIGHT
        PowerFlowState.IDLE, PowerFlowState.UNAVAILABLE -> cardBorder
    }
    val powerAccentColor = when (flow) {
        PowerFlowState.CHARGING -> if (dark) CHARGING_TEXT_DARK else CHARGING_TEXT_LIGHT
        PowerFlowState.DISCHARGING -> if (dark) DISCHARGING_TEXT_DARK else DISCHARGING_TEXT_LIGHT
        PowerFlowState.IDLE -> MaterialTheme.colorScheme.onSurface
        PowerFlowState.UNAVAILABLE -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val powerLabelColor = when (flow) {
        PowerFlowState.CHARGING, PowerFlowState.DISCHARGING -> powerAccentColor
        PowerFlowState.IDLE, PowerFlowState.UNAVAILABLE -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    val cycleTooltip = when (telemetry.cycleSource) {
        CycleSource.ANDROID_EXTRA -> stringResource(R.string.z_bypass_tip_cycles_android)
        CycleSource.SAMSUNG_BATTERY_CYCLE -> stringResource(R.string.z_bypass_tip_cycles_samsung_cycle)
        CycleSource.SAMSUNG_SAVED_USAGE -> stringResource(R.string.z_bypass_tip_cycles_samsung_usage)
        null -> stringResource(R.string.z_bypass_tip_cycles_unavailable)
    }
    val sohTooltip = when (telemetry.sohSource) {
        SohSource.ANDROID_PROPERTY -> stringResource(R.string.z_bypass_tip_soh_android)
        SohSource.SAMSUNG_BSOH -> stringResource(R.string.z_bypass_tip_soh_bsoh)
        SohSource.DUMPSYS_SOH -> stringResource(R.string.z_bypass_tip_soh_dumpsys)
        SohSource.SAMSUNG_ASOC -> stringResource(R.string.z_bypass_tip_soh_asoc)
        null -> stringResource(R.string.z_bypass_tip_soh_unavailable)
    }

    Card(
        modifier = modifier.fillMaxWidth().testTag("charging_power_card"),
        shape = RoundedCornerShape(CARD_CORNER),
        border = BorderStroke(CARD_BORDER_WIDTH, cardBorder),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(CARD_PADDING),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                stringResource(R.string.battery_power),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )

            tooltip(stringResource(R.string.z_bypass_tip_power_detail)) {
                Surface(
                    modifier = Modifier.fillMaxWidth().testTag("charging_power_tile"),
                    shape = RoundedCornerShape(CARD_CORNER),
                    color = tileContainerColor,
                    border = BorderStroke(CARD_BORDER_WIDTH, tileBorderColor),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = powerLabel,
                            modifier = Modifier.testTag("charging_power_label"),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Medium,
                            color = powerLabelColor,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = telemetry.power.valueText,
                            modifier = Modifier.testTag("charging_power_value"),
                            style = MaterialTheme.typography.displaySmall,
                            fontWeight = FontWeight.Bold,
                            color = powerAccentColor,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = stringResource(R.string.z_bypass_metric_level),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = telemetry.percentText,
                        modifier = Modifier.testTag("charging_percent_value"),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                LinearProgressIndicator(
                    progress = { ((telemetry.batteryPercent ?: 0).coerceIn(0, 100)) / 100f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .testTag("charging_percent_bar"),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    strokeCap = StrokeCap.Round,
                    gapSize = 0.dp,
                    drawStopIndicator = {},
                )
            }

            HorizontalDivider(thickness = 1.dp, color = cardBorder.copy(alpha = 0.7f))

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    MetricCell(
                        label = stringResource(R.string.z_bypass_metric_temp),
                        value = telemetry.temperatureText,
                        valueTestTag = "charging_temp_value",
                        modifier = Modifier.weight(1f),
                    )
                    MetricCell(
                        label = stringResource(R.string.z_bypass_metric_voltage),
                        value = telemetry.voltageText,
                        valueTestTag = "charging_voltage_value",
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Box(Modifier.weight(1f)) {
                        tooltip(cycleTooltip) {
                            MetricCell(
                                label = stringResource(R.string.z_bypass_metric_cycles),
                                value = telemetry.cycleCountText,
                                valueTestTag = "charging_cycles_value",
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    Box(Modifier.weight(1f)) {
                        tooltip(sohTooltip) {
                            MetricCell(
                                label = stringResource(R.string.z_bypass_metric_health),
                                value = telemetry.sohValueText,
                                valueTestTag = "charging_soh_value",
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricCell(
    label: String,
    value: String,
    valueTestTag: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            modifier = Modifier.testTag(valueTestTag),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

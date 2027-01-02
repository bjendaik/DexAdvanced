package com.dexadvanced.taskmanager

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dexadvanced.bridge.tutorialAnchor

private fun resourceColor(res: PerformanceResource, dark: Boolean): Color = when (res) {
    PerformanceResource.CPU -> if (dark) Color(0xFF60A5FA) else Color(0xFF2563EB)
    PerformanceResource.MEMORY -> if (dark) Color(0xFF38BDF8) else Color(0xFF0284C7)
    PerformanceResource.GPU -> if (dark) Color(0xFFC084FC) else Color(0xFF7C3AED)
    PerformanceResource.STORAGE -> if (dark) Color(0xFF4ADE80) else Color(0xFF15803D)
    PerformanceResource.NETWORK -> if (dark) Color(0xFFFBBF24) else Color(0xFFD97706)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PerformanceTabHub(
    state: TaskManagerUiState,
    isWide: Boolean,
    dark: Boolean,
    borderColor: Color,
    onHistoryWindowSelect: (ChartHistoryWindow) -> Unit,
    onOpenAlerts: () -> Unit,
) {
    var selectedResource by remember { mutableStateOf(PerformanceResource.CPU) }
    var sheetResource by remember { mutableStateOf<PerformanceResource?>(null) }

    if (!isWide && sheetResource != null) {
        val res = sheetResource!!
        ModalBottomSheet(onDismissRequest = { sheetResource = null }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
            ) {
                ResourceDetailPane(resource = res, state = state, dark = dark, borderColor = borderColor)
            }
        }
    }

    val resources = PerformanceResource.entries

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // History window selector (1m / 5m / 15m) + Alerts config button.
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .tutorialAnchor(TaskManagerTutorial.ANCHOR_HISTORY_WINDOW),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ChartHistoryWindow.entries.forEach { win ->
                    val active = state.historyWindow == win
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(
                                if (active) MaterialTheme.colorScheme.primary.copy(alpha = if (dark) 0.25f else 0.14f)
                                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            )
                            .clickable { onHistoryWindowSelect(win) }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = win.labelShort,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .tutorialAnchor(TaskManagerTutorial.ANCHOR_ALERTS)
                    .clip(RoundedCornerShape(8.dp))
                    .background(
                        if (state.alertConfig.enabled) MaterialTheme.colorScheme.primary.copy(alpha = if (dark) 0.25f else 0.14f)
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    )
                    .clickable(onClick = onOpenAlerts)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (state.activeAlerts.isNotEmpty()) {
                        "${stringResource(R.string.tm_alerts_button)} (${state.activeAlerts.size})"
                    } else {
                        stringResource(R.string.tm_alerts_button)
                    },
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (state.alertConfig.enabled) FontWeight.Bold else FontWeight.Medium,
                    color = if (state.activeAlerts.isNotEmpty()) {
                        MaterialTheme.colorScheme.error
                    } else if (state.alertConfig.enabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                )
            }
        }

        // System uptime & temperature compact summary strip (never fakes missing sensors).
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .tutorialAnchor(TaskManagerTutorial.ANCHOR_TEMP_UPTIME)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${stringResource(R.string.tm_uptime_label)}: ${if (state.uptimeMs > 0L) TaskFormat.duration(state.uptimeMs) else TaskFormat.DASH}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            Text(
                text = "CPU ${TaskFormat.temperatureC(state.cpu.temperatureC)} · ${stringResource(R.string.tm_bat_short)} ${TaskFormat.temperatureC(state.battery.temperatureC)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (isWide) {
            // Samsung DeX split-view: resource selector list on left, live large chart + specs on right.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    modifier = Modifier.weight(0.36f),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    resources.forEach { res ->
                        ResourceSummaryCard(
                            resource = res,
                            state = state,
                            dark = dark,
                            selected = selectedResource == res,
                            borderColor = borderColor,
                            onClick = { selectedResource = res },
                        )
                    }
                }
                Card(
                    modifier = Modifier.weight(0.64f),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, borderColor),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                ) {
                    Box(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                        ResourceDetailPane(
                            resource = selectedResource,
                            state = state,
                            dark = dark,
                            borderColor = borderColor,
                        )
                    }
                }
            }
        } else {
            // Phone layout: compact cards with sparklines; tap opens detail sheet.
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                resources.forEach { res ->
                    ResourceSummaryCard(
                        resource = res,
                        state = state,
                        dark = dark,
                        selected = false,
                        borderColor = borderColor,
                        onClick = { sheetResource = res },
                    )
                }
            }
        }
    }
}

@Composable
private fun ResourceSummaryCard(
    resource: PerformanceResource,
    state: TaskManagerUiState,
    dark: Boolean,
    selected: Boolean,
    borderColor: Color,
    onClick: () -> Unit,
) {
    val accent = resourceColor(resource, dark)
    val anchor = when (resource) {
        PerformanceResource.CPU -> TaskManagerTutorial.ANCHOR_PERF_CPU
        PerformanceResource.MEMORY -> TaskManagerTutorial.ANCHOR_PERF_ZRAM
        PerformanceResource.GPU -> TaskManagerTutorial.ANCHOR_PERF_GPU
        PerformanceResource.STORAGE -> TaskManagerTutorial.ANCHOR_PERF_STORAGE
        PerformanceResource.NETWORK -> TaskManagerTutorial.ANCHOR_PERF_NETWORK
    }
    val title = when (resource) {
        PerformanceResource.CPU -> stringResource(R.string.tm_perf_cpu_title)
        PerformanceResource.MEMORY -> stringResource(R.string.tm_perf_ram_zram_title)
        PerformanceResource.GPU -> stringResource(R.string.tm_perf_gpu_title)
        PerformanceResource.STORAGE -> stringResource(R.string.tm_perf_storage_title)
        PerformanceResource.NETWORK -> stringResource(R.string.tm_perf_network_title)
    }
    val primary = when (resource) {
        PerformanceResource.CPU -> TaskFormat.percent(state.cpu.usagePercent)
        PerformanceResource.MEMORY -> TaskFormat.percent(state.ram.usagePercent)
        PerformanceResource.GPU -> if (state.gpu.available) TaskFormat.percent(state.gpu.usagePercent) else TaskFormat.DASH
        PerformanceResource.STORAGE -> TaskFormat.percent(state.storage.usagePercent)
        PerformanceResource.NETWORK -> TaskFormat.speedBytesPerSec(state.network.downloadBytesPerSec)
    }
    val subtitle = when (resource) {
        PerformanceResource.CPU -> buildString {
            append(TaskFormat.mhz(state.cpu.currentFreqMhz))
            if (state.cpu.coreCount > 0) append(" · ${state.cpu.coreCount} ${stringResource(R.string.tm_cores_short)}")
        }
        PerformanceResource.MEMORY -> buildString {
            append("${TaskFormat.bytes(state.ram.usedBytes)} / ${TaskFormat.bytes(state.ram.totalBytes)}")
            if (state.zram.available) append(" · ZRAM ${TaskFormat.percent(state.zram.usagePercent, 0)}")
        }
        PerformanceResource.GPU -> if (state.gpu.available) {
            listOfNotNull(
                state.gpu.modelName,
                TaskFormat.mhz(state.gpu.currentFreqMhz).takeIf { it != TaskFormat.DASH },
            ).joinToString(" · ").ifEmpty { state.gpu.sourceLabel }
        } else {
            stringResource(R.string.tm_metric_unavailable)
        }
        PerformanceResource.STORAGE ->
            "R ${TaskFormat.speedBytesPerSec(state.storage.readBytesPerSec)} · W ${TaskFormat.speedBytesPerSec(state.storage.writeBytesPerSec)}"
        PerformanceResource.NETWORK ->
            "${transportLabel(state.network.transport)} · ↑ ${TaskFormat.speedBytesPerSec(state.network.uploadBytesPerSec)}"
    }
    val sparkValues: List<Double?> = when (resource) {
        PerformanceResource.CPU -> state.cpuHistory.map { it.value }
        PerformanceResource.MEMORY -> state.ramHistory.map { it.value }
        PerformanceResource.GPU -> state.gpuHistory.map { it.value }
        PerformanceResource.STORAGE -> state.storageIoHistory.map { (it.primary ?: 0.0) + (it.secondary ?: 0.0) }
        PerformanceResource.NETWORK -> state.networkHistory.map { (it.primary ?: 0.0) + (it.secondary ?: 0.0) }
    }
    val sparkMax: Double? = when (resource) {
        PerformanceResource.CPU, PerformanceResource.MEMORY, PerformanceResource.GPU -> 100.0
        PerformanceResource.STORAGE, PerformanceResource.NETWORK -> null
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .tutorialAnchor(anchor)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) accent else borderColor),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) accent.copy(alpha = if (dark) 0.14f else 0.08f) else MaterialTheme.colorScheme.surface,
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = primary,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            MiniSparkline(
                values = sparkValues,
                lineColor = accent,
                maxValue = sparkMax,
                modifier = Modifier.width(86.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResourceDetailPane(
    resource: PerformanceResource,
    state: TaskManagerUiState,
    dark: Boolean,
    borderColor: Color,
) {
    val accent = resourceColor(resource, dark)
    val windowMs = state.historyWindow.durationMs
    val windowLabel = state.historyWindow.labelShort
    val emptyLabel = stringResource(R.string.tm_chart_no_data)

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        when (resource) {
            PerformanceResource.CPU -> {
                PaneHeader(stringResource(R.string.tm_perf_cpu_title), TaskFormat.percent(state.cpu.usagePercent), accent)
                LiveMetricChart(
                    points = state.cpuHistory,
                    lineColor = accent,
                    minValue = 0.0,
                    maxValue = 100.0,
                    unitSuffix = "%",
                    windowLabel = windowLabel,
                    emptyLabel = emptyLabel,
                    height = 170.dp,
                    windowMs = windowMs,
                )
                HorizontalDivider(color = borderColor.copy(alpha = 0.5f))
                SpecRow(stringResource(R.string.tm_cpu_source_label), cpuSourceLabel(state.cpu.source))
                SpecRow(stringResource(R.string.tm_cpu_freq_cur), TaskFormat.mhz(state.cpu.currentFreqMhz))
                SpecRow(stringResource(R.string.tm_cpu_freq_max), TaskFormat.mhz(state.cpu.maxFreqMhz))
                SpecRow(stringResource(R.string.tm_alert_cpu_temp), TaskFormat.temperatureC(state.cpu.temperatureC))
                SpecRow(stringResource(R.string.tm_cpu_cores), if (state.cpu.coreCount > 0) state.cpu.coreCount.toString() else TaskFormat.DASH)
                SpecRow(
                    stringResource(R.string.tm_perf_processes),
                    state.runningProcessCount?.toString() ?: TaskFormat.DASH,
                )
                SpecRow(
                    stringResource(R.string.tm_perf_running_apps),
                    state.runningAppCount?.toString() ?: TaskFormat.DASH,
                )
                if (state.cpu.perCoreUsage.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.tm_cpu_per_core),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        state.cpu.perCoreUsage.forEach { core ->
                            Column(
                                modifier = Modifier
                                    .width(78.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                                    .padding(8.dp),
                            ) {
                                Text("C${core.coreIndex}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(TaskFormat.percent(core.usagePercent, 0), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(3.dp))
                                LinearProgressIndicator(
                                    progress = { (core.usagePercent / 100.0).toFloat().coerceIn(0f, 1f) },
                                    color = accent,
                                    modifier = Modifier.fillMaxWidth().height(4.dp),
                                )
                            }
                        }
                    }
                }
            }

            PerformanceResource.MEMORY -> {
                PaneHeader(stringResource(R.string.tm_perf_ram_zram_title), TaskFormat.percent(state.ram.usagePercent), accent)
                LiveMetricChart(
                    points = state.ramHistory,
                    lineColor = accent,
                    minValue = 0.0,
                    maxValue = 100.0,
                    unitSuffix = "%",
                    windowLabel = windowLabel,
                    emptyLabel = emptyLabel,
                    height = 160.dp,
                    windowMs = windowMs,
                )
                HorizontalDivider(color = borderColor.copy(alpha = 0.5f))
                SpecRow(stringResource(R.string.tm_ram_total), TaskFormat.bytes(state.ram.totalBytes))
                SpecRow(stringResource(R.string.tm_ram_used), TaskFormat.bytes(state.ram.usedBytes))
                SpecRow(stringResource(R.string.tm_ram_avail), TaskFormat.bytes(state.ram.availableBytes))
                SpecRow(stringResource(R.string.tm_ram_cached), TaskFormat.bytes(state.ram.cachedBytes))
                SpecRow(stringResource(R.string.tm_ram_buffers), TaskFormat.bytes(state.ram.buffersBytes))
                HorizontalDivider(color = borderColor.copy(alpha = 0.5f))
                Text(
                    text = stringResource(R.string.tm_zram_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = accent,
                )
                if (!state.zram.available) {
                    Text(
                        text = stringResource(R.string.tm_zram_unavailable),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    SpecRow(stringResource(R.string.tm_zram_configured), TaskFormat.bytes(state.zram.configuredBytes))
                    SpecRow(stringResource(R.string.tm_zram_orig), TaskFormat.bytes(state.zram.origDataBytes))
                    SpecRow(stringResource(R.string.tm_zram_compr), TaskFormat.bytes(state.zram.comprDataBytes))
                    SpecRow(stringResource(R.string.tm_zram_phys_used), TaskFormat.bytes(state.zram.memUsedTotalBytes))
                    SpecRow(stringResource(R.string.tm_zram_ratio), TaskFormat.ratio(state.zram.compressionRatio))
                    if (state.zramHistory.any { it.value != null }) {
                        LiveMetricChart(
                            points = state.zramHistory,
                            lineColor = accent.copy(alpha = 0.85f),
                            minValue = 0.0,
                            maxValue = 100.0,
                            unitSuffix = "%",
                            windowLabel = windowLabel,
                            emptyLabel = emptyLabel,
                            height = 110.dp,
                            windowMs = windowMs,
                        )
                    }
                }
                SpecRow(stringResource(R.string.tm_swap_total), TaskFormat.bytes(state.zram.swapTotalBytes))
                SpecRow(stringResource(R.string.tm_swap_used), TaskFormat.bytes(state.zram.swapUsedBytes))
                SpecRow(stringResource(R.string.tm_swap_free), TaskFormat.bytes(state.zram.swapFreeBytes))
            }

            PerformanceResource.GPU -> {
                PaneHeader(
                    stringResource(R.string.tm_perf_gpu_title),
                    if (state.gpu.available) TaskFormat.percent(state.gpu.usagePercent) else TaskFormat.DASH,
                    accent,
                )
                if (!state.gpu.available) {
                    Text(
                        text = stringResource(R.string.tm_gpu_unavailable),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LiveMetricChart(
                        points = state.gpuHistory,
                        lineColor = accent,
                        minValue = 0.0,
                        maxValue = 100.0,
                        unitSuffix = "%",
                        windowLabel = windowLabel,
                        emptyLabel = emptyLabel,
                        height = 160.dp,
                        windowMs = windowMs,
                    )
                    HorizontalDivider(color = borderColor.copy(alpha = 0.5f))
                    SpecRow(stringResource(R.string.tm_gpu_model), state.gpu.modelName ?: TaskFormat.DASH)
                    SpecRow(stringResource(R.string.tm_gpu_freq_cur), TaskFormat.mhz(state.gpu.currentFreqMhz))
                    SpecRow(stringResource(R.string.tm_gpu_freq_max), TaskFormat.mhz(state.gpu.maxFreqMhz))
                    SpecRow(stringResource(R.string.tm_gpu_temp), TaskFormat.temperatureC(state.gpu.temperatureC))
                    SpecRow(stringResource(R.string.tm_source_label), state.gpu.sourceLabel)
                }
            }

            PerformanceResource.STORAGE -> {
                PaneHeader(stringResource(R.string.tm_perf_storage_title), TaskFormat.percent(state.storage.usagePercent), accent)
                DualMetricChart(
                    points = state.storageIoHistory,
                    primaryColor = accent,
                    secondaryColor = if (dark) Color(0xFFFB7185) else Color(0xFFE11D48),
                    primaryLabel = stringResource(R.string.tm_storage_read),
                    secondaryLabel = stringResource(R.string.tm_storage_write),
                    formatTop = { TaskFormat.speedBytesPerSec(it) },
                    windowLabel = windowLabel,
                    emptyLabel = emptyLabel,
                    height = 160.dp,
                    windowMs = windowMs,
                )
                HorizontalDivider(color = borderColor.copy(alpha = 0.5f))
                SpecRow(stringResource(R.string.tm_storage_total_data), TaskFormat.bytes(state.storage.totalDataBytes))
                SpecRow(stringResource(R.string.tm_storage_used_data), TaskFormat.bytes(state.storage.usedDataBytes))
                SpecRow(stringResource(R.string.tm_storage_free_data), TaskFormat.bytes(state.storage.freeDataBytes))
                SpecRow(stringResource(R.string.tm_storage_read), TaskFormat.speedBytesPerSec(state.storage.readBytesPerSec))
                SpecRow(stringResource(R.string.tm_storage_write), TaskFormat.speedBytesPerSec(state.storage.writeBytesPerSec))
                SpecRow(stringResource(R.string.tm_storage_active), TaskFormat.percent(state.storage.activePercent))
                SpecRow(stringResource(R.string.tm_storage_temp), TaskFormat.temperatureC(state.storage.temperatureC))
                SpecRow(stringResource(R.string.tm_storage_device), state.storage.diskDeviceLabel ?: TaskFormat.DASH)
            }

            PerformanceResource.NETWORK -> {
                PaneHeader(
                    stringResource(R.string.tm_perf_network_title),
                    transportLabel(state.network.transport),
                    accent,
                )
                DualMetricChart(
                    points = state.networkHistory,
                    primaryColor = accent,
                    secondaryColor = if (dark) Color(0xFF60A5FA) else Color(0xFF2563EB),
                    primaryLabel = stringResource(R.string.tm_net_down),
                    secondaryLabel = stringResource(R.string.tm_net_up),
                    formatTop = { TaskFormat.speedBytesPerSec(it) },
                    windowLabel = windowLabel,
                    emptyLabel = emptyLabel,
                    height = 160.dp,
                    windowMs = windowMs,
                )
                HorizontalDivider(color = borderColor.copy(alpha = 0.5f))
                SpecRow(stringResource(R.string.tm_net_type), transportLabel(state.network.transport))
                SpecRow(stringResource(R.string.tm_net_down), TaskFormat.speedBytesPerSec(state.network.downloadBytesPerSec))
                SpecRow(stringResource(R.string.tm_net_up), TaskFormat.speedBytesPerSec(state.network.uploadBytesPerSec))
                SpecRow(stringResource(R.string.tm_net_session_down), TaskFormat.bytes(state.network.sessionDownloadBytes))
                SpecRow(stringResource(R.string.tm_net_session_up), TaskFormat.bytes(state.network.sessionUploadBytes))
                SpecRow(stringResource(R.string.tm_source_label), state.network.sourceLabel)
            }
        }
    }
}

@Composable
private fun PaneHeader(title: String, value: String, color: Color) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Bottom,
    ) {
        Text(text = title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = color)
        Text(text = value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun SpecRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(text = value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun cpuSourceLabel(source: CpuSource): String = when (source) {
    CpuSource.PROC_STAT_DELTA -> stringResource(R.string.tm_cpu_src_proc_stat)
    CpuSource.DUMPSYS_CPUINFO -> stringResource(R.string.tm_cpu_src_dumpsys)
    CpuSource.NONE -> stringResource(R.string.tm_metric_unavailable)
}

@Composable
private fun transportLabel(type: NetworkTransportType): String = when (type) {
    NetworkTransportType.WIFI -> "Wi-Fi"
    NetworkTransportType.CELLULAR -> stringResource(R.string.tm_net_cellular)
    NetworkTransportType.ETHERNET -> "Ethernet"
    NetworkTransportType.OTHER -> stringResource(R.string.tm_net_other)
    NetworkTransportType.NONE -> stringResource(R.string.tm_net_disconnected)
}

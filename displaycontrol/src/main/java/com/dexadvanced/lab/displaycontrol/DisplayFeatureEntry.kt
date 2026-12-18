package com.dexadvanced.lab.displaycontrol

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.dexadvanced.bridge.BridgeRegistry
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.bridge.OverviewCardState
import com.dexadvanced.bridge.OverviewItem
import com.dexadvanced.lab.R as AppR
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.phonemirror.DexScreenOffService
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import com.nhb.sda.DisplayModule
import com.nhb.sda.DisplayPanel
import com.nhb.sda.R
import org.json.JSONObject
import java.util.Locale
import java.util.function.BiPredicate
import java.util.function.BooleanSupplier
import java.util.function.Consumer

class DisplayFeatureEntry : ModularFeature {
    override val id: String = "displaycontrol"

    override fun tutorial(context: Context) = com.dexadvanced.bridge.TutorialGuide(id, 1, listOf(
        com.dexadvanced.bridge.TutorialStep("display-signal", R.string.display_device, R.string.display_tour_signal,
            nativeViewId = R.id.display_tour_info),
    ))
    private var module: DisplayModule? = null
    private var panel: DisplayPanel? = null
    private var observation: AutoCloseable? = null

    override suspend fun prepareForPackageChange(context: Context) =
        DisplayModule.from(context).prepareForPackageChange(context)

    override suspend fun prepareForRemoval(context: Context) =
        DisplayModule.from(context).prepareForRemoval(context)

    override fun onPackageChangeFinished(host: HostContext) {
        module?.onPackageChangeFinished(host.activity)
    }

    override fun onRemovalFinished(host: HostContext) {
        module?.start(host.activity)
    }

    override fun handlesIntent(intent: Intent): Boolean =
        intent.getBooleanExtra(DisplayModule.OPEN_DISPLAY, false)

    override fun onHostCreate(host: HostContext, savedInstanceState: Bundle?) {
        module = DisplayModule.from(host.activity)
        panel = DisplayPanel(host.activity)
        enableTelemetryWidget(host.activity)
        syncDexScreenOffControl(host)
    }

    private fun enableTelemetryWidget(context: Context) {
        try {
            val component = android.content.ComponentName(context, com.nhb.sda.TelemetryWidget::class.java)
            val pm = context.packageManager
            if (pm.getComponentEnabledSetting(component) != android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                pm.setComponentEnabledSetting(
                    component,
                    android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    android.content.pm.PackageManager.DONT_KILL_APP,
                )
            }
        } catch (_: Throwable) {
        }
    }

    private fun syncDexScreenOffControl(host: HostContext) {
        panel?.setDexScreenOffControl(
            { DexScreenOffService.isEnabled(host.activity) },
            { enabled ->
                if (enabled && ShizukuAccess.status() != ShizukuStatus.READY) {
                    host.showMessage(ShizukuAccess.status().getLabel(host.activity))
                } else {
                    DexScreenOffService.setEnabled(host.activity, enabled)
                }
                panel?.refreshDexScreenOff()
            },
        )
    }

    override fun onHostStart(host: HostContext) {
        val m = module ?: DisplayModule.from(host.activity).also { module = it }
        syncDexScreenOffControl(host)
        panel?.setHostStarted(true)
        m.start(host.activity)
    }

    override fun onHostResume(host: HostContext) {
        syncDexScreenOffControl(host)
        panel?.refreshDexScreenOff()
    }

    override fun onHostStop(host: HostContext) {
        panel?.setHostStarted(false)
    }

    override fun onHostDestroy() {
        runCatching { observation?.close() }
        observation = null
        panel = null
    }

    @Composable
    override fun buildOverviewCard(host: HostContext, shizuku: ShizukuStatus): OverviewCardState {
        val m = module ?: DisplayModule.from(host.activity).also { module = it }
        var state by remember { mutableStateOf(m.state()) }
        var confirmExternalDisable by remember { mutableStateOf(false) }
        var readOnlyNoticeBackend by remember { mutableStateOf<String?>(null) }

        DisposableEffect(m) {
            val obs = m.observe { state = m.state() }
            state = m.state()
            onDispose { runCatching { obs.close() } }
        }

        val items = buildList {
            state.signal()?.let { signal ->
                val rate = String.format(Locale.getDefault(), "%.2f Hz", signal.rate())
                add(
                    OverviewItem(
                        stringResource(AppR.string.qualcomm_signal),
                        "${signal.width()} × ${signal.height()} · $rate",
                        stringResource(AppR.string.tip_overview_qualcomm),
                    )
                )
            }
            val hrText = when (state.highRefreshSystemState()) {
                "ON" -> when (state.highRefreshOwnership()) {
                    "EXTERNAL" -> "${stringResource(AppR.string.high_refresh_state_on)} · ${stringResource(AppR.string.high_refresh_external_badge)}"
                    "MANAGED" -> "${stringResource(AppR.string.high_refresh_state_on)} · ${stringResource(AppR.string.high_refresh_managed_badge)}"
                    else -> stringResource(AppR.string.high_refresh_state_on)
                }
                "OFF" -> stringResource(AppR.string.high_refresh_state_off)
                else -> if (state.highRefreshCapability() == "SUPPORTED") {
                    stringResource(AppR.string.high_refresh_state_ready)
                } else {
                    stringResource(AppR.string.high_refresh_state_unknown)
                }
            }
            add(
                OverviewItem(
                    stringResource(AppR.string.high_refresh_status_label),
                    hrText,
                    stringResource(AppR.string.tip_overview_high_refresh),
                )
            )
            val baseSource = when (state.pacingSource()) {
                "EXTERNAL_MONITOR" -> stringResource(AppR.string.pacing_source_external)
                "PHONE_PANEL" -> stringResource(AppR.string.pacing_source_phone)
                else -> if (state.pacingExternal()) {
                    stringResource(AppR.string.pacing_source_another_app)
                } else {
                    stringResource(AppR.string.pacing_source_none)
                }
            }
            val sourceLabel = if (state.pacingExternal() && state.pacingSource() != "NONE") {
                baseSource + stringResource(AppR.string.pacing_source_another_app_suffix)
            } else {
                baseSource
            }
            add(
                OverviewItem(
                    stringResource(AppR.string.pacing_source_label),
                    sourceLabel,
                    stringResource(AppR.string.tip_overview_pacing_source),
                )
            )
        }

        val backendLabel = when (state.highRefreshBackend()) {
            "SAMSUNG_BINDER" -> stringResource(AppR.string.high_refresh_backend_binder)
            "LEGACY_PROVIDER" -> stringResource(AppR.string.high_refresh_backend_provider)
            else -> stringResource(AppR.string.high_refresh_backend_unknown)
        }

        if (confirmExternalDisable) {
            AlertDialog(
                onDismissRequest = { confirmExternalDisable = false },
                title = { Text(stringResource(AppR.string.high_refresh_external_confirm_title)) },
                text = { Text(stringResource(AppR.string.high_refresh_external_confirm_body, backendLabel)) },
                confirmButton = {
                    TextButton(onClick = {
                        confirmExternalDisable = false
                        m.toggleHighRefresh(host.activity) { bundle ->
                            val msg = bundle.getString("message").orEmpty()
                            if (msg.isNotEmpty()) host.showMessage(msg)
                        }
                    }) {
                        Text(stringResource(AppR.string.high_refresh_external_confirm_action))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { confirmExternalDisable = false }) {
                        Text(stringResource(AppR.string.high_refresh_cancel))
                    }
                },
            )
        }

        readOnlyNoticeBackend?.let { backend ->
            AlertDialog(
                onDismissRequest = { readOnlyNoticeBackend = null },
                title = { Text(stringResource(AppR.string.high_refresh_external_confirm_title)) },
                text = { Text(stringResource(AppR.string.high_refresh_readonly_notice, backend)) },
                confirmButton = {
                    TextButton(onClick = { readOnlyNoticeBackend = null }) {
                        Text(stringResource(AppR.string.high_refresh_ok))
                    }
                },
            )
        }

        val toggleAction: (() -> Unit)? = if (state.canToggle()) {
            {
                if (state.highRefreshOn() && state.highRefreshExternal()) {
                    if (state.highRefreshCapability() == "READ_ONLY") {
                        readOnlyNoticeBackend = backendLabel
                    } else {
                        confirmExternalDisable = true
                    }
                } else {
                    m.toggleHighRefresh(host.activity) { bundle ->
                        val msg = bundle.getString("message").orEmpty()
                        if (msg.isNotEmpty()) host.showMessage(msg)
                    }
                }
            }
        } else null

        val toggleLabel = when {
            !state.canToggle() -> null
            state.highRefreshOn() && state.highRefreshExternal() -> stringResource(AppR.string.high_refresh_off_external)
            state.highRefreshOn() -> stringResource(AppR.string.high_refresh_off)
            else -> stringResource(AppR.string.high_refresh_on)
        }

        return OverviewCardState(
            title = stringResource(AppR.string.nav_display),
            lines = items,
            primaryActionLabel = toggleLabel,
            primaryActionTooltip = stringResource(AppR.string.tip_overview_toggle_hr),
            onPrimaryAction = toggleAction,
            openPageLabel = stringResource(AppR.string.nav_display),
        )
    }

    override fun createAndroidView(
        context: Context,
        dark: Boolean,
        primaryColor: Int,
        onPrimaryColor: Int,
        surfaceColor: Int,
        iconRes: Int,
    ): View? {
        val currentPanel = panel ?: return null
        val virtual = BridgeRegistry.virtualDisplay
        val supportedVirtual = virtual != null && virtual.isSupported()
        val virtualName = if (supportedVirtual) virtual!!.virtualSettingsTitle(context) else ""
        val isVirtualActive = BooleanSupplier { supportedVirtual && virtual!!.hasVirtualDisplay() }
        val matchesInternal = BiPredicate<Int, String> { id, name ->
            supportedVirtual && virtual!!.isInternalDisplay(id, name)
        }
        val attachVirtual: Consumer<com.dexadvanced.bridge.VirtualDisplayControls>? =
            if (supportedVirtual) Consumer { controls -> virtual!!.attachControls(controls) } else null

        return currentPanel.createView(
            context,
            dark,
            primaryColor,
            onPrimaryColor,
            surfaceColor,
            iconRes,
            virtualName,
            isVirtualActive,
            matchesInternal,
            attachVirtual,
        )
    }

    override fun exportBackup(context: Context): JSONObject =
        DisplayModule.from(context).exportConfig()

    override fun prepareRestore(context: Context, data: JSONObject): Runnable =
        DisplayModule.from(context).prepareRestore(data)

    override fun collectDiagnostics(context: Context): List<String> {
        val op = DisplayModule.from(context).lastFailedOperation() ?: return emptyList()
        val opRes = when (op) {
            DisplayModule.Operation.HIGH_REFRESH -> AppR.string.bug_display_high_refresh
            DisplayModule.Operation.MODE_TRIAL -> AppR.string.bug_display_mode
            DisplayModule.Operation.SCALE -> AppR.string.bug_display_scale
            DisplayModule.Operation.APP_PACING -> AppR.string.bug_display_pacing
        }
        val desc = context.getString(AppR.string.bug_display_failed, context.getString(opRes))
        return listOf("${context.getString(AppR.string.nav_display)} — $desc")
    }

    override fun recentActivityLogs(context: Context): List<String> =
        DisplayModule.from(context).state().events()
}

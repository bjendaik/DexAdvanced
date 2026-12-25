package com.dexadvanced.lab.multimonitor

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Display
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.bridge.OverviewCardState
import com.dexadvanced.bridge.OverviewItem
import com.dexadvanced.lab.R as AppR
import com.dexadvanced.multimonitor.MultiMonitorClient
import com.dexadvanced.multimonitor.MultiMonitorPage
import com.dexadvanced.multimonitor.R
import com.dexadvanced.multimonitor.multiMonitorOverviewStatus
import com.dexadvanced.multimonitor.readMultiMonitorProblems
import com.dexadvanced.multimonitor.syncMultiMonitor
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.RecoveryRegistry
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus

class MultiMonitorFeatureEntry : ModularFeature, RecoveryRegistry.Provider {
    override val id: String = "multimonitor"

    override fun tutorial(context: Context) = com.dexadvanced.bridge.TutorialGuide(id, 1, listOf(
        com.dexadvanced.bridge.TutorialStep("monitor-discovery", R.string.mm_wireless, R.string.mm_tour_scan,
            anchor = "monitors:scan",
            applicable = { android.os.Build.MANUFACTURER.equals("samsung", ignoreCase = true) }),
    ))

    override fun moduleId(): String = id

    override suspend fun prepareForPackageChange(context: Context) =
        MultiMonitorClient.prepareForPackageChange(context)

    override suspend fun prepareForRemoval(context: Context) =
        MultiMonitorClient.prepareForPackageChange(context, removing = true)

    override fun onPackageChangeFinished(host: HostContext) {
        MultiMonitorClient.service.value?.let { runCatching { it.resumeAfterPackageChange() } }
        syncMultiMonitor(host.activity, ShizukuAccess.status())
    }

    override fun onRemovalFinished(host: HostContext) = onPackageChangeFinished(host)

    override fun onHostCreate(host: HostContext, savedInstanceState: Bundle?) {
        CoreServices.recovery().register(this)
        syncMultiMonitor(host.activity, ShizukuAccess.status())
    }

    override fun onShizukuChanged(context: Context, status: ShizukuStatus) {
        syncMultiMonitor(context, status)
    }

    override fun inspect(context: Any?): List<RecoveryRegistry.Item> {
        val androidContext = context as? Context
        val snap = runCatching { MultiMonitorClient.service.value?.snapshot() }.getOrNull()
        val items = mutableListOf<RecoveryRegistry.Item>()
        val canRetry = snap?.getBoolean("canRetryRestore", false) == true
        val recError = snap?.getString("recoveryError").orEmpty()
        if (canRetry || recError.isNotEmpty()) {
            items += RecoveryRegistry.Item(
                "multimonitor.wireless_display",
                id,
                "Wireless Display (wifi_display_on)",
                recError.ifEmpty { "Wireless Display setting was left modified after disconnection." },
                true,
                ShizukuAccess.status() == ShizukuStatus.READY,
                false,
                "Toggle Wireless Display off in Android Settings if Shizuku recovery is unavailable.",
            )
        }
        val pointerPending = snap?.getBoolean("hasPointerRecovery", false)
            ?: (androidContext?.let(MultiMonitorClient::pointerRecoveryPending) == true)
        val pointerError = snap?.getString("pointerRecoveryError").orEmpty()
        if (pointerPending || pointerError.isNotEmpty()) {
            items += RecoveryRegistry.Item(
                "multimonitor.pointer_layout",
                id,
                androidContext?.getString(R.string.mm_pointer_layout) ?: "Pointer layout",
                androidContext?.getString(R.string.mm_pointer_recovery_pending) ?: "Pointer layout recovery is pending.",
                true,
                ShizukuAccess.status() == ShizukuStatus.READY && snap != null && pointerError.isEmpty(),
                pointerError.isNotEmpty(),
                androidContext?.getString(R.string.mm_pointer_recovery_hint)
                    ?: "Start Shizuku and retry. Reconnect displays only if the existing topology cannot be verified.",
            )
        }
        val hdcpPending = snap?.getBoolean("hasHdcpRecovery", false)
            ?: (androidContext?.let(MultiMonitorClient::hdcpRecoveryPending) == true)
        val hdcpError = snap?.getString("hdcpRecoveryError").orEmpty()
        if (hdcpPending || hdcpError.isNotEmpty()) {
            items += RecoveryRegistry.Item(
                "multimonitor.wfd_hdcp",
                id,
                androidContext?.getString(R.string.zz_mm_hdcp_title) ?: "Miracast HDCP config",
                hdcpError.ifEmpty {
                    androidContext?.getString(R.string.zz_mm_hdcp_recovery_pending)
                        ?: "Temporary WFD HDCP config is pending recovery."
                },
                true,
                ShizukuAccess.status() == ShizukuStatus.READY && snap != null,
                false,
                androidContext?.getString(R.string.zz_mm_hdcp_recovery_hint)
                    ?: "Reconnect Shizuku and retry to restore /sdcard/Documents/wfd/wfdconfig.txt.",
            )
        }
        val dragPending = snap?.getBoolean("dragPending", false)
            ?: (androidContext?.let(MultiMonitorClient::dragRecoveryPending) == true)
        if (dragPending) {
            items += RecoveryRegistry.Item(
                "multimonitor.window_drag",
                id,
                androidContext?.getString(R.string.zz_mm_drag_title) ?: "Cross-display window drag",
                snap?.getString("dragError").orEmpty().ifEmpty {
                    androidContext?.getString(R.string.zz_mm_drag_recovery) ?: "Window drag recovery is pending."
                },
                true,
                ShizukuAccess.status() == ShizukuStatus.READY && snap != null,
                false,
                androidContext?.getString(R.string.zz_mm_drag_retry) ?: "Disable window drag and retry recovery.",
            )
        }
        return items
    }

    override fun recover(context: Any?): String {
        val service = MultiMonitorClient.service.value
            ?: throw IllegalStateException("MultiMonitor Shizuku service is not bound.")
        val snap = runCatching { service.snapshot() }.getOrNull()
        val results = mutableListOf<String>()
        val needWifiOrHdcp = snap == null
            || snap.getBoolean("canRetryRestore", false)
            || !snap.getString("recoveryError").isNullOrEmpty()
            || snap.getBoolean("hasHdcpRecovery", false)
            || !snap.getString("hdcpRecoveryError").isNullOrEmpty()
        if (needWifiOrHdcp) {
            service.restoreWirelessDisplay()
            results += if (snap?.getBoolean("hasHdcpRecovery", false) == true) "WFD HDCP & Wireless Display" else "Wireless Display"
        }
        if (snap == null || snap.getBoolean("hasPointerRecovery", false) || !snap.getString("pointerRecoveryError").isNullOrEmpty()) {
            service.restorePointerLayout()
            results += "Pointer layout"
        }
        val dragPending = snap == null || snap.getBoolean("dragPending", false)
        if (dragPending) service.setWindowDragEnabled(false)
        val finalState = runCatching { service.snapshot() }.getOrNull()
        finalState?.let { MultiMonitorClient.reconcilePendingFlags(it) }
        if (dragPending && finalState?.getBoolean("dragPending") != false) {
            return "Window drag cleanup requested; wait for recovery to finish."
        }
        if (dragPending) results += "Window drag"
        return if (results.isEmpty()) "No pending MultiMonitor recovery." else "Restored ${results.joinToString(" & ")}."
    }

    @Composable
    override fun buildOverviewCard(host: HostContext, shizuku: ShizukuStatus): OverviewCardState {
        val context = LocalContext.current
        LaunchedEffect(shizuku) { syncMultiMonitor(context, shizuku) }
        val dm = context.getSystemService(DisplayManager::class.java)
        val externalIds = dm?.displays
            ?.filter { it.displayId != Display.DEFAULT_DISPLAY }
            ?.map { it.displayId }
            ?.toSet()
            ?: emptySet()
        val status = multiMonitorOverviewStatus(shizuku, externalIds)
        return OverviewCardState(
            title = stringResource(AppR.string.nav_multi_monitor),
            lines = listOf(
                OverviewItem(stringResource(R.string.mm_wireless), status),
            ),
            openPageLabel = stringResource(AppR.string.open_multi_monitor),
        )
    }

    @Composable
    override fun ComposeContent(
        host: HostContext,
        shizuku: ShizukuStatus,
        dark: Boolean,
        primaryColor: Int,
        onPrimaryColor: Int,
        surfaceColor: Int,
        iconRes: Int,
        tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
        heading: @Composable () -> Unit,
    ) {
        MultiMonitorPage(shizuku = shizuku, tooltip = tooltip, heading = heading)
    }

    override fun collectDiagnostics(context: Context): List<String> {
        val problems = readMultiMonitorProblems()
        if (problems.isEmpty()) return emptyList()
        return problems.map { problem ->
            val msg = context.getString(problem.message)
            val suffix = problem.samsungReason?.let {
                " (" + context.getString(AppR.string.bug_samsung_reason, it) + ")"
            }.orEmpty()
            val detail = problem.detail?.let { " — $it" }.orEmpty()
            "${context.getString(AppR.string.nav_multi_monitor)} — $msg$suffix$detail"
        }
    }
}

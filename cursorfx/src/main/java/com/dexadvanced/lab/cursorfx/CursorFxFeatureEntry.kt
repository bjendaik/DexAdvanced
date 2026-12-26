package com.dexadvanced.lab.cursorfx

import android.content.Context
import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.bridge.OverviewCardState
import com.dexadvanced.bridge.OverviewItem
import com.dexadvanced.cursorfx.CursorFxClient
import com.dexadvanced.cursorfx.CursorFxController
import com.dexadvanced.cursorfx.CursorFxEffectOverlay
import com.dexadvanced.cursorfx.CursorFxPanel
import com.dexadvanced.cursorfx.CursorFxPhase
import com.dexadvanced.cursorfx.CursorFxPolicy
import com.dexadvanced.cursorfx.CursorFxStateStore
import com.dexadvanced.cursorfx.R
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.RecoveryRegistry
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

class CursorFxFeatureEntry : ModularFeature, RecoveryRegistry.Provider {
    override val id: String = CursorFxPolicy.MODULE_ID

    override fun moduleId(): String = CursorFxPolicy.MODULE_ID

    private var dexDisplayId by mutableIntStateOf(-1)
    private var lifecycleScope: CoroutineScope? = null

    private fun scope(): CoroutineScope {
        val current = lifecycleScope
        if (current != null) return current
        return CoroutineScope(SupervisorJob() + Dispatchers.IO).also { lifecycleScope = it }
    }

    override fun onHostCreate(host: HostContext, savedInstanceState: Bundle?) {
        CoreServices.recovery().register(this)
        val ctx = host.activity
        CursorFxController.ensureInitialized(ctx)
        CursorFxController.startSamsungSizeObserver(ctx)
        dexDisplayId = CursorFxController.detectActiveDexDisplayId(ctx)
        if (ShizukuAccess.status() == ShizukuStatus.READY) {
            scope().launch {
                CursorFxController.reconcilePendingRestoreIfNeeded(ctx, "host_create_recovery")
                if (dexDisplayId > 0) {
                    CursorFxController.onDexConnected(ctx, dexDisplayId)
                }
            }
        }
    }

    override fun onHostResume(host: HostContext) {
        val ctx = host.activity
        CursorFxController.ensureInitialized(ctx)
        CursorFxController.startSamsungSizeObserver(ctx)
        dexDisplayId = CursorFxController.detectActiveDexDisplayId(ctx)
    }

    override fun onShizukuChanged(context: Context, status: ShizukuStatus) {
        val app = context.applicationContext ?: context
        if (status != ShizukuStatus.READY) {
            CursorFxController.onShizukuLost(app)
            return
        }
        dexDisplayId = CursorFxController.detectActiveDexDisplayId(app)
        scope().launch {
            CursorFxController.reconcilePendingRestoreIfNeeded(app, "shizuku_reconnected")
            if (dexDisplayId > 0) {
                CursorFxController.onDexConnected(app, dexDisplayId)
            }
        }
    }

    override fun onDisplaysChanged(context: Context) {
        val previous = dexDisplayId
        val current = CursorFxController.detectActiveDexDisplayId(context)
        dexDisplayId = current
        val app = context.applicationContext ?: context
        if (current <= 0 && previous > 0) {
            scope().launch {
                CursorFxController.onDexDisconnected(app)
            }
        } else if (current > 0 && current != previous) {
            scope().launch {
                CursorFxController.onDexConnected(app, current)
            }
        }
    }

    override fun onHostDestroy() {
        lifecycleScope?.cancel()
        lifecycleScope = null
        CursorFxController.stopSamsungSizeObserver()
        CursorFxController.releaseOnHostDestroy()
    }

    override suspend fun prepareForPackageChange(context: Context) {
        lifecycleScope?.cancel()
        lifecycleScope = null
        CursorFxController.stopSamsungSizeObserver()
        // Preserve user profiles, schemes, and imported cursor assets across OTA updates.
        CursorFxController.prepareForTeardown(context, reason = "package_change", clearAllData = false)
    }

    override fun onPackageChangeFinished(host: HostContext) {
        val ctx = host.activity
        CursorFxController.ensureInitialized(ctx)
        CursorFxController.startSamsungSizeObserver(ctx)
        dexDisplayId = CursorFxController.detectActiveDexDisplayId(ctx)
        if (dexDisplayId > 0 && ShizukuAccess.status() == ShizukuStatus.READY) {
            scope().launch {
                CursorFxController.onDexConnected(ctx, dexDisplayId)
            }
        }
    }

    override suspend fun prepareForRemoval(context: Context) {
        lifecycleScope?.cancel()
        lifecycleScope = null
        CursorFxController.stopSamsungSizeObserver()
        CursorFxController.prepareForTeardown(context, reason = "module_removal", clearAllData = true)
    }

    override fun canRecoverOnPackageChange(): Boolean = true

    override fun inspect(context: Any?): List<RecoveryRegistry.Item> {
        val ctx = context as? Context ?: return emptyList()
        val persisted = CursorFxStateStore.load(ctx)
        if (!persisted.activeOwned && !persisted.pendingRestore) return emptyList()
        return listOf(
            RecoveryRegistry.Item(
                "cursorfx.default_pointer_icon",
                CursorFxPolicy.MODULE_ID,
                "Cursor Effects (Samsung DeX pointer & visibility)",
                "activeOwned=${persisted.activeOwned}, pendingRestore=${persisted.pendingRestore}, reason=${persisted.lastReason}",
                true,
                ShizukuAccess.status() == ShizukuStatus.READY,
                false,
                "Reconnect Shizuku or Samsung DeX to restore the default Samsung cursor.",
            ),
        )
    }

    override fun recover(context: Any?): String {
        val ctx = context as? Context ?: error("Context unavailable for Cursor Effects recovery")
        val reply = runBlocking {
            CursorFxController.restoreSamsungCursor(ctx, reason = "recovery_registry", forceRestore = true)
        }
        if (!reply.ok) {
            error("${reply.code}: ${reply.detail}")
        }
        return "${reply.code}: ${reply.detail}"
    }

    override fun exportBackup(context: Context): JSONObject = CursorFxController.exportBackupJson(context)

    override fun prepareRestore(context: Context, data: JSONObject): Runnable = Runnable {
        CursorFxController.applyBackupJson(context, data)
    }

    override fun collectDiagnostics(context: Context): List<String> {
        val persisted = CursorFxStateStore.load(context)
        val ui = CursorFxController.uiState.value
        val tel = CursorFxEffectOverlay.telemetry()
        val dex = CursorFxController.detectActiveDexDisplayId(context)
        return buildList {
            add("cursorfx.version=0.1.0-dev.7")
            add("cursorfx.engine=automatic_hybrid,backend=${ui.backendSelection?.selected?.key ?: "auto"},sizeStep=${ui.settings.pointerSizeStep}")
            add("cursorfx.phase=${ui.phase.name},overlay=${tel.running},alpha=${tel.overlayAlpha},forceHide=${tel.forceHideActive},region=${tel.regionState},popup=${tel.popupSummary}")
            add("cursorfx.perf=${tel.perf.formatCompact()}")
            add("cursorfx.pointerType=${tel.currentPointerType}(${tel.pointerSource}),watchdog=${tel.watchdogStatus}")
            add("cursorfx.profile=${ui.activeProfile.name},slots=${ui.activeProfile.schemeSlots.size},profiles=${ui.store.profiles.size}")
            add("cursorfx.dexDisplayId=$dex,res=${tel.resolutionText},autoApply=${ui.settings.autoApplyOnDexConnect}")
            add("cursorfx.bind=${CursorFxClient.lastBindDiagnostic()}")
            add("cursorfx.state=owned=${persisted.activeOwned},pendingRestore=${persisted.pendingRestore},reason=${persisted.lastReason}")
            if (ui.apiUsed.isNotBlank()) add("cursorfx.apiUsed=${ui.apiUsed}")
            if (ui.lastCode.isNotBlank()) add("cursorfx.lastCode=${ui.lastCode}")
            if (ui.lastDetail.isNotBlank()) add("cursorfx.detail=${ui.lastDetail.take(180)}")
        }
    }

    @Composable
    override fun buildOverviewCard(host: HostContext, shizuku: ShizukuStatus): OverviewCardState {
        val state by CursorFxController.uiState.collectAsStateWithLifecycle()
        val status = when {
            state.phase == CursorFxPhase.FULL_OVERLAY_ACTIVE ->
                stringResource(R.string.cfx_status_full_overlay_active)
            state.phase == CursorFxPhase.ACTIVE && state.isTimedPreview ->
                stringResource(R.string.cfx_status_active, state.remainingSeconds)
            state.phase == CursorFxPhase.ACTIVE ->
                stringResource(R.string.cfx_status_active_persistent)
            state.phase == CursorFxPhase.RESTORED -> stringResource(R.string.cfx_status_restored)
            state.phase == CursorFxPhase.BLOCKED -> stringResource(R.string.cfx_status_blocked)
            state.phase == CursorFxPhase.ERROR -> stringResource(R.string.cfx_status_error)
            else -> stringResource(R.string.cfx_status_idle)
        }
        val dexText = if (dexDisplayId > 0) {
            stringResource(R.string.cfx_dex_connected, dexDisplayId)
        } else {
            stringResource(R.string.cfx_dex_disconnected)
        }
        return OverviewCardState(
            title = stringResource(R.string.cfx_title),
            lines = listOf(
                OverviewItem(stringResource(R.string.cfx_overview_status), status),
                OverviewItem(stringResource(R.string.cfx_overview_dex), dexText),
            ),
            openPageLabel = stringResource(R.string.cfx_overview_open),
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
        CursorFxPanel(
            host = host,
            shizuku = shizuku,
            dexDisplayId = dexDisplayId,
            tooltip = tooltip,
            heading = heading,
        )
    }
}

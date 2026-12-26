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
        dexDisplayId = CursorFxController.detectActiveDexDisplayId(ctx)
        if (ShizukuAccess.status() == ShizukuStatus.READY) {
            scope().launch {
                CursorFxController.reconcilePendingRestoreIfNeeded(ctx, "host_create_recovery")
            }
        }
    }

    override fun onHostResume(host: HostContext) {
        val ctx = host.activity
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
        }
    }

    override fun onDisplaysChanged(context: Context) {
        val previous = dexDisplayId
        val current = CursorFxController.detectActiveDexDisplayId(context)
        dexDisplayId = current
        if (current <= 0 && previous > 0) {
            val app = context.applicationContext ?: context
            scope().launch {
                CursorFxController.onDexDisconnected(app)
            }
        }
    }

    override fun onHostDestroy() {
        lifecycleScope?.cancel()
        lifecycleScope = null
        CursorFxClient.releaseAsync()
    }

    override suspend fun prepareForPackageChange(context: Context) {
        lifecycleScope?.cancel()
        lifecycleScope = null
        CursorFxController.prepareForTeardown(context, reason = "package_change", clearPrefs = false)
    }

    override suspend fun prepareForRemoval(context: Context) {
        lifecycleScope?.cancel()
        lifecycleScope = null
        CursorFxController.prepareForTeardown(context, reason = "module_removal", clearPrefs = true)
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
                "Cursor Effects (Samsung DeX pointer)",
                "activeOwned=${persisted.activeOwned}, pendingRestore=${persisted.pendingRestore}, reason=${persisted.lastReason}",
                true,
                ShizukuAccess.status() == ShizukuStatus.READY,
                false,
                "Reconnect Shizuku and tap Restore Samsung cursor in Cursor Effects, or reconnect Samsung DeX.",
            ),
        )
    }

    override fun recover(context: Any?): String {
        val ctx = context as? Context ?: error("Context unavailable for Cursor Effects recovery")
        val reply = runBlocking {
            CursorFxController.restoreSamsungCursor(ctx, reason = "recovery_registry", forceRestore = false)
        }
        if (!reply.ok) {
            error("${reply.code}: ${reply.detail}")
        }
        return "${reply.code}: ${reply.detail}"
    }

    override fun collectDiagnostics(context: Context): List<String> {
        val persisted = CursorFxStateStore.load(context)
        val ui = CursorFxController.uiState.value
        val dex = CursorFxController.detectActiveDexDisplayId(context)
        return buildList {
            add("cursorfx.mode=poc-bitmap-pointer-icon")
            add("cursorfx.phase=${ui.phase.name}")
            add("cursorfx.dexDisplayId=$dex")
            add("cursorfx.bind=${CursorFxClient.lastBindDiagnostic()}")
            add("cursorfx.state=owned=${persisted.activeOwned},pendingRestore=${persisted.pendingRestore},reason=${persisted.lastReason}")
            if (ui.apiUsed.isNotBlank()) add("cursorfx.apiUsed=${ui.apiUsed}")
            if (ui.lastCode.isNotBlank()) add("cursorfx.lastCode=${ui.lastCode}")
            if (ui.binderSummary.isNotBlank()) add("cursorfx.binder=${ui.binderSummary.take(180)}")
            if (ui.lastDetail.isNotBlank()) add("cursorfx.detail=${ui.lastDetail.take(180)}")
        }
    }

    @Composable
    override fun buildOverviewCard(host: HostContext, shizuku: ShizukuStatus): OverviewCardState {
        val state by CursorFxController.uiState.collectAsStateWithLifecycle()
        val status = when (state.phase) {
            CursorFxPhase.ACTIVE -> stringResource(R.string.cfx_status_active, state.remainingSeconds)
            CursorFxPhase.RESTORED -> stringResource(R.string.cfx_status_restored)
            CursorFxPhase.BLOCKED -> stringResource(R.string.cfx_status_blocked)
            CursorFxPhase.ERROR -> stringResource(R.string.cfx_status_error)
            CursorFxPhase.IDLE -> stringResource(R.string.cfx_status_idle)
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

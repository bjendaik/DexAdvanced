package vn.spenairmouse.dex

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.bridge.OverviewCardState
import com.dexadvanced.shizuku.ShizukuStatus
import com.dexadvanced.lab.R as AppR

class SpenFeatureEntry : ModularFeature {
    override val id = "spen"

    override fun tutorial(context: Context) = com.dexadvanced.bridge.TutorialGuide(id, 1, listOf(
        com.dexadvanced.bridge.TutorialStep("pen-start", R.string.spen_feature_name, R.string.spen_tour_start,
            nativeViewId = R.id.spen_tour_start_button,
            applicable = { it.hasSpenHardware() && SpenSource.packaged() }),
    ))

    private var panel: SpenPanel? = null
    private var restoredScroll = 0

    override fun onHostCreate(host: HostContext, savedInstanceState: Bundle?) {
        restoredScroll = savedInstanceState?.getInt(SCROLL) ?: 0
    }

    override fun onHostStart(host: HostContext) {
        panel?.setHostStarted(true)
    }

    override fun onHostResume(host: HostContext) {
        if (!SessionState.watchingPen) host.activity.startPenWatcher()
    }

    override fun onHostStop(host: HostContext) {
        panel?.setHostStarted(false)
    }

    override fun onHostSaveInstanceState(outState: Bundle) {
        outState.putInt(SCROLL, panel?.scrollPosition() ?: restoredScroll)
    }

    override fun onHostDestroy() {
        panel?.destroy()
        panel = null
    }

    override fun handlesIntent(intent: Intent): Boolean = intent.getBooleanExtra(OPEN_SPEN, false)

    @Composable
    override fun buildOverviewCard(host: HostContext, shizuku: ShizukuStatus) = OverviewCardState(
        title = stringResource(AppR.string.nav_spen),
        statusText = stringResource(AppR.string.desc_spen),
        openPageLabel = stringResource(AppR.string.module_open),
    )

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
        val currentPanel = panel ?: SpenPanel(host.activity, restoredScroll).also {
            it.setHostStarted(host.activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            panel = it
        }
        key(currentPanel, dark, LocalDensity.current, primaryColor, onPrimaryColor, surfaceColor) {
            AndroidView(
                factory = { currentPanel.createView(it, dark, primaryColor, onPrimaryColor, surfaceColor) },
                modifier = Modifier.fillMaxSize(),
                onReset = null,
                onRelease = currentPanel::releaseView,
            )
        }
    }

    override fun collectDiagnostics(context: Context): List<String> = buildList {
        val settings = MouseSettings(context)
        val bindings = settings.buttonBindings
        add(
            "state running=${SessionState.running} starting=${SessionState.starting} " +
                "penConnected=${SessionState.penConnected} mode=${if (SessionState.scroll) "scroll" else "pointer"} " +
                "power=${SessionState.penPowerMode} sensitivity=${formatSpenSensitivity(settings.sensitivityPercent)}"
        )
        add(
            "buttons single=${bindings.singleClick.key} double=${bindings.doubleClick.key} " +
                "triple=${bindings.tripleClick.key} long=${bindings.longPress.key}"
        )
        val report = SessionState.batteryReport
        if (report != null) {
            addAll(report.diagnosticLines())
        } else {
            val local = SpenBatteryReader.probeLocal(context)
            addAll(local.diagnosticLines())
        }
    }

    override fun onPackageChangeFinished(host: HostContext) = onHostResume(host)

    override suspend fun prepareForPackageChange(context: Context) {
        MouseSessionService.prepareForPackageChange(context)
    }

    internal companion object {
        const val OPEN_SPEN = "com.dexadvanced.app.OPEN_SPEN"
        private const val SCROLL = "spen.scroll"
    }
}

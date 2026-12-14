package com.dexadvanced.bridge

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import com.dexadvanced.shizuku.ShizukuStatus
import org.json.JSONObject

/**
 * Decoupled UI & service contracts implemented by optional Dynamic Feature modules and consumed by Host.
 * Host never directly imports classes or resources from optional splits.
 */
interface HostContext {
    val activity: ComponentActivity
    fun openFeaturePage(featureId: String)
    fun openModuleCenter()
    fun manageShizuku()
    fun showMessage(message: String)
    fun launchDocumentPicker(mimeTypes: Array<String>, onPicked: (Uri) -> Unit)
}

data class OverviewItem(
    val label: String,
    val value: String,
    val tooltip: String? = null,
)

data class OverviewCardState(
    val title: String,
    val lines: List<OverviewItem> = emptyList(),
    val statusText: String? = null,
    val primaryActionLabel: String? = null,
    val primaryActionEnabled: Boolean = true,
    val primaryActionTooltip: String? = null,
    val onPrimaryAction: (() -> Unit)? = null,
    val openPageLabel: String? = null,
)

interface ModularFeature {
    val id: String

    fun isSupported(context: Context): Boolean = true

    fun tutorial(context: Context): TutorialGuide? = null

    /** Read-only preflight, before any feature is stopped for an APK change. */
    suspend fun checkPackageChange(context: Context) {}

    /** Called on a worker before Android can replace the package; throw if cleanup cannot be verified. */
    suspend fun prepareForPackageChange(context: Context) {}

    /** Restore and release only this module's resources, even in an active DeX session. */
    suspend fun prepareForRemoval(context: Context) = prepareForPackageChange(context)

    /** Restore access to controls after an unsuccessful removal; never restart a manual session. */
    fun onRemovalFinished(host: HostContext) {}

    /** Reconnect observers or resume behavior enabled in preferences, never a manual session. */
    fun onPackageChangeFinished(host: HostContext) {}

    fun handlesIntent(intent: Intent): Boolean = false

    fun onHostCreate(host: HostContext, savedInstanceState: Bundle?) {}
    fun onHostStart(host: HostContext) {}
    fun onHostResume(host: HostContext) {}
    fun onHostPause(host: HostContext) {}
    fun onHostStop(host: HostContext) {}
    fun onHostSaveInstanceState(outState: Bundle) {}
    fun onHostDestroy() {}
    fun onHostConfigurationChanged() {}

    fun onShizukuChanged(context: Context, status: ShizukuStatus) {}
    fun onDisplaysChanged(context: Context) {}

    @Composable
    fun buildOverviewCard(host: HostContext, shizuku: ShizukuStatus): OverviewCardState? = null

    @Composable
    fun ComposeContent(
        host: HostContext,
        shizuku: ShizukuStatus,
        dark: Boolean,
        primaryColor: Int,
        onPrimaryColor: Int,
        surfaceColor: Int,
        iconRes: Int,
        tooltip: @Composable (String, @Composable () -> Unit) -> Unit,
        heading: @Composable () -> Unit,
    ) {}

    fun createAndroidView(
        context: Context,
        dark: Boolean,
        primaryColor: Int,
        onPrimaryColor: Int,
        surfaceColor: Int,
        iconRes: Int,
    ): View? = null

    fun releaseAndroidView(view: View) {}

    fun exportBackup(context: Context): JSONObject? = null

    fun prepareRestore(context: Context, data: JSONObject): Runnable? = null

    fun collectDiagnostics(context: Context): List<String> = emptyList()

    fun recentActivityLogs(context: Context): List<String> = emptyList()
}

/** Shared interface between Display Control and DeX Web virtual display settings without split-to-split imports. */
interface VirtualDisplayControls {
    fun ratio(): Spinner
    fun resolution(): Spinner
    fun density(): Spinner
    fun refreshRate(): Spinner
    fun apply(): Button
    fun reset(): Button
    fun frameRate(): TextView
    fun targetRate(): TextView
    fun currentMode(): TextView
    fun feedback(): TextView
    fun refreshDisplays(): Runnable
}

interface VirtualDisplayBridge {
    fun isSupported(): Boolean
    fun hasVirtualDisplay(): Boolean
    fun isInternalDisplay(displayId: Int, name: String): Boolean
    fun virtualSettingsTitle(context: Context): String
    fun attachControls(controls: VirtualDisplayControls)
}

object BridgeRegistry {
    @Volatile
    var virtualDisplay: VirtualDisplayBridge? = null
}


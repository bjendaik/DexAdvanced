package com.dexadvanced.lab.acceptancebridge

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import com.dexadvanced.acceptancebridge.AcceptanceBridgeLogic
import com.dexadvanced.acceptancebridge.AcceptanceBridgePanel
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.bridge.OverviewCardState
import com.dexadvanced.bridge.OverviewItem
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.shizuku.ShizukuStatus

class AcceptanceBridgeFeatureEntry : ModularFeature {
    override val id: String = AcceptanceBridgeLogic.MODULE_ID

    override suspend fun prepareForPackageChange(context: Context) {
        CoreServices.resources().release(AcceptanceBridgeLogic.MODULE_ID)
    }

    override suspend fun prepareForRemoval(context: Context) {
        CoreServices.resources().release(AcceptanceBridgeLogic.MODULE_ID)
    }

    override fun collectDiagnostics(context: Context): List<String> = listOf(
        "acceptancebridge.mode=one-time-base-acceptance-updater",
        "acceptancebridge.pointer=${AcceptanceBridgeLogic.ACCEPTANCE_URL}",
    )

    @Composable
    override fun buildOverviewCard(host: HostContext, shizuku: ShizukuStatus): OverviewCardState {
        val vi = LocalConfiguration.current.locales[0].language.equals("vi", ignoreCase = true)
        return OverviewCardState(
            title = if (vi) "Cập nhật Base Acceptance" else "Acceptance Base Updater",
            lines = listOf(
                OverviewItem(
                    label = if (vi) "Chức năng" else "Purpose",
                    value = if (vi) "Nâng cấp từ Base 0.4.36 lên Base 0.4.37+ Acceptance" else "Upgrade Base 0.4.36 to Acceptance Base 0.4.37+",
                ),
            ),
            openPageLabel = if (vi) "Mở trình cập nhật" else "Open updater",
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
        AcceptanceBridgePanel(host = host, heading = heading)
    }
}

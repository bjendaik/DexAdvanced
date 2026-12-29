package com.dexadvanced.lab.phonemirror

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.bridge.OverviewCardState
import com.dexadvanced.bridge.OverviewItem
import com.dexadvanced.lab.R as AppR
import com.dexadvanced.phonemirror.DexScreenOffService
import com.dexadvanced.phonemirror.PhoneMirrorClient
import com.dexadvanced.phonemirror.PhoneMirrorOverlayService
import com.dexadvanced.phonemirror.PhoneMirrorPanel
import com.dexadvanced.phonemirror.R
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

class PhoneMirrorFeatureEntry : ModularFeature {
    override fun tutorial(context: Context) = com.dexadvanced.bridge.TutorialGuide(id, 1, listOf(
        com.dexadvanced.bridge.TutorialStep("mirror-pip", R.string.pm_pip_title, R.string.pm_tour_overlay, anchor = "mirror:pip"),
    ))
    override val id: String = "phonemirror"
    private var panel: PhoneMirrorPanel? = null

    override suspend fun prepareForPackageChange(context: Context) {
        val client = PhoneMirrorClient.shared(context)
        client.acquire()
        try {
            PhoneMirrorOverlayService.stop(context)
            withTimeout(6_000) { PhoneMirrorOverlayService.activeFlow.first { !it } }
            client.stopMirrorForPackageChange()
            CoreServices.resources().release(id)
        } finally {
            client.releaseRef()
        }
    }

    override fun handlesIntent(intent: Intent): Boolean =
        intent.getBooleanExtra(PhoneMirrorPanel.OPEN_PAGE, false)

    override fun onHostCreate(host: HostContext, savedInstanceState: Bundle?) {
        panel = PhoneMirrorPanel(host.activity)
    }

    override fun onHostDestroy() {
        panel?.destroy()
        panel = null
    }

    private fun setEnabled(context: Context, enabled: Boolean, host: HostContext) {
        if (enabled && ShizukuAccess.status() != ShizukuStatus.READY) {
            host.showMessage(context.getString(R.string.pm_dex_screen_off_need_shizuku))
            return
        }
        DexScreenOffService.setEnabled(context, enabled)
    }

    @Composable
    override fun buildOverviewCard(host: HostContext, shizuku: ShizukuStatus): OverviewCardState {
        val context = host.activity
        val pipActive by PhoneMirrorOverlayService.activeFlow.collectAsState()
        val dexScreenOffState by DexScreenOffService.statusFlow.collectAsState()
        val dexAlwaysOff = dexScreenOffState.enabled || DexScreenOffService.isEnabled(context)
        val statusValue = when {
            pipActive -> stringResource(AppR.string.overview_phone_mirror_pinned)
            dexScreenOffState.biometricWake -> stringResource(R.string.pm_dex_screen_off_biometric_wake)
            dexAlwaysOff && dexScreenOffState.physicalScreenOff -> stringResource(R.string.pm_dex_screen_off_active)
            dexAlwaysOff -> stringResource(R.string.pm_dex_screen_off_waiting_dex)
            else -> stringResource(R.string.pm_idle_title)
        }
        return OverviewCardState(
            title = stringResource(R.string.pm_pip_title),
            lines = listOf(
                OverviewItem(stringResource(R.string.pm_overview_status), statusValue),
            ),
            openPageLabel = stringResource(R.string.z_pm_open_page),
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
        val currentPanel = panel ?: PhoneMirrorPanel(host.activity).also { panel = it }
        val pacingState = remember {
            mutableStateOf(CoreServices.displayState().usesPhonePanelPacing())
        }
        DisposableEffect(Unit) {
            val sub = CoreServices.observeDisplayState { snapshot ->
                pacingState.value = snapshot.usesPhonePanelPacing()
            }
            onDispose { sub.close() }
        }
        val localizedTitle = stringResource(R.string.pm_pip_title)
        currentPanel.Content(
            shizuku = shizuku,
            dark = dark,
            onManageShizuku = { host.manageShizuku() },
            tooltip = tooltip,
            heading = { LocalizedPageHeading(localizedTitle, iconRes) },
            phonePanelPacingNotice = pacingState.value,
        )
    }
}

@Composable
private fun LocalizedPageHeading(title: String, @DrawableRes icon: Int) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(26.dp),
                tint = MaterialTheme.colorScheme.onPrimary,
            )
        }
        Text(
            title,
            color = MaterialTheme.colorScheme.onBackground,
            style = MaterialTheme.typography.headlineMedium.copy(fontSize = 26.sp),
            fontWeight = FontWeight.Bold,
        )
    }
}

package com.dexadvanced.phonemirror

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.dexadvanced.shizuku.ShizukuStatus

/** Switch card shown inside the Display tab to keep the phone screen off whenever DeX is active. */
@Composable
fun DexScreenOffSwitchCard(
    shizuku: ShizukuStatus,
    onManageShizuku: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val status by DexScreenOffService.statusFlow.collectAsState()
    var localChecked by remember { mutableStateOf(DexScreenOffService.isEnabled(context)) }

    LaunchedEffect(status.enabled) {
        localChecked = DexScreenOffService.isEnabled(context)
    }

    Card(
        modifier = modifier
            .widthIn(max = 1050.dp)
            .fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(R.string.pm_dex_screen_off_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                val desc = when {
                    shizuku != ShizukuStatus.READY -> stringResource(R.string.pm_dex_screen_off_need_shizuku)
                    !localChecked -> stringResource(R.string.pm_dex_screen_off_desc)
                    status.error.isNotEmpty() -> status.error
                    status.biometricWake -> stringResource(R.string.pm_dex_screen_off_biometric_wake)
                    status.dexConnected && status.physicalScreenOff -> stringResource(R.string.pm_dex_screen_off_active)
                    !status.dexConnected -> stringResource(R.string.pm_dex_screen_off_waiting_dex)
                    else -> stringResource(R.string.pm_dex_screen_off_desc)
                }
                Text(
                    text = desc,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (status.error.isNotEmpty() && localChecked) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            if (shizuku != ShizukuStatus.READY) {
                TextButton(onClick = onManageShizuku) {
                    Text(stringResource(R.string.pm_manage_shizuku))
                }
            }
            Switch(
                checked = localChecked,
                enabled = shizuku == ShizukuStatus.READY || localChecked,
                onCheckedChange = { checked ->
                    localChecked = checked
                    DexScreenOffService.setEnabled(context, checked)
                },
            )
        }
    }
}

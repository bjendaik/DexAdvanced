package com.dexadvanced.lab.poc

import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.bridge.OverviewCardState
import com.dexadvanced.bridge.OverviewItem
import com.dexadvanced.poc.R
import com.dexadvanced.sdk.CoreContract
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.shizuku.ShizukuStatus

class PocFeatureEntry : ModularFeature {
    override val id: String = "poc_dynamic"
    private var pings by mutableIntStateOf(0)

    override fun onHostCreate(host: HostContext, savedInstanceState: Bundle?) {
        pings = savedInstanceState?.getInt("poc_pings", 0) ?: 0
    }

    override fun onHostSaveInstanceState(outState: Bundle) {
        outState.putInt("poc_pings", pings)
    }

    override suspend fun prepareForPackageChange(context: Context) {
        CoreServices.resources().release(id)
    }

    override fun collectDiagnostics(context: Context): List<String> = listOf(
        "poc_dynamic.pings=$pings",
        "poc_dynamic.core=${CoreContract.CURRENT.version()}/api${CoreContract.CURRENT.apiVersion()}",
    )

    @Composable
    override fun buildOverviewCard(host: HostContext, shizuku: ShizukuStatus): OverviewCardState =
        OverviewCardState(
            title = host.activity.getString(R.string.poc_dist_title),
            lines = listOf(
                OverviewItem("Core", "${CoreContract.CURRENT.version()} (API ${CoreContract.CURRENT.apiVersion()})"),
                OverviewItem("SDK", Build.VERSION.SDK_INT.toString()),
            ),
            openPageLabel = "Open PoC",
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
        Column(Modifier.padding(16.dp)) {
            heading()
            Spacer(Modifier.height(12.dp))
            Text(
                text = host.activity.getString(R.string.poc_dist_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Loaded dynamically onto Base 0.4.35 / Core ${CoreContract.CURRENT.version()} (API ${CoreContract.CURRENT.apiVersion()}). Interactive check count: $pings",
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(12.dp))
            androidx.compose.material3.OutlinedButton(onClick = { pings++ }) {
                Text("Verify split execution ($pings)")
            }
        }
    }
}

package com.dexadvanced.app

import androidx.compose.ui.res.stringResource
import android.content.Context
import android.view.View
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.chargingdisplay.test.BatteryProtectionStatus
import com.chargingdisplay.test.LogEntry
import com.dexadvanced.shizuku.ShizukuStatus
import com.nhb.sda.DisplayModule
import dev.dexweb.DexWeb
import vn.spenairmouse.dex.SpenStatus

enum class Destination(@StringRes val labelRes: Int, @DrawableRes val icon: Int) {
    OVERVIEW(R.string.nav_overview, R.drawable.ic_dashboard),
    DISPLAY(R.string.nav_display, R.drawable.ic_display),
    SPEN(R.string.nav_spen, R.drawable.ic_pen),
    DEX_WEB(R.string.nav_dex_web, R.drawable.ic_dex_web),
    PHONE_MIRROR(R.string.nav_phone_mirror, R.drawable.ic_phone_mirror),
    MULTI_MONITOR(R.string.nav_multi_monitor, R.drawable.ic_multi_monitor),
    CHARGING(R.string.nav_charging, R.drawable.ic_battery),
    SETTINGS(R.string.nav_settings, R.drawable.ic_settings)
}

fun dexColors(dark: Boolean): ColorScheme {
    return if (dark) {
        darkColorScheme(
            primary = Color(0xFFADC6FF), onPrimary = Color(0xFF0B192B),
            primaryContainer = Color(0xFF253D63), onPrimaryContainer = Color(0xFFE0EBFF),
            secondaryContainer = Color(0xFF293A55), onSecondaryContainer = Color(0xFFDCE9FF),
            surface = Color(0xFF111722),
            background = Color(0xFF0C1019), onBackground = Color.White,
            surfaceContainer = Color(0xFF1A2333),
            surfaceVariant = Color(0xFF242D3E)
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF2857BA), onPrimary = Color.White,
            primaryContainer = Color(0xFFDAE6FF), onPrimaryContainer = Color(0xFF142F5E),
            secondaryContainer = Color(0xFFDBE7FB), onSecondaryContainer = Color(0xFF172C49),
            surface = Color(0xFFFBFCFF), background = Color(0xFFEFF3FA), onBackground = Color.Black,
            surfaceContainer = Color(0xFFE9EFF9), surfaceVariant = Color(0xFFE5EBF6)
        )
    }
}

@Composable
internal fun DexApp(
    appearance: Appearance,
    dark: Boolean,
    colors: ColorScheme,
    displayStatus: DisplayStatus,
    displayControls: DisplayModule.State?,
    battery: BatteryStatus,
    protection: BatteryProtectionStatus,
    chargingLog: List<LogEntry>,
    pen: SpenStatus?,
    shizuku: ShizukuStatus,
    notificationsEnabled: Boolean,
    requestedPage: Destination?,
    onPageOpened: () -> Unit,
    onToggleDisplay: () -> Unit,
    makeDisplayView: (Context) -> View,
    onToggleSpen: () -> Unit,
    onToggleProtection: () -> Unit,
    chargingContent: @Composable () -> Unit,
    onShizuku: () -> Unit,
    onRevokeShizuku: () -> Unit,
    onNotificationSettings: () -> Unit,
    onAppearance: (Appearance) -> Unit,
    onLanguage: (AppLanguage) -> Unit,
    onExport: () -> Unit,
    onImport: () -> Unit,
    updateState: UpdateState,
    onSoftwareUpdate: () -> Unit,
    makeSpenView: (Context) -> View,
    releaseSpenView: (View) -> Unit,
    makeDexWebView: (Context) -> View,
    releaseDexWebView: (View) -> Unit,
    phoneMirrorContent: @Composable () -> Unit,
    multiMonitorContent: @Composable () -> Unit,
    onAnalyzeBug: suspend (Context) -> BugReport,
    activityLog: List<String>
) {
    var savedPage by rememberSaveable { mutableStateOf(Destination.OVERVIEW) }
    val destinations = Destination.entries.filter {
        when (it) {
            Destination.SPEN -> pen != null
            Destination.DEX_WEB -> DexWeb.isSupported()
            else -> true
        }
    }
    val selected = savedPage.takeIf { it in destinations } ?: Destination.OVERVIEW
    var collapsed by rememberSaveable { mutableStateOf(false) }
    val pageState = rememberSaveableStateHolder()
    LaunchedEffect(requestedPage) {
        if (requestedPage != null) {
            savedPage = requestedPage.takeIf { it in destinations } ?: Destination.OVERVIEW
            onPageOpened()
        }
    }
    MaterialTheme(colorScheme = colors) {
        BoxWithConstraints(Modifier.fillMaxSize().background(colors.background)) {
            val left = when (appearance.menu) {
                MenuPosition.AUTO -> maxWidth >= 840.dp
                MenuPosition.BOTTOM -> false
                MenuPosition.LEFT -> true
            }
            val canExpand = maxWidth >= 500.dp
            val useRail = collapsed || !canExpand
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    if (left) {
                        Sidebar(destinations, selected, useRail, canExpand, { collapsed = !collapsed }) {
                            savedPage = it
                        }
                    }
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        pageState.SaveableStateProvider(selected.name) {
                            when (selected) {
                                Destination.OVERVIEW -> OverviewPage(
                                    displayStatus, displayControls, battery, protection, pen, shizuku,
                                    onToggleDisplay, onToggleSpen, onToggleProtection,
                                    onShizuku = onShizuku,
                                    onOpenFeature = { savedPage = it }
                                )
                                Destination.DISPLAY -> key(dark, LocalDensity.current) {
                                    AndroidView(factory = makeDisplayView, modifier = Modifier.fillMaxSize())
                                }
                                Destination.SPEN -> key(dark, LocalDensity.current) {
                                    AndroidView(
                                        factory = makeSpenView,
                                        modifier = Modifier.fillMaxSize(),
                                        onReset = null,
                                        onRelease = releaseSpenView
                                    )
                                }
                                Destination.DEX_WEB -> key(dark, LocalDensity.current) {
                                    AndroidView(
                                        factory = makeDexWebView,
                                        modifier = Modifier.fillMaxSize(),
                                        onReset = null,
                                        onRelease = releaseDexWebView
                                    )
                                }
                                Destination.PHONE_MIRROR -> phoneMirrorContent()
                                Destination.MULTI_MONITOR -> multiMonitorContent()
                                Destination.CHARGING -> chargingContent()
                                Destination.SETTINGS -> SettingsPage(
                                    appearance, shizuku, notificationsEnabled, displayControls,
                                    activityLog, chargingLog, onAppearance, onLanguage, onShizuku, onRevokeShizuku,
                                    onNotificationSettings, onExport, onImport, updateState, onSoftwareUpdate,
                                    onAnalyzeBug
                                )
                            }
                        }
                    }
                }
                if (!left) {
                    BottomNavigation(destinations, selected) { savedPage = it }
                }
            }
        }
    }
}

@Composable
private fun BottomNavigation(
    destinations: List<Destination>,
    selected: Destination,
    onSelect: (Destination) -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val visibleCount = if (maxWidth < 400.dp) 4 else 5
        val scrollable = maxWidth < 600.dp && destinations.size > visibleCount
        val itemWidth = (maxWidth / (visibleCount + 0.5f)).coerceAtLeast(60.dp)
        NavigationBar(windowInsets = WindowInsets(0, 0, 0, 0)) {
            if (scrollable) {
                val listState = rememberLazyListState()
                LaunchedEffect(selected, destinations, itemWidth) {
                    val selectedIndex = destinations.indexOf(selected)
                    if (selectedIndex < 0) return@LaunchedEffect
                    val layout = listState.layoutInfo
                    val item = layout.visibleItemsInfo.firstOrNull { it.key == selected.name }
                    if (item == null) {
                        listState.animateScrollToItem(selectedIndex)
                    } else if (item.offset < layout.viewportStartOffset) {
                        listState.animateScrollBy((item.offset - layout.viewportStartOffset).toFloat())
                    } else if (item.offset + item.size > layout.viewportEndOffset) {
                        listState.animateScrollBy((item.offset + item.size - layout.viewportEndOffset).toFloat())
                    }
                }
                LazyRow(modifier = Modifier.fillMaxWidth(), state = listState) {
                    items(destinations, key = { it.name }) { item ->
                        Row(Modifier.width(itemWidth)) {
                            DestinationBarItem(item, selected, onSelect, wrapLabel = true)
                        }
                    }
                }
            } else {
                destinations.forEach { DestinationBarItem(it, selected, onSelect) }
            }
        }
    }
}

@Composable
private fun RowScope.DestinationBarItem(
    item: Destination,
    selected: Destination,
    onSelect: (Destination) -> Unit,
    wrapLabel: Boolean = false
) {
    NavigationBarItem(
        selected = item == selected,
        onClick = { onSelect(item) },
        icon = { DestinationIcon(item) },
        label = {
            Text(
                stringResource(item.labelRes), color = MaterialTheme.colorScheme.onBackground,
                fontSize = if (wrapLabel) 11.sp else 10.sp,
                maxLines = if (wrapLabel) 2 else 1,
                textAlign = TextAlign.Center,
                overflow = TextOverflow.Ellipsis
            )
        }
    )
}

@Composable
private fun Sidebar(
    destinations: List<Destination>,
    selected: Destination,
    collapsed: Boolean,
    canExpand: Boolean,
    onToggle: () -> Unit,
    onSelect: (Destination) -> Unit
) {
    if (collapsed) {
        NavigationRail(
            windowInsets = WindowInsets(0, 0, 0, 0),
            header = { if (canExpand) MenuButton(stringResource(R.string.expand_menu), onToggle) },
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                destinations.forEach { item ->
                    NavigationRailItem(
                        selected = item == selected,
                        onClick = { onSelect(item) },
                        icon = { DestinationIcon(item, stringResource(item.labelRes)) }
                    )
                }
            }
        }
    } else {
        Surface(
            modifier = Modifier.width(230.dp).fillMaxHeight(),
            color = MaterialTheme.colorScheme.surfaceContainer
        ) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                MenuButton(stringResource(R.string.collapse_menu), onToggle)
                Text("DeX Advanced", Modifier.padding(start = 10.dp, top = 12.dp, bottom = 23.dp),
                    style = MaterialTheme.typography.titleLarge)
                destinations.forEach { item ->
                    NavigationDrawerItem(
                        label = { Text(stringResource(item.labelRes), color = MaterialTheme.colorScheme.onBackground) },
                        selected = item == selected,
                        onClick = { onSelect(item) },
                        icon = { DestinationIcon(item) }
                    )
                }
            }
        }
    }
}

@Composable
private fun MenuButton(label: String, onClick: () -> Unit) {
    IconButton(onClick) { Icon(painterResource(R.drawable.ic_menu), label) }
}

@Composable
private fun DestinationIcon(destination: Destination, label: String? = null) {
    Icon(painterResource(destination.icon), label, Modifier.size(23.dp))
}

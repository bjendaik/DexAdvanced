package com.dexadvanced.lab

import android.content.Context
import android.view.View
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.animateScrollBy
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.dexadvanced.bridge.HostContext
import com.dexadvanced.bridge.LocalTutorialTargets
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.bridge.TutorialTargets
import com.dexadvanced.shizuku.ShizukuStatus

internal data class NavDestination(
    val id: String,
    val label: String,
    @DrawableRes val icon: Int,
    val feature: ModularFeature? = null,
    val activitySpec: ModuleRegistry.Spec? = null,
    val updateAvailable: Boolean = false,
)

internal object NavIds {
    const val OVERVIEW = "overview"
    const val MODULES = "modules"
    const val SETTINGS = "settings"
}

@Composable
internal fun DexApp(
    host: HostContext,
    appearance: Appearance,
    dark: Boolean,
    colors: ColorScheme,
    displayStatus: DisplayStatus,
    battery: BatteryStatus,
    shizuku: ShizukuStatus,
    installedSpecs: List<ModuleRegistry.Spec>,
    loadedFeatures: Map<String, ModularFeature>,
    pinnedModuleIds: List<String>,
    requestedPageId: String?,
    onPageOpened: () -> Unit,
    onShizuku: () -> Unit,
    onRevokeShizuku: () -> Unit,
    onAppearance: (Appearance) -> Unit,
    onExport: () -> Unit,
    onImport: () -> Unit,
    onOpenForegroundModule: (ModuleRegistry.Spec) -> Unit,
    onToggleModulePin: (String) -> Unit,
    onMoveModulePin: (String, String) -> Unit,
    withInstallPermission: (() -> Unit) -> Unit,
    onRefreshModules: () -> Unit,
    moduleRefreshNonce: Int,
    requestedError: String?,
    onReportOpened: () -> Unit,
) {
    val context = LocalContext.current
    val latest by ModuleUpdates.latest.collectAsStateWithLifecycle()
    val offers by ModuleUpdates.offers.collectAsStateWithLifecycle()
    LaunchedEffect(offers) { onRefreshModules() }
    val updates = offers.updates
    val pages = buildList {
        add(NavDestination(NavIds.OVERVIEW, stringResource(R.string.nav_overview), R.drawable.ic_dashboard))
        for (spec in installedSpecs) {
            val feature = loadedFeatures[spec.id]
            val title = spec.title(context)
            val iconRes = spec.iconRes(context)
            when {
                spec.activityClass != null ->
                    add(NavDestination(spec.id, title, iconRes,
                        activitySpec = spec, updateAvailable = spec.id in updates))
                feature != null ->
                    add(NavDestination(spec.id, title, iconRes, feature,
                        updateAvailable = spec.id in updates))
            }
        }
        add(NavDestination(NavIds.MODULES, stringResource(R.string.nav_modules), R.drawable.ic_menu,
            updateAvailable = updates.isNotEmpty()))
        add(NavDestination(NavIds.SETTINGS, stringResource(R.string.nav_settings), R.drawable.ic_settings))
    }
    val pagesById = pages.associateBy { it.id }
    val destinations = buildList {
        add(pages.first())
        addAll(pinnedModuleIds.mapNotNull(pagesById::get))
        addAll(pages.takeLast(2))
    }

    var savedPageId by rememberSaveable { mutableStateOf(NavIds.OVERVIEW) }
    val selected = pages.firstOrNull { it.id == savedPageId && it.activitySpec == null } ?: pages.first()
    val selectDestination: (NavDestination) -> Unit = { destination ->
        val activitySpec = destination.activitySpec
        if (activitySpec != null) onOpenForegroundModule(activitySpec)
        else savedPageId = destination.id
    }
    var collapsed by rememberSaveable { mutableStateOf(false) }
    val pageState = rememberSaveableStateHolder()
    val general = remember(installedSpecs.isNotEmpty(), pinnedModuleIds.firstOrNull()) {
        generalTour(installedSpecs.isNotEmpty(), pinnedModuleIds.firstOrNull())
    }
    val prefs = remember { context.getSharedPreferences("tutorial_progress", Context.MODE_PRIVATE) }
    var guideId by rememberSaveable { mutableStateOf<String?>(null) }
    var guideIndex by rememberSaveable { mutableStateOf(0) }
    var guideReplay by rememberSaveable { mutableStateOf(false) }
    val chosenFeature = loadedFeatures[guideId]
    val moduleGuide = remember(chosenFeature, context) { chosenFeature?.tutorial(context) }
    val tour = remember(guideId, moduleGuide, guideReplay, general) {
        when (guideId) {
            "general" -> general
            null -> emptyList()
            else -> moduleGuide?.let { guide ->
                val steps = if (guideReplay) guide.steps.filter { it.applicable(context) }
                    else TutorialProgress.remaining(context, guide)
                steps.map { TourPage(checkNotNull(chosenFeature).id, it) }
            }.orEmpty()
        }
    }
    val step = tour.getOrNull(guideIndex)
    val coords = remember { mutableStateMapOf<String, Rect>() }
    val anchorUpdate: (String, Rect?) -> Unit = remember {
        { id, bounds -> if (bounds == null) coords.remove(id) else coords[id] = bounds }
    }
    val nativeRoot = LocalView.current.rootView
    val activeStep = step?.step
    val nativeBounds = if ((activeStep?.nativeViewId ?: 0) != 0) {
        nativeTutorialBounds(nativeRoot, checkNotNull(activeStep).nativeViewId)
    } else null

    fun startGuide(id: String, replay: Boolean) {
        guideIndex = 0
        guideReplay = replay
        guideId = id
    }
    fun endGuide() {
        if (guideId == "general") prefs.edit().putBoolean("general.done", true).apply()
        else if (moduleGuide != null) TutorialProgress.complete(
            context, moduleGuide.id, moduleGuide.version, tour.map { it.step.id },
        )
        guideId = null
        guideIndex = 0
    }

    LaunchedEffect(Unit) {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        if (guideId == null && requestedError == null && requestedPageId == null &&
            !prefs.getBoolean("general.done", false) && info.firstInstallTime == info.lastUpdateTime) {
            startGuide("general", false)
        }
    }
    LaunchedEffect(selected.id, selected.feature, guideId, requestedError) {
        val feature = selected.feature ?: return@LaunchedEffect
        if (guideId == null && requestedError == null && feature.isSupported(context)) {
            val guide = feature.tutorial(context)
            if (guide != null && TutorialProgress.remaining(context, guide).isNotEmpty()) startGuide(feature.id, false)
        }
    }
    LaunchedEffect(step?.page) { if (step != null) savedPageId = step.page }

    LaunchedEffect(requestedPageId, pagesById.keys) {
        if (requestedPageId != null) {
            guideId = null
            guideIndex = 0
            if (pages.any { it.id == requestedPageId && it.activitySpec == null }) {
                savedPageId = requestedPageId
            }
            onPageOpened()
        }
    }

    MaterialTheme(colorScheme = colors) {
        CompositionLocalProvider(LocalTutorialTargets provides TutorialTargets(activeStep?.anchor, anchorUpdate)) {
        BoxWithConstraints(Modifier.fillMaxSize().background(colors.background)) {
            val left = when (appearance.menu) {
                MenuPosition.AUTO -> maxWidth >= 840.dp
                MenuPosition.BOTTOM -> false
                MenuPosition.LEFT -> true
            }
            val canExpand = maxWidth >= 500.dp
            val useRail = collapsed || !canExpand
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
                .then(if (step != null) Modifier.clearAndSetSemantics {} else Modifier)) {
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    if (left) {
                        Sidebar(
                            destinations, selected, useRail, canExpand,
                            { collapsed = !collapsed }, selectDestination, onMoveModulePin,
                        )
                    }
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        pageState.SaveableStateProvider(selected.id) {
                            when (selected.id) {
                                NavIds.OVERVIEW -> OverviewPage(
                                    host = host,
                                    displayStatus = displayStatus,
                                    battery = battery,
                                    shizuku = shizuku,
                                    installedSpecs = installedSpecs,
                                    loadedFeatures = loadedFeatures,
                                    onShizuku = onShizuku,
                                    onOpenFeature = { id -> savedPageId = id },
                                    onOpenForegroundModule = onOpenForegroundModule,
                                    onOpenModuleCenter = { savedPageId = NavIds.MODULES },
                                    onRefresh = onRefreshModules,
                                    withInstallPermission = withInstallPermission,
                                    refreshNonce = moduleRefreshNonce,
                                )
                                NavIds.MODULES -> ModuleCenterPage(
                                    withInstallPermission = withInstallPermission,
                                    refreshNonce = moduleRefreshNonce,
                                    loadedFeatures = loadedFeatures,
                                    pinnedIds = pinnedModuleIds.toSet(),
                                    shizuku = shizuku,
                                    onShizuku = onShizuku,
                                    onTogglePin = onToggleModulePin,
                                    onOpenFeature = { id -> savedPageId = id },
                                    onOpenForegroundModule = onOpenForegroundModule,
                                    onRefresh = onRefreshModules,
                                    latest = latest,
                                    offers = offers,
                                )
                                NavIds.SETTINGS -> SettingsPage(
                                    activity = host.activity,
                                    appearance = appearance,
                                    shizuku = shizuku,
                                    loadedFeatures = loadedFeatures,
                                    onAppearance = onAppearance,
                                    onShizuku = onShizuku,
                                    onRevokeShizuku = onRevokeShizuku,
                                    onExport = onExport,
                                    onImport = onImport,
                                    withInstallPermission = withInstallPermission,
                                    requestedError = requestedError,
                                    onReportOpened = onReportOpened,
                                    onReplay = { startGuide(it, true) },
                                )
                                else -> {
                                    val feature = selected.feature
                                    val spec = installedSpecs.firstOrNull { it.id == selected.id }
                                     if (feature != null && spec != null && !feature.isSupported(context)) {
                                         Page(selected.label, selected.icon) {
                                             Text(stringResource(R.string.module_device_unsupported))
                                         }
                                     } else if (feature != null && spec != null) {
                                        val primaryInt = colors.primary.toArgb()
                                        val onPrimaryInt = colors.onPrimary.toArgb()
                                        val surfaceInt = colors.surface.toArgb()
                                        val density = LocalDensity.current
                                        key(feature, context, dark, density, primaryInt, onPrimaryInt, surfaceInt) {
                                            // Native panels hold references to their controls. Keep those
                                            // references tied to the view AndroidView actually displays.
                                            val moduleView = remember {
                                                feature.createAndroidView(
                                                    context, dark, primaryInt, onPrimaryInt, surfaceInt, spec.iconRes(context)
                                                )
                                            }
                                            if (moduleView != null) {
                                                AndroidView(
                                                    factory = { moduleView },
                                                    modifier = Modifier.fillMaxSize(),
                                                    onReset = null,
                                                    onRelease = { view -> feature.releaseAndroidView(view) },
                                                )
                                            } else {
                                                feature.ComposeContent(
                                                    host = host,
                                                    shizuku = shizuku,
                                                    dark = dark,
                                                    primaryColor = primaryInt,
                                                    onPrimaryColor = onPrimaryInt,
                                                    surfaceColor = surfaceInt,
                                                    iconRes = spec.iconRes(context),
                                                    tooltip = { tip, content -> HoverTooltip(tip, content = content) },
                                                    heading = { PageHeading(selected.label, selected.icon) },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (!left) {
                    BottomNavigation(destinations, selected, selectDestination, onMoveModulePin)
                }
            }
            if (step != null) GuidedTourOverlay(
                step.step, nativeBounds ?: step.step.anchor?.let { coords[it] }, guideIndex, tour.size,
                onBack = { guideIndex-- }, onSkip = { endGuide() },
                onNext = { if (guideIndex + 1 == tour.size) endGuide() else guideIndex++ },
                modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
            )
        }
        }
    }
}

@Composable
private fun BottomNavigation(
    destinations: List<NavDestination>,
    selected: NavDestination,
    onSelect: (NavDestination) -> Unit,
    onMove: (String, String) -> Unit,
) {
    val drag = rememberPinnedNavigationDrag(vertical = false, onMove = onMove)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val visibleCount = if (maxWidth < 400.dp) 4 else 5
        val scrollable = maxWidth < 600.dp && destinations.size > visibleCount
        val itemWidth = (maxWidth / (visibleCount + 0.5f)).coerceAtLeast(60.dp)
        NavigationBar(windowInsets = WindowInsets(0, 0, 0, 0)) {
            if (scrollable) {
                val listState = rememberLazyListState()
                LaunchedEffect(selected.id, destinations.size, itemWidth) {
                    val selectedIndex = destinations.indexOfFirst { it.id == selected.id }
                    if (selectedIndex < 0) return@LaunchedEffect
                    val layout = listState.layoutInfo
                    val item = layout.visibleItemsInfo.firstOrNull { it.key == selected.id }
                    if (item == null) {
                        listState.animateScrollToItem(selectedIndex)
                    } else if (item.offset < layout.viewportStartOffset) {
                        listState.animateScrollBy((item.offset - layout.viewportStartOffset).toFloat())
                    } else if (item.offset + item.size > layout.viewportEndOffset) {
                        listState.animateScrollBy((item.offset + item.size - layout.viewportEndOffset).toFloat())
                    }
                }
                LazyRow(modifier = Modifier.fillMaxWidth().then(drag.scrollModifier(listState)), state = listState) {
                    items(destinations, key = { it.id }) { item ->
                        Row(Modifier.width(itemWidth)) {
                            DestinationBarItem(item, selected, onSelect, drag.itemModifier(item), wrapLabel = true)
                        }
                    }
                }
            } else {
                destinations.forEach { item ->
                    key(item.id) { DestinationBarItem(item, selected, onSelect, drag.itemModifier(item)) }
                }
            }
        }
    }
}

@Composable
private fun RowScope.DestinationBarItem(
    item: NavDestination,
    selected: NavDestination,
    onSelect: (NavDestination) -> Unit,
    modifier: Modifier,
    wrapLabel: Boolean = false,
) {
    NavigationBarItem(
        modifier = modifier,
        selected = item.id == selected.id,
        onClick = { onSelect(item) },
        icon = { DestinationIcon(item) },
        label = {
            Text(
                item.label,
                color = MaterialTheme.colorScheme.onBackground,
                fontSize = if (wrapLabel) 11.sp else 10.sp,
                maxLines = if (wrapLabel) 2 else 1,
                textAlign = TextAlign.Center,
                overflow = TextOverflow.Ellipsis,
            )
        },
    )
}

@Composable
private fun Sidebar(
    destinations: List<NavDestination>,
    selected: NavDestination,
    collapsed: Boolean,
    canExpand: Boolean,
    onToggle: () -> Unit,
    onSelect: (NavDestination) -> Unit,
    onMove: (String, String) -> Unit,
) {
    val drag = rememberPinnedNavigationDrag(vertical = true, onMove = onMove)
    if (collapsed) {
        NavigationRail(
            windowInsets = WindowInsets(0, 0, 0, 0),
            header = { if (canExpand) MenuButton(stringResource(R.string.expand_menu), onToggle) },
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            val scrollState = rememberScrollState()
            Column(drag.scrollModifier(scrollState).verticalScroll(scrollState)) {
                destinations.forEach { item ->
                    key(item.id) {
                        NavigationRailItem(
                            modifier = drag.itemModifier(item),
                            selected = item.id == selected.id,
                            onClick = { onSelect(item) },
                            icon = { DestinationIcon(item) },
                        )
                    }
                }
            }
        }
    } else {
        Surface(
            modifier = Modifier.width(230.dp).fillMaxHeight(),
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            val scrollState = rememberScrollState()
            Column(
                drag.scrollModifier(scrollState).verticalScroll(scrollState).padding(horizontal = 12.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                MenuButton(stringResource(R.string.collapse_menu), onToggle)
                Text(
                    "DeX Advanced",
                    Modifier.padding(start = 10.dp, top = 12.dp, bottom = 23.dp),
                    style = MaterialTheme.typography.titleLarge,
                )
                destinations.forEach { item ->
                    key(item.id) {
                        NavigationDrawerItem(
                            modifier = drag.itemModifier(item),
                            label = { Text(item.label, color = MaterialTheme.colorScheme.onBackground) },
                            selected = item.id == selected.id,
                            onClick = { onSelect(item) },
                             icon = { DestinationIcon(item) },
                        )
                    }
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
private fun DestinationIcon(item: NavDestination) {
    Box(contentAlignment = Alignment.Center, modifier = Modifier.tourAnchor("nav:${item.id}")) {
        UpdateMarkedIcon(item.icon, item.label, item.updateAvailable)
    }
}

@Composable
internal fun UpdateMarkedIcon(@DrawableRes icon: Int, label: String?, available: Boolean, tint: Color = Color.Unspecified) {
    val state = if (available) stringResource(R.string.module_update_available) else null
    Box(Modifier.size(23.dp).semantics { if (state != null) stateDescription = state }) {
        if (tint == Color.Unspecified) Icon(painterResource(icon), label, Modifier.fillMaxSize())
        else Icon(painterResource(icon), label, Modifier.fillMaxSize(), tint = tint)
        if (available) Box(Modifier.align(Alignment.TopEnd).offset(x = 4.dp, y = (-3).dp)
            .size(6.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
    }
}

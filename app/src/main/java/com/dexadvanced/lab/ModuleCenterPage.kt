package com.dexadvanced.lab

import android.app.AlertDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dexadvanced.bridge.ModularFeature
import com.dexadvanced.shizuku.DiagnosticLog
import com.dexadvanced.sdk.CoreContract
import com.dexadvanced.shizuku.ShizukuStatus
import java.text.Normalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ModuleCenterPage(
    refreshNonce: Int,
    loadedFeatures: Map<String, ModularFeature>,
    pinnedIds: Set<String>,
    shizuku: ShizukuStatus,
    onShizuku: () -> Unit,
    onTogglePin: (String) -> Unit,
    onOpenFeature: (String) -> Unit,
    onOpenForegroundModule: (ModuleRegistry.Spec) -> Unit,
    onRefresh: () -> Unit,
    withInstallPermission: (() -> Unit) -> Unit,
    latest: LabUpdateInfo?,
    offers: ModuleOfferState,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    var query by rememberSaveable { mutableStateOf("") }
    val operation = ModulePackageChange.operation.collectAsStateWithLifecycle().value
    val busy = operation != null || ModuleInstaller.busy(context)
    val experimental = ExperimentalMode.enabled(context)
    val hasCatalog = CatalogPolicy.validBuildId(BuildConfig.LAB_BUILD_ID)
    var catalogRefresh by remember { mutableStateOf(0) }
    var catalogSnapshot by remember { mutableStateOf<ModuleCatalog.CatalogSnapshot?>(null) }
    var catalogError by remember { mutableStateOf(false) }
    var catalogLoading by remember { mutableStateOf(hasCatalog) }

    LaunchedEffect(catalogRefresh) {
        try {
            if (hasCatalog) {
                withContext(Dispatchers.IO) {
                    runCatching {
                        ModuleCatalog.fetchCurrentBuildCatalog(context, catalogRefresh > 0)
                    }.onFailure {
                        DiagnosticLog.record(context, "host", "catalog.current-build", it)
                    }
                }.onSuccess {
                    catalogSnapshot = it
                    catalogError = false
                }.onFailure {
                    catalogError = true
                }
            }
            if (catalogRefresh > 0) {
                withContext(Dispatchers.IO) { ModuleUpdates.check(context, force = true) }
            } else {
                // Entering Module Center is an explicit interest in updates; refresh the
                // verified catalog even if Settings was never opened.
                withContext(Dispatchers.IO) { runCatching { ModuleUpdates.check(context) } }
            }
        } finally {
            catalogLoading = false
        }
    }
    val installUpdate: (LabUpdateInfo, String) -> Unit = { info, id ->
        withInstallPermission {
            LabUpdateManager.installPairedFromCatalog(context, info, id)
            onRefresh()
        }
    }

    Page(stringResource(R.string.module_center_title), R.drawable.ic_menu) {
        if (shizuku != ShizukuStatus.READY) ShizukuPanel(shizuku, onShizuku)
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().tourAnchor("search"),
            label = { Text(stringResource(R.string.module_search)) },
            leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
            trailingIcon = if (query.isEmpty()) null else {
                { TextButton(onClick = { query = "" }) { Text(stringResource(R.string.module_clear_search)) } }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
        )

        if (!hasCatalog) {
            Text(stringResource(R.string.module_no_catalog), style = MaterialTheme.typography.bodySmall)
        } else if (catalogError || catalogLoading) {
            Text(
                stringResource(if (catalogLoading) R.string.module_catalog_loading else R.string.module_catalog_unavailable),
                style = MaterialTheme.typography.bodySmall,
            )
            if (catalogError) OutlinedButton(enabled = !catalogLoading, onClick = {
                catalogLoading = true
                catalogRefresh++
            }) {
                Text(stringResource(R.string.module_refresh_catalog))
            }
        }

        val installedIds = remember(refreshNonce) { ModuleRegistry.installedIds(context) }
        val newerBuild = latest?.takeIf { it.versionCode > BuildConfig.VERSION_CODE }
        val remote = newerBuild?.catalog
        val sdk = android.os.Build.VERSION.SDK_INT
        val current = catalogSnapshot
        val visibleSpecs = ModuleRegistry.visibleSpecs(context).filter { spec ->
            val installed = spec.id in installedIds
            val local = current?.modules?.get(spec.id)
            val stableEntry = offers.stableCatalog[spec.id]
            val devEntry = if (experimental) offers.devCatalog[spec.id] else null
            spec.id == operation?.moduleId ||
                installed ||
                (stableEntry != null && stableEntry.releaseState.visible(experimental, false)) ||
                (devEntry != null && devEntry.releaseState.visible(experimental, false)) ||
                ModuleRegistry.isVisibleInCatalog(
                    spec,
                    offers.installed[spec.id]?.releaseState()
                        ?: offers.installs[spec.id]?.releaseState
                        ?: local?.releaseState
                        ?: spec.releaseState(),
                    experimental,
                    installed,
                ) ||
                remote?.modules?.get(spec.id)?.releaseState?.visible(experimental, installed) == true
        }
        val remoteModules = remote?.modules?.values.orEmpty().filter { entry ->
            visibleSpecs.none { it.id == entry.id } && entry.id !in installedIds &&
                (entry.id == operation?.moduleId || entry.releaseState.visible(experimental, false))
        }
        val availableCategories = remember(visibleSpecs, remoteModules) {
            ModuleCategory.entries.filter { category ->
                category == ModuleCategory.ALL ||
                    visibleSpecs.any { ModuleCategory.of(it) == category } ||
                    remoteModules.any { ModuleCategory.fromCategoryKey(it.category, it.id) == category }
            }
        }
        var categoryName by rememberSaveable { mutableStateOf(ModuleCategory.ALL.name) }
        val activeCategory = availableCategories.firstOrNull { it.name == categoryName }
            ?: ModuleCategory.ALL

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            availableCategories.forEach { category ->
                FilterChip(
                    selected = category == activeCategory,
                    onClick = { categoryName = category.name },
                    label = { Text(stringResource(category.titleRes)) },
                )
            }
        }

        val stableLabel = stringResource(R.string.module_channel_stable)
        val devLabel = stringResource(R.string.module_channel_dev)
        val matchingSpecs = visibleSpecs.filter { spec ->
            (activeCategory == ModuleCategory.ALL || ModuleCategory.of(spec) == activeCategory) &&
                matchesModuleSearch(query, spec.title(context), spec.title, spec.id)
        }
        val sampleInstalled = matchingSpecs.firstOrNull { it.id in installedIds }?.id
        for (spec in matchingSpecs) {
            val installed = spec.id in installedIds
            val feature = loadedFeatures[spec.id]
            val requirements = spec.requirements()
            val compatible = requirements.compatibleWith(CoreContract.CURRENT, sdk)
            val missingDependencies = spec.missingDependencies(installedIds)
            val local = current?.modules?.get(spec.id)?.takeIf {
                ModuleRegistry.isPrincipal(spec.id) || it.releaseState.visible(experimental, installed)
            }
            val stableEntry = offers.stableCatalog[spec.id]
                ?: local?.takeIf { it.releaseState == ModuleReleaseState.STABLE }
            val devEntry = if (experimental) offers.devCatalog[spec.id] else null
            val stableInstallOffer = offers.stableInstalls[spec.id]
                ?: local?.takeIf {
                    !installed && it.releaseState == ModuleReleaseState.STABLE && current != null &&
                        it.installableOn(current, requirements, spec.resources, CoreContract.CURRENT, sdk)
                }
            val devInstallOffer = if (experimental && !installed) offers.devInstalls[spec.id] else null
            val canInstallStable = !installed && missingDependencies.isEmpty() && stableInstallOffer != null
            val canInstallDev = !installed && missingDependencies.isEmpty() && devInstallOffer != null
            val canInstall = canInstallStable || canInstallDev
            val next = remote?.modules?.get(spec.id)?.takeIf {
                ModuleRegistry.isPrincipal(spec.id) || it.releaseState.visible(experimental, installed)
            }
            val update = newerBuild?.takeIf {
                !installed && !canInstall && it.available && remote != null && next?.compatibleWith(remote, sdk) == true
            }
            val displayed = stableInstallOffer ?: devInstallOffer ?: if (installed || canInstall || next == null) local else next
            val revision = offers.installed[spec.id]
            val stableUpdateEntry = offers.stableUpdates[spec.id]
            val devUpdateEntry = if (experimental) offers.devUpdates[spec.id] else null
            val paired = next?.takeIf { entry ->
                revision != null && stableUpdateEntry == null && devUpdateEntry == null && newerBuild?.available == true &&
                    entry.releaseState.visible(experimental, false) && ModuleVersion.newer(entry.version, revision.version())
            }
            val updateVersion = offers.updates[spec.id] ?: paired?.version
            val installStatus = when {
                installed || canInstall -> null
                update != null -> R.string.module_requires_app_update
                (displayed?.minSdk ?: requirements.minSdk()) > sdk -> R.string.module_android_unsupported
                !compatible || next != null -> R.string.module_requires_app_update
                else -> null
            }
            val installStatusMessage = when {
                installStatus != null -> stringResource(installStatus)
                !installed && missingDependencies.isNotEmpty() ->
                    stringResource(R.string.z_module_missing_dependencies, missingDependencies.joinToString())
                else -> null
            }
            val channelNotes = buildList {
                if (stableEntry != null) {
                    add(ReleaseOfferNote(stableEntry.version, stableLabel, stableEntry.releaseNotes))
                }
                if (devEntry != null) {
                    val label = if (devEntry.releaseState == ModuleReleaseState.DEV) devLabel else devEntry.releaseState.name
                    add(ReleaseOfferNote(devEntry.version, label, devEntry.releaseNotes))
                }
                if (paired != null) {
                    val label = if (paired.releaseState == ModuleReleaseState.STABLE) stableLabel else paired.releaseState.name
                    add(ReleaseOfferNote(paired.version, label, paired.releaseNotes))
                }
            }
            ModuleCard(
                spec = spec,
                releaseState = revision?.releaseState() ?: displayed?.releaseState ?: spec.releaseState(),
                version = if (installed) revision?.version().orEmpty() else displayed?.version.orEmpty(),
                stableVersion = stableEntry?.version,
                devVersion = devEntry?.version,
                installed = installed,
                broken = installed && spec.entryClass != null && feature == null,
                pinned = spec.id in pinnedIds,
                canOpen = spec.activityClass != null || feature != null,
                canInstallStable = canInstallStable,
                stableInstallVersion = stableInstallOffer?.version,
                canInstallDev = canInstallDev,
                devInstallVersion = devInstallOffer?.version,
                installStatus = installStatusMessage,
                onInstallWithUpdate = update?.let { { installUpdate(it, spec.id) } },
                updateVersion = updateVersion,
                stableUpdateVersion = stableUpdateEntry?.version,
                devUpdateVersion = devUpdateEntry?.version,
                availableNotes = offers.updateNotes[spec.id] ?: paired?.releaseNotes ?:
                    displayed?.takeIf {
                        !installed && it.releaseState.visible(experimental, false) &&
                            (it == local || it == stableInstallOffer || it == devInstallOffer || newerBuild?.available == true)
                    }?.releaseNotes,
                channelNotes = channelNotes,
                experimental = experimental,
                onUpdateStable = stableUpdateEntry?.let { entry ->
                    {
                        withInstallPermission {
                            ModuleInstaller.updateSplit(context, spec, entry.version, false)
                            onRefresh()
                        }
                    }
                } ?: paired?.let { { installUpdate(checkNotNull(newerBuild), spec.id) } },
                onUpdateDev = devUpdateEntry?.let { entry ->
                    {
                        withInstallPermission {
                            ModuleInstaller.updateSplit(context, spec, entry.version, true)
                            onRefresh()
                        }
                    }
                },
                onInstallStable = stableInstallOffer?.let { entry ->
                    {
                        withInstallPermission {
                            ModuleInstaller.install(context, spec, entry.version, false)
                            onRefresh()
                        }
                    }
                },
                onInstallDev = devInstallOffer?.let { entry ->
                    {
                        withInstallPermission {
                            ModuleInstaller.install(context, spec, entry.version, true)
                            onRefresh()
                        }
                    }
                },
                tourSample = spec.id == sampleInstalled,
                busy = busy,
                operation = operation?.takeIf { it.moduleId == spec.id },
                onOpenFeature = onOpenFeature,
                onOpenForegroundModule = onOpenForegroundModule,
                onTogglePin = onTogglePin,
                onRefresh = onRefresh,
                withInstallPermission = withInstallPermission,
            )
        }
        if (newerBuild != null && remote != null) {
            for (entry in remoteModules) {
                if ((activeCategory != ModuleCategory.ALL && ModuleCategory.fromCategoryKey(entry.category, entry.id) != activeCategory) ||
                    !matchesModuleSearch(query, entry.localizedTitle(context), entry.title, entry.id)
                ) continue
                val title = releaseTitle(entry.localizedTitle(context), entry.releaseState)
                Panel("$title · ${stringResource(R.string.module_not_installed_badge)}", R.drawable.ic_menu) {
                    val desc = entry.localizedDescription(context)
                    if (desc.isNotBlank()) Text(desc, style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.module_version_label, entry.version), style = MaterialTheme.typography.labelMedium)
                    Text(stringResource(if (entry.minSdk > sdk) R.string.module_android_unsupported
                        else R.string.module_requires_app_update))
                    if (!newerBuild.available && entry.minSdk <= sdk) Text(newerBuild.message)
                    if (newerBuild.available && entry.releaseState.visible(experimental, false)) {
                        ReleaseHistoryButton(
                            scopeId = entry.id,
                            title = title,
                            experimental = experimental,
                            availableVersion = entry.version,
                            availableNotes = entry.releaseNotes,
                        )
                    }
                    Button(
                        enabled = !busy && newerBuild.available && entry.compatibleWith(remote, sdk),
                        onClick = { installUpdate(newerBuild, entry.id) },
                    ) {
                        OperationLabel(R.string.module_update_and_install, operation?.takeIf { it.moduleId == entry.id })
                    }
                    CancelPackageOperation(operation?.takeIf { it.moduleId == entry.id })
                }
            }
        }
    }
}

@Composable
internal fun OperationLabel(idleLabel: Int, operation: ModulePackageChange.Operation?) {
    val label = stringResource(if (operation?.stage == ModulePackageChange.Stage.WAITING) R.string.module_waiting_for_android
    else if (operation?.stage == ModulePackageChange.Stage.CANCELLING) R.string.module_cancelling
    else when (operation?.action) {
        ModulePackageChange.Action.INSTALL -> R.string.module_installing
        ModulePackageChange.Action.REMOVE -> R.string.module_removing
        ModulePackageChange.Action.UPDATE, ModulePackageChange.Action.SPLIT_UPDATE -> R.string.module_updating
        null -> idleLabel
    })
    val percent = operation?.percent
    Text(if (percent == null) label else stringResource(R.string.module_progress_percent, label, percent))
}

@Composable
internal fun OperationTextLabel(idleText: String, operation: ModulePackageChange.Operation?) {
    if (operation == null) {
        Text(idleText)
        return
    }
    OperationLabel(R.string.module_update, operation)
}

@Composable
private fun releaseTitle(title: String, state: ModuleReleaseState): String =
    if (state == ModuleReleaseState.STABLE) title else stringResource(R.string.module_release_label, title, state.name)

@Composable
internal fun CancelPackageOperation(operation: ModulePackageChange.Operation?) {
    if (operation == null || !operation.canCancel) return
    val context = LocalContext.current
    val label = when (operation.action) {
        ModulePackageChange.Action.INSTALL -> R.string.module_cancel_install
        ModulePackageChange.Action.UPDATE, ModulePackageChange.Action.SPLIT_UPDATE -> R.string.module_cancel_update
        ModulePackageChange.Action.REMOVE -> R.string.module_cancel_remove
    }
    OutlinedButton(onClick = { ModulePackageChange.cancel(context, operation.token) }) {
        Text(stringResource(label))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModuleCard(
    spec: ModuleRegistry.Spec,
    releaseState: ModuleReleaseState,
    version: String,
    stableVersion: String?,
    devVersion: String?,
    installed: Boolean,
    broken: Boolean,
    pinned: Boolean,
    canOpen: Boolean,
    canInstallStable: Boolean,
    stableInstallVersion: String?,
    canInstallDev: Boolean,
    devInstallVersion: String?,
    installStatus: String?,
    onInstallWithUpdate: (() -> Unit)?,
    updateVersion: String?,
    stableUpdateVersion: String?,
    devUpdateVersion: String?,
    availableNotes: ReleaseNotes?,
    channelNotes: List<ReleaseOfferNote>,
    experimental: Boolean,
    onUpdateStable: (() -> Unit)?,
    onUpdateDev: (() -> Unit)?,
    onInstallStable: (() -> Unit)?,
    onInstallDev: (() -> Unit)?,
    tourSample: Boolean,
    busy: Boolean,
    operation: ModulePackageChange.Operation?,
    onOpenFeature: (String) -> Unit,
    onOpenForegroundModule: (ModuleRegistry.Spec) -> Unit,
    onTogglePin: (String) -> Unit,
    onRefresh: () -> Unit,
    withInstallPermission: (() -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val badge = when {
        broken -> stringResource(R.string.module_broken_badge)
        !installed -> stringResource(R.string.module_not_installed_badge)
        else -> stringResource(R.string.module_installed_badge)
    }
    val pinSuffix = if (installed && pinned) {
        " · " + stringResource(R.string.module_pinned_badge)
    } else {
        ""
    }
    val specTitle = spec.title(context)
    val title = releaseTitle(specTitle, releaseState)
    val installedChannelLabel = if (releaseState == ModuleReleaseState.STABLE) {
        stringResource(R.string.module_channel_stable)
    } else {
        releaseState.name
    }
    val hasDualChannelChoices = experimental && (devVersion != null || devUpdateVersion != null || devInstallVersion != null)
    Panel("$title · $badge$pinSuffix", spec.iconRes(context), updateAvailable = updateVersion != null) {
        Text(spec.description(context), style = MaterialTheme.typography.bodySmall)
        if (installed && version.isNotBlank()) {
            if (experimental) {
                Text(
                    stringResource(R.string.module_installed_channel_label, version, installedChannelLabel),
                    style = MaterialTheme.typography.labelMedium,
                )
            } else {
                Text(stringResource(R.string.module_version_label, version), style = MaterialTheme.typography.labelMedium)
            }
        } else if (!experimental && version.isNotBlank()) {
            Text(stringResource(R.string.module_version_label, version), style = MaterialTheme.typography.labelMedium)
        }
        if (experimental) {
            if (stableVersion != null) {
                Text(stringResource(R.string.module_stable_version_label, stableVersion), style = MaterialTheme.typography.bodySmall)
            }
            if (devVersion != null) {
                Text(stringResource(R.string.module_dev_version_label, devVersion), style = MaterialTheme.typography.bodySmall)
            }
        } else if (updateVersion != null) {
            Text(stringResource(R.string.release_notes_available, updateVersion))
        }
        if (broken && InstallStatusReceiver.pendingOpen(context) == spec.id) {
            Text(stringResource(R.string.module_open_after_restart, specTitle))
        }
        if (installStatus != null) {
            Text(installStatus, style = MaterialTheme.typography.bodySmall)
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ReleaseHistoryButton(
                scopeId = spec.id,
                title = title,
                experimental = experimental,
                installedVersion = version.takeIf { installed && it.isNotBlank() },
                availableVersion = updateVersion ?: version.takeIf {
                    !installed && releaseState.visible(experimental, false) && it.isNotBlank()
                },
                availableNotes = availableNotes,
                extraOffers = if (experimental) channelNotes else emptyList(),
            )
            if (installed) {
                OutlinedButton(
                    enabled = !busy && canOpen,
                    onClick = {
                        if (spec.activityClass != null) onOpenForegroundModule(spec)
                        else onOpenFeature(spec.id)
                    },
                ) {
                    Text(stringResource(R.string.module_open))
                }
                OutlinedButton(
                    enabled = !busy,
                    modifier = if (tourSample) Modifier.tourAnchor("pin") else Modifier,
                    onClick = { onTogglePin(spec.id) },
                ) {
                    Text(stringResource(if (pinned) R.string.module_unpin else R.string.module_pin))
                }
                if (onUpdateStable != null) {
                    val updateOp = operation?.takeIf {
                        it.action == ModulePackageChange.Action.SPLIT_UPDATE || it.action == ModulePackageChange.Action.UPDATE
                    }
                    OutlinedButton(enabled = !busy, onClick = onUpdateStable) {
                        if (hasDualChannelChoices && stableUpdateVersion != null) {
                            OperationTextLabel(stringResource(R.string.module_update_stable, stableUpdateVersion), updateOp)
                        } else {
                            OperationLabel(R.string.module_update_action, updateOp)
                        }
                    }
                }
                if (experimental && onUpdateDev != null && devUpdateVersion != null) {
                    val updateOp = operation?.takeIf {
                        it.action == ModulePackageChange.Action.SPLIT_UPDATE || it.action == ModulePackageChange.Action.UPDATE
                    }
                    Button(enabled = !busy, onClick = onUpdateDev) {
                        OperationTextLabel(stringResource(R.string.module_update_dev, devUpdateVersion), updateOp)
                    }
                }
                OutlinedButton(
                    enabled = !busy,
                    modifier = if (tourSample) Modifier.tourAnchor("remove") else Modifier,
                    onClick = {
                        AlertDialog.Builder(context)
                            .setTitle(context.getString(R.string.module_confirm_remove_title, specTitle))
                            .setMessage(context.getString(R.string.module_confirm_remove_body))
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton(R.string.module_uninstall) { _, _ ->
                                withInstallPermission {
                                    ModuleInstaller.remove(context, spec)
                                    onRefresh()
                                }
                            }
                            .show()
                    },
                ) {
                    OperationLabel(R.string.module_uninstall, operation?.takeIf { it.action == ModulePackageChange.Action.REMOVE })
                }
            } else if (onInstallWithUpdate != null) {
                Button(enabled = !busy, onClick = onInstallWithUpdate) {
                    OperationLabel(R.string.module_update_and_install, operation)
                }
            } else if (hasDualChannelChoices) {
                if (canInstallStable && onInstallStable != null && stableInstallVersion != null) {
                    Button(enabled = !busy, onClick = onInstallStable) {
                        OperationTextLabel(stringResource(R.string.module_install_stable, stableInstallVersion), operation)
                    }
                }
                if (canInstallDev && onInstallDev != null && devInstallVersion != null) {
                    OutlinedButton(enabled = !busy, onClick = onInstallDev) {
                        OperationTextLabel(stringResource(R.string.module_install_dev, devInstallVersion), operation)
                    }
                }
            } else {
                Button(
                    enabled = !busy && canInstallStable,
                    onClick = {
                        onInstallStable?.invoke() ?: withInstallPermission {
                            ModuleInstaller.install(context, spec)
                            onRefresh()
                        }
                    },
                ) {
                    OperationLabel(R.string.module_install, operation)
                }
            }
        }
        CancelPackageOperation(operation)
    }
}

private val searchDiacritics = Regex("\\p{M}+")

private fun String.normalizedForSearch(): String =
    Normalizer.normalize(lowercase().trim(), Normalizer.Form.NFD)
        .replace(searchDiacritics, "")
        .replace('đ', 'd')

internal fun matchesModuleSearch(query: String, vararg names: String): Boolean {
    val term = query.normalizedForSearch()
    return term.isEmpty() || names.any { term in it.normalizedForSearch() }
}

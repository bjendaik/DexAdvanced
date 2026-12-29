package com.dexadvanced.lab

import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageInstaller
import android.os.Build
import com.dexadvanced.sdk.CoreContract
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

internal data class LabUpdateInfo(
    val available: Boolean,
    val buildId: String,
    val versionName: String,
    val versionCode: Int,
    val baseSize: Long,
    val baseSha256: String,
    val matchedSplits: List<String>,
    val missingSplits: List<String>,
    val message: String,
    val catalog: ModuleCatalog.CatalogSnapshot? = null,
    val releaseNotes: ReleaseNotes? = null,
    val isAcceptance: Boolean = false,
)

internal object LabUpdateManager {
    private val worker = Executors.newSingleThreadExecutor()

    /** Called from an IO dispatcher; permission checks for feature use are intentionally separate. */
    fun fetchLatest(context: Context, refresh: Boolean = false): LabUpdateInfo {
        val stable = fetchFromPointer(context, CatalogPolicy.LATEST_URL, "pointer", "catalog", isAcceptance = false, refresh = refresh)
        if (!ExperimentalMode.enabled(context)) {
            return stable
        }
        val acceptance = runCatching {
            fetchFromPointer(context, CatalogPolicy.ACCEPTANCE_URL, "acceptance_pointer", "acceptance_catalog", isAcceptance = true, refresh = refresh)
        }.getOrNull()
        return if (acceptance != null && acceptance.versionCode > stable.versionCode &&
            (acceptance.available || !stable.available)
        ) {
            acceptance
        } else {
            stable
        }
    }

    private fun fetchFromPointer(
        context: Context,
        pointerUrl: String,
        pointerKey: String,
        catalogKey: String,
        isAcceptance: Boolean,
        refresh: Boolean,
    ): LabUpdateInfo {
        val raw = String(ModuleCatalog.readMetadata(pointerUrl, refresh), StandardCharsets.UTF_8)
        val latest = JSONObject(raw)
        if (latest.optString("signingMode") != "persistent") {
            cache(context).edit().remove(pointerKey).remove(catalogKey).apply()
            return LabUpdateInfo(false, "", "", 0, 0, "", emptyList(), emptyList(),
                context.getString(R.string.update_channel_unavailable), isAcceptance = isAcceptance)
        }
        val buildId = latest.getString("buildId")
        require(CatalogPolicy.validBuildId(buildId)) { "Build ID không hợp lệ." }
        val catalogJson = JSONObject(String(
            ModuleCatalog.readMetadata(CatalogPolicy.location(buildId, "catalog.json"), refresh), StandardCharsets.UTF_8,
        ))
        val result = evaluate(context, latest, catalogJson, isAcceptance)
        val catalog = result.catalog
        if (catalog != null && catalog.hostSigningSha256 == ModuleCatalog.installedSigner(context)) {
            cache(context).edit().putString(pointerKey, raw).putString(catalogKey, catalogJson.toString()).apply()
            ReleaseNotesStore.archive(context, catalog, result.releaseNotes)
        } else {
            cache(context).edit().remove(pointerKey).remove(catalogKey).apply()
        }
        return result
    }

    fun cachedLatest(context: Context): LabUpdateInfo? {
        val cache = cache(context)
        val stable = run {
            val pointer = cache.getString("pointer", null)
            val catalog = cache.getString("catalog", null)
            if (pointer != null && catalog != null) {
                runCatching { evaluate(context, JSONObject(pointer), JSONObject(catalog), isAcceptance = false) }.getOrNull()
            } else null
        }
        if (!ExperimentalMode.enabled(context)) return stable
        val acceptance = run {
            val pointer = cache.getString("acceptance_pointer", null)
            val catalog = cache.getString("acceptance_catalog", null)
            if (pointer != null && catalog != null) {
                runCatching { evaluate(context, JSONObject(pointer), JSONObject(catalog), isAcceptance = true) }.getOrNull()
            } else null
        }
        return when {
            acceptance == null -> stable
            stable == null -> acceptance
            acceptance.versionCode > stable.versionCode && (acceptance.available || !stable.available) -> acceptance
            else -> stable
        }
    }

    private fun cache(context: Context) = context.getSharedPreferences("verified_update_catalog", Context.MODE_PRIVATE)

    private fun evaluate(context: Context, latest: JSONObject, catalogJson: JSONObject, isAcceptance: Boolean = false): LabUpdateInfo {
        val signer = ModuleCatalog.installedSigner(context)
        val buildId = latest.getString("buildId")
        require(CatalogPolicy.validBuildId(buildId) && latest.optString("signingMode") == "persistent")
        require(catalogJson.optString("signingMode") == "persistent")
        val catalog = ModuleCatalog.parseCatalog(catalogJson.toString())
        require(buildId == catalog.buildId && latest.optInt("hostVersionCode", catalog.hostVersionCode) == catalog.hostVersionCode) {
            "Danh mục cập nhật không khớp bản dựng."
        }
        val baseJson = catalogJson.getJSONObject("base")
        val baseSha = baseJson.getString("sha256")
        val baseSize = baseJson.getLong("size")
        val advertisedBase = latest.getJSONObject("base")
        require(catalog.hostSigningSha256 == latest.getString("hostSigningSha256") &&
            baseSha == advertisedBase.getString("sha256") && baseSize == advertisedBase.getLong("size"))
        require(CatalogPolicy.validDigest(baseSha) && baseSize in 1..CatalogPolicy.MAX_APK) {
            "Thông số base APK không hợp lệ."
        }
        val installed = ModuleRegistry.installedIds(context)
        val plan = planSplits(installed, catalog, null)
        val newer = catalog.hostVersionCode > BuildConfig.VERSION_CODE
        val signerMatches = signer == catalog.hostSigningSha256
        val coreCompatible = catalog.core.supports(CoreContract.CURRENT.apiVersion(), emptyMap())
        val blocked = blockedReplacement(context, installed, catalog)
        return LabUpdateInfo(
            available = newer && signerMatches && coreCompatible && blocked == null && plan.missing().isEmpty(),
            buildId = buildId,
            versionName = catalog.hostVersionName.ifEmpty { latest.optString("hostVersionName", "") },
            versionCode = catalog.hostVersionCode,
            baseSize = baseSize,
            baseSha256 = baseSha,
            matchedSplits = plan.included(),
            missingSplits = plan.missing(),
            message = when {
                !newer -> context.getString(R.string.update_current)
                !signerMatches -> context.getString(R.string.core_status_signer_mismatch)
                !coreCompatible -> context.getString(R.string.core_status_incompatible)
                blocked?.problem() == CatalogPolicy.ReplacementProblem.STABLE_TO_PREVIEW ->
                    context.getString(R.string.update_stable_protected)
                blocked?.problem() == CatalogPolicy.ReplacementProblem.DOWNGRADE ->
                    context.getString(R.string.update_module_downgrade)
                blocked != null -> context.getString(R.string.update_module_version_unknown)
                plan.missing().isNotEmpty() -> context.getString(R.string.core_status_missing_splits, plan.missing().joinToString())
                else -> context.getString(R.string.core_status_update_available, catalog.core.version(), catalog.hostVersionName)
            },
            catalog = catalog,
            releaseNotes = catalog.releaseNotes ?: ReleaseNotes.parse(latest.optJSONObject("releaseNotes"), catalog.hostVersionName),
            isAcceptance = isAcceptance,
        )
    }

    private fun blockedReplacement(context: Context, installed: Set<String>, catalog: ModuleCatalog.CatalogSnapshot) =
        CatalogPolicy.blockedReplacement(
            installed,
            { id -> ModuleRegistry.installedRevision(context, id) },
            { id -> catalog.modules[id]?.let { CatalogPolicy.ModuleRevision(it.version, it.releaseState) } },
            ExperimentalMode.enabled(context),
        )

    fun moduleUpdates(
        context: Context,
        index: ModuleCatalog.UpdateIndex?,
        installed: Map<String, CatalogPolicy.ModuleRevision>,
    ): Map<String, String> {
        if (index == null) return emptyMap()
        return installed.mapNotNull { (id, revision) ->
            val spec = ModuleRegistry.find(context, id) ?: return@mapNotNull null
            ModuleCatalog.independentEntry(context, index, spec, revision)?.let { id to it.version }
        }.toMap()
    }

    private fun planSplits(installed: Set<String>, catalog: ModuleCatalog.CatalogSnapshot, requested: String?) =
        CatalogPolicy.preserveSplits(installed, requested) { id ->
            catalog.modules[id]?.compatibleWith(catalog, Build.VERSION.SDK_INT) == true
        }

    fun installPairedFromCatalog(
        context: Context,
        info: LabUpdateInfo,
        requestedModule: String? = null,
    ) {
        val c = context.applicationContext
        val offeredCatalog = info.catalog
        if (!info.available || offeredCatalog == null || ModuleInstaller.busy(c)) return
        val title = requestedModule?.let { offeredCatalog.modules[it]?.title } ?: c.getString(R.string.app_name)
        if (!ModulePackageChange.begin(ModulePackageChange.Action.UPDATE, requestedModule, title)) return
        worker.execute {
            val stagedFiles = mutableListOf<File>()
            val pi = c.getPackageManager().getPackageInstaller()
            var sessionId = -1
            var committed = false
            var failure: Throwable? = null
            try {
                ModulePackageChange.ensureRunning()
                check(c.packageManager.canRequestPackageInstalls())
                if (info.isAcceptance) {
                    check(ExperimentalMode.enabled(c)) { "Developer mode is disabled" }
                }
                val fresh = if (info.isAcceptance) {
                    fetchFromPointer(c, CatalogPolicy.ACCEPTANCE_URL, "acceptance_pointer", "acceptance_catalog", isAcceptance = true, refresh = true)
                } else {
                    fetchFromPointer(c, CatalogPolicy.LATEST_URL, "pointer", "catalog", isAcceptance = false, refresh = true)
                }
                check(fresh.available && fresh.buildId == info.buildId && fresh.versionCode == info.versionCode &&
                    fresh.baseSha256 == info.baseSha256) { fresh.message }
                val catalog = checkNotNull(fresh.catalog)
                val installed = ModuleRegistry.installedIds(c)
                fun checkReplacement() {
                    check(ModuleRegistry.installedIds(c) == installed) { "Installed split list changed during update" }
                    val blocked = blockedReplacement(c, installed, catalog)
                    check(blocked == null) { "Installed split ${blocked?.id()}: ${blocked?.problem()}" }
                    if (requestedModule != null) {
                        val target = checkNotNull(catalog.modules[requestedModule])
                        check(ModuleRegistry.isPrincipal(requestedModule) || target.releaseState.visible(
                            ExperimentalMode.enabled(c), requestedModule in installed))
                    }
                }
                checkReplacement()
                val plan = planSplits(installed, catalog, requestedModule)
                require(plan.missing().isEmpty()) {
                    c.getString(R.string.core_status_missing_splits, plan.missing().joinToString())
                }
                val totalBytes = info.baseSize + plan.included().sumOf { catalog.modules.getValue(it).size }
                var completedBytes = 0L
                fun downloadApk(filename: String, size: Long, hash: String, file: File) {
                    ModuleCatalog.downloadAndVerify(
                        CatalogPolicy.location(info.buildId, filename), size, hash, file,
                    ) { percent ->
                        val bytes = completedBytes + size * percent / 100
                        ModulePackageChange.downloadProgress((100 * bytes / totalBytes).toInt())
                    }
                    completedBytes += size
                }
                val baseFile = File.createTempFile("lab-base-", ".apk", c.cacheDir).also { stagedFiles += it }
                downloadApk("DexAdvanced-base.apk", info.baseSize, info.baseSha256, baseFile)
                ApkIdentity.requireBaseApk(baseFile, info.versionCode)
                require(ModuleCatalog.verifiedBaseVersion(c, baseFile) == info.versionCode) {
                    "Mã phiên bản APK Base không khớp danh mục."
                }

                val splitFiles = LinkedHashMap<String, File>()
                for (splitId in plan.included()) {
                    val entry = catalog.modules[splitId]
                        ?: error("Thiếu metadata split $splitId")
                    val splitFile = File.createTempFile("lab-$splitId-", ".apk", c.cacheDir).also { stagedFiles += it }
                    downloadApk(entry.filename, entry.size, entry.sha256, splitFile)
                    ApkIdentity.requireSplit(splitFile, splitId, info.versionCode)
                    splitFiles[splitId] = splitFile
                }

                ModulePackageChange.ensureRunning()
                checkReplacement()
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(c.packageName)
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                sessionId = pi.createSession(params)
                pi.openSession(sessionId).use { session ->
                    writeApkToSession(session, "base.apk", baseFile)
                    for ((splitId, file) in splitFiles) {
                        writeApkToSession(session, "$splitId.apk", file)
                    }
                    val callback = ModulePackageChange.callback(c, InstallStatusReceiver.ACTION, installed)
                    val status = PendingIntent.getBroadcast(
                        c,
                        sessionId,
                        callback,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                    )
                    ModulePackageChange.startCommit()
                    ModulePackageChange.prepare(c)
                    checkReplacement()
                    ModulePackageChange.submitting(c, sessionId)
                    session.commit(status.getIntentSender())
                    committed = true
                }
            } catch (error: Exception) {
                failure = error
            } finally {
                if (sessionId != -1 && !committed) {
                    runCatching { pi.abandonSession(sessionId) }
                }
                stagedFiles.forEach { runCatching { it.delete() } }
                if (!committed) {
                    failure?.let { ModulePackageChange.fail(c, it) }
                    if (sessionId != -1) ModulePackageChange.finished(c, sessionId)
                    ModulePackageChange.end()
                }
                InstallStatusReceiver.refresh()
            }
        }
    }

    private fun writeApkToSession(session: PackageInstaller.Session, name: String, file: File) {
        FileInputStream(file).use { input ->
            session.openWrite(name, 0, file.length()).use { output ->
                ModuleInstaller.copy(input, output)
                session.fsync(output)
            }
        }
    }
}

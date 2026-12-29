package com.dexadvanced.acceptancebridge

import org.json.JSONArray
import org.json.JSONObject

internal data class AcceptanceSplitPlan(
    val id: String,
    val title: String,
    val filename: String,
    val installedVersion: String?,
    val targetVersion: String,
    val releaseState: String,
    val size: Long,
    val sha256: String,
)

internal data class AcceptanceReleaseNotes(
    val releaseDate: String,
    val featuresEn: List<String>,
    val fixesEn: List<String>,
    val improvementsEn: List<String>,
    val featuresVi: List<String>,
    val fixesVi: List<String>,
    val improvementsVi: List<String>,
)

internal data class AcceptanceEvaluation(
    val available: Boolean,
    val buildId: String,
    val targetVersionName: String,
    val targetVersionCode: Int,
    val targetCoreVersion: String,
    val targetCoreApi: Int,
    val baseFilename: String,
    val baseSize: Long,
    val baseSha256: String,
    val matchedSplits: List<AcceptanceSplitPlan>,
    val missingSplits: List<String>,
    val downgradedSplits: List<String>,
    val totalDownloadBytes: Long,
    val releaseNotes: AcceptanceReleaseNotes?,
    val blockReasonEn: String?,
    val blockReasonVi: String?,
)

internal object AcceptanceBridgeLogic {
    const val MODULE_ID = "acceptancebridge"
    const val HOST_PACKAGE = "com.dexadvanced.app"
    const val BASE_RAW_URL = "https://raw.githubusercontent.com/bjendaik/DexAdvanced/ota-catalog"
    const val ACCEPTANCE_URL = "$BASE_RAW_URL/acceptance.json"
    const val MAX_METADATA_BYTES = 512 * 1024
    const val MAX_APK_BYTES = 128L * 1024L * 1024L

    private val BUILD_ID_REGEX = Regex("^[a-f0-9]{40}-[0-9]{1,20}-[0-9]{1,10}(-upgrade)?$")
    private val SHA256_REGEX = Regex("^[a-f0-9]{64}$")
    private val SEMVER_REGEX = Regex("^([0-9]+)\\.([0-9]+)\\.([0-9]+)(?:-([0-9A-Za-z.-]+))?(?:\\+[0-9A-Za-z.-]+)?$")

    fun catalogUrl(buildId: String): String = "$BASE_RAW_URL/catalog/$buildId/catalog.json"

    fun apkUrl(buildId: String, filename: String): String = "$BASE_RAW_URL/catalog/$buildId/$filename"

    fun validBuildId(value: String?): Boolean = value != null && BUILD_ID_REGEX.matches(value)

    fun validDigest(value: String?): Boolean = value != null && SHA256_REGEX.matches(value)

    /**
     * Extracts user-installed feature split IDs, automatically excluding this one-time bridge
     * split and Android config splits so the upgrade cleanly drops the bridge on Base 0.4.37+.
     */
    fun filterPreservedFeatureSplits(rawSplitNames: Array<String>?): List<String> {
        if (rawSplitNames == null) return emptyList()
        return rawSplitNames.asSequence()
            .map { it.trim() }
            .filter { name ->
                name.isNotEmpty() &&
                    name != MODULE_ID &&
                    !name.startsWith("config.") &&
                    !name.contains(".config.")
            }
            .distinct()
            .sorted()
            .toList()
    }

    /**
     * Semantic version comparison aligned with ModuleVersion.java:
     * returns positive if a > b, 0 if equal, negative if a < b, null if invalid.
     */
    fun compareVersions(a: String?, b: String?): Int? {
        val pa = parseSemver(a) ?: return null
        val pb = parseSemver(b) ?: return null
        if (pa.major != pb.major) return pa.major.compareTo(pb.major)
        if (pa.minor != pb.minor) return pa.minor.compareTo(pb.minor)
        if (pa.patch != pb.patch) return pa.patch.compareTo(pb.patch)
        if (pa.pre == null && pb.pre == null) return 0
        if (pa.pre == null) return 1
        if (pb.pre == null) return -1
        val max = maxOf(pa.pre.size, pb.pre.size)
        for (i in 0 until max) {
            if (i >= pa.pre.size) return -1
            if (i >= pb.pre.size) return 1
            val left = pa.pre[i]
            val right = pb.pre[i]
            val leftNum = left.toLongOrNull()
            val rightNum = right.toLongOrNull()
            val cmp = when {
                leftNum != null && rightNum != null -> leftNum.compareTo(rightNum)
                leftNum != null -> -1
                rightNum != null -> 1
                else -> left.compareTo(right)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }

    private data class Semver(val major: Int, val minor: Int, val patch: Int, val pre: List<String>?)

    private fun parseSemver(raw: String?): Semver? {
        if (raw.isNullOrBlank()) return null
        val m = SEMVER_REGEX.matchEntire(raw.trim()) ?: return null
        val major = m.groupValues[1].toIntOrNull() ?: return null
        val minor = m.groupValues[2].toIntOrNull() ?: return null
        val patch = m.groupValues[3].toIntOrNull() ?: return null
        val preRaw = m.groupValues[4].takeIf { it.isNotEmpty() }
        val pre = preRaw?.split('.')
        if (pre != null && pre.any { it.isEmpty() }) return null
        return Semver(major, minor, patch, pre)
    }

    fun evaluateAcceptanceCandidate(
        pointerJson: JSONObject,
        catalogJson: JSONObject,
        currentVersionCode: Int,
        currentCoreApi: Int,
        installedSignerSha256: String,
        deviceSdk: Int,
        installedFeatureSplits: List<String>,
        installedSplitVersions: Map<String, String>,
    ): AcceptanceEvaluation {
        val buildId = pointerJson.optString("buildId")
        val signingMode = pointerJson.optString("signingMode")
        val catalogSigningMode = catalogJson.optString("signingMode")
        val catalogBuildId = catalogJson.optString("buildId")
        val hostId = catalogJson.optString("hostId")
        val targetVersionCode = catalogJson.optInt("hostVersionCode", 0)
        val targetVersionName = catalogJson.optString("hostVersionName")
            .ifBlank { pointerJson.optString("hostVersionName") }
        val catalogSigner = catalogJson.optString("hostSigningSha256")
        val pointerSigner = pointerJson.optString("hostSigningSha256")

        val baseObj = catalogJson.optJSONObject("base")
        val pointerBaseObj = pointerJson.optJSONObject("base")
        val baseFilename = baseObj?.optString("filename")?.ifBlank { "DexAdvanced-base.apk" } ?: "DexAdvanced-base.apk"
        val baseSha = baseObj?.optString("sha256").orEmpty()
        val baseSize = baseObj?.optLong("size", 0L) ?: 0L
        val pointerBaseSha = pointerBaseObj?.optString("sha256").orEmpty()
        val pointerBaseSize = pointerBaseObj?.optLong("size", 0L) ?: 0L

        val coreObj = catalogJson.optJSONObject("core")
        val targetCoreVersion = coreObj?.optString("coreVersion").orEmpty()
        val targetCoreApi = coreObj?.optInt("coreApiVersion", 0) ?: 0
        val coreCapsObj = coreObj?.optJSONObject("capabilities")

        val notes = parseReleaseNotes(catalogJson.optJSONObject("releaseNotes"))
            ?: parseReleaseNotes(pointerJson.optJSONObject("releaseNotes"))

        fun blocked(en: String, vi: String, matched: List<AcceptanceSplitPlan> = emptyList(),
                    missing: List<String> = emptyList(), downgraded: List<String> = emptyList()) =
            AcceptanceEvaluation(
                available = false,
                buildId = buildId,
                targetVersionName = targetVersionName,
                targetVersionCode = targetVersionCode,
                targetCoreVersion = targetCoreVersion,
                targetCoreApi = targetCoreApi,
                baseFilename = baseFilename,
                baseSize = baseSize,
                baseSha256 = baseSha,
                matchedSplits = matched,
                missingSplits = missing,
                downgradedSplits = downgraded,
                totalDownloadBytes = baseSize + matched.sumOf { it.size },
                releaseNotes = notes,
                blockReasonEn = en,
                blockReasonVi = vi,
            )

        if (signingMode != "persistent" || catalogSigningMode != "persistent") {
            return blocked(
                "No official persistent-signed Acceptance build is available.",
                "Chưa có bản Base Acceptance được ký bằng khóa phát hành chính thức.",
            )
        }
        if (!validBuildId(buildId) || buildId != catalogBuildId || hostId != HOST_PACKAGE) {
            return blocked(
                "Acceptance catalog build identity is invalid or mismatched.",
                "Thông tin Build ID hoặc gói ứng dụng trong catalog Acceptance không khớp.",
            )
        }
        if (!validDigest(catalogSigner) || catalogSigner != pointerSigner || catalogSigner != installedSignerSha256) {
            return blocked(
                "Acceptance build signing certificate does not match the installed app.",
                "Chữ ký của bản Base Acceptance không khớp với bản DeX Advanced đang cài.",
            )
        }
        if (!validDigest(baseSha) || baseSha != pointerBaseSha || baseSize !in 1..MAX_APK_BYTES || baseSize != pointerBaseSize) {
            return blocked(
                "Base APK digest or size in Acceptance catalog is invalid.",
                "SHA-256 hoặc dung lượng APK Base trong catalog Acceptance không hợp lệ.",
            )
        }
        if (targetVersionCode <= currentVersionCode) {
            return blocked(
                "Installed Base ($currentVersionCode) is already up to date with Acceptance ($targetVersionCode).",
                "Base đang cài ($currentVersionCode) đã bằng hoặc mới hơn bản Acceptance ($targetVersionCode).",
            )
        }
        if (targetCoreApi < currentCoreApi) {
            return blocked(
                "Acceptance Core API ($targetCoreApi) is incompatible with installed Core API ($currentCoreApi).",
                "Core API của bản Acceptance ($targetCoreApi) không tương thích với Core API hiện tại ($currentCoreApi).",
            )
        }

        val catalogModules = LinkedHashMap<String, JSONObject>()
        val modulesArray = catalogJson.optJSONArray("modules") ?: JSONArray()
        for (i in 0 until modulesArray.length()) {
            val item = modulesArray.optJSONObject(i) ?: continue
            val id = item.optString("id")
            if (id.isNotBlank()) catalogModules[id] = item
        }

        val matched = ArrayList<AcceptanceSplitPlan>()
        val missing = ArrayList<String>()
        val downgraded = ArrayList<String>()

        for (splitId in installedFeatureSplits) {
            val entry = catalogModules[splitId]
            if (entry == null) {
                missing.add(splitId)
                continue
            }
            val minSdk = entry.optInt("minSdk", 31)
            val minCoreApi = entry.optInt("minCoreApiVersion", 1)
            val sha = entry.optString("sha256")
            val size = entry.optLong("size", 0L)
            val filename = entry.optString("filename")
            val targetVer = entry.optString("version")
            val releaseState = entry.optString("releaseState", "stable")
            val reqCaps = entry.optJSONObject("requiredCapabilities")
            val capsOk = capabilitiesSatisfied(reqCaps, coreCapsObj)
            if (minSdk > deviceSdk || minCoreApi > targetCoreApi || !capsOk ||
                !validDigest(sha) || size !in 1..MAX_APK_BYTES || filename.isBlank()
            ) {
                missing.add(splitId)
                continue
            }
            val installedVer = installedSplitVersions[splitId]
            if (installedVer == null) {
                downgraded.add("$splitId (unknown installed version)")
                continue
            }
            val cmp = compareVersions(targetVer, installedVer)
            if (cmp == null || cmp < 0) {
                downgraded.add("$splitId ($installedVer -> $targetVer)")
                continue
            }
            matched.add(
                AcceptanceSplitPlan(
                    id = splitId,
                    title = entry.optString("title").ifBlank { splitId },
                    filename = filename,
                    installedVersion = installedVer,
                    targetVersion = targetVer,
                    releaseState = releaseState,
                    size = size,
                    sha256 = sha,
                ),
            )
        }

        if (missing.isNotEmpty()) {
            val list = missing.joinToString()
            return blocked(
                "Acceptance catalog is missing compatible splits for installed modules: $list.",
                "Catalog Acceptance thiếu split tương thích cho các module đang cài: $list.",
                matched = matched,
                missing = missing,
                downgraded = downgraded,
            )
        }
        if (downgraded.isNotEmpty()) {
            val list = downgraded.joinToString()
            return blocked(
                "Blocked to prevent module downgrade: $list.",
                "Đã chặn cập nhật để tránh hạ cấp module đang cài: $list.",
                matched = matched,
                missing = missing,
                downgraded = downgraded,
            )
        }

        return AcceptanceEvaluation(
            available = true,
            buildId = buildId,
            targetVersionName = targetVersionName,
            targetVersionCode = targetVersionCode,
            targetCoreVersion = targetCoreVersion,
            targetCoreApi = targetCoreApi,
            baseFilename = baseFilename,
            baseSize = baseSize,
            baseSha256 = baseSha,
            matchedSplits = matched,
            missingSplits = emptyList(),
            downgradedSplits = emptyList(),
            totalDownloadBytes = baseSize + matched.sumOf { it.size },
            releaseNotes = notes,
            blockReasonEn = null,
            blockReasonVi = null,
        )
    }

    private fun capabilitiesSatisfied(required: JSONObject?, available: JSONObject?): Boolean {
        if (required == null || required.length() == 0) return true
        if (available == null) return false
        val keys = required.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val reqVer = required.optInt(key, -1)
            val availObj = available.optJSONObject(key) ?: return false
            val availVer = availObj.optInt("version", -1)
            if (reqVer <= 0 || availVer < reqVer) return false
        }
        return true
    }

    private fun parseReleaseNotes(obj: JSONObject?): AcceptanceReleaseNotes? {
        if (obj == null) return null
        val translations = obj.optJSONObject("translations") ?: return null
        val en = translations.optJSONObject("en")
        val vi = translations.optJSONObject("vi")
        fun list(src: JSONObject?, key: String): List<String> {
            val arr = src?.optJSONArray(key) ?: return emptyList()
            return List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }
        }
        return AcceptanceReleaseNotes(
            releaseDate = obj.optString("releaseDate"),
            featuresEn = list(en, "features"),
            fixesEn = list(en, "fixes"),
            improvementsEn = list(en, "improvements"),
            featuresVi = list(vi, "features"),
            fixesVi = list(vi, "fixes"),
            improvementsVi = list(vi, "improvements"),
        )
    }
}

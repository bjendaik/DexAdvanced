package com.chargingdisplay.test

import android.annotation.SuppressLint
import android.content.Context
import com.chargingdisplay.display.Evidence
import com.chargingdisplay.display.failure
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus

object ShizukuChecks {
    private val lock = Mutex()
    private val _state = MutableStateFlow("Chưa kiểm tra")
    val state = _state.asStateFlow()
    private var installedListeners = false
    private var oneUi: String? = null

    fun initialize() {
        if (installedListeners) return
        installedListeners = true
        ShizukuAccess.observe(::updateStatus)
        status()
    }

    fun status(): Int? {
        val current = ShizukuAccess.status()
        updateStatus(current)
        return 2000.takeIf { current == ShizukuStatus.READY }
    }

    private fun updateStatus(status: ShizukuStatus) {
        val evidence = when (status) {
            ShizukuStatus.READY -> Evidence.API_OK
            ShizukuStatus.PERMISSION_NEEDED -> Evidence.DENIED
            ShizukuStatus.UNSUPPORTED_VERSION, ShizukuStatus.UNSUPPORTED_UID -> Evidence.UNSUPPORTED
            else -> Evidence.UNVERIFIED
        }
        report(evidence, status.label)
    }

    suspend fun inspect(context: Context, full: Boolean) {
        lock.withLock {
            if (full) withContext(Dispatchers.IO) { inspectSystemUiResources(context) }
            val serverUid = status()
            if (serverUid != 2000) {
                if (serverUid != null) {
                    TestState.record("Shizuku", Evidence.UNSUPPORTED, "Phép thử chỉ dùng ADB shell UID 2000. Máy chủ hiện có UID $serverUid.")
                }
                if (full) nativeLimits()
                logOneUi()
                return@withLock
            }

            try {
                useShizukuService(context, ChargingProbeService::class.java, "read_only_probe") { binder ->
                    val service = IChargingProbe.Stub.asInterface(binder)
                    val uid = withContext(Dispatchers.IO) { service.processUid() }
                    TestState.record("Shizuku · UserService", Evidence.API_OK, "Process.myUid() = $uid")
                    if (uid != 2000) {
                        TestState.record("C · Shizuku", Evidence.UNSUPPORTED, "UserService phải chạy bằng ADB shell UID 2000.")
                        return@useShizukuService
                    }
                    val probes = if (full) Probe.entries else listOf(Probe.ONE_UI)
                    for (probe in probes) {
                        try {
                            val result = JSONObject(withContext(Dispatchers.IO) { service.runReadOnly(probe.id) })
                            val code = result.getInt("code")
                            val output = result.getString("value")
                            val evidence = when {
                                result.getBoolean("denied") -> Evidence.DENIED
                                code == 0 -> Evidence.API_OK
                                else -> Evidence.ERROR
                            }
                            TestState.record("Shizuku · ${probe.description}", evidence,
                                "exit=$code · ${output.ifBlank { "không có dữ liệu" }}")
                            if (probe == Probe.ONE_UI && code == 0) oneUi = output.ifBlank { null }
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            TestState.failure("Shizuku", probe.description, error)
                        }
                    }
                }
            } catch (error: TimeoutCancellationException) {
                TestState.failure("Shizuku", "Chờ UserService", error)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                TestState.failure("Shizuku", "Kết nối UserService", error)
            } finally {
                logOneUi()
                if (full) nativeLimits()
            }
        }
    }

    fun logOneUi() {
        val raw = oneUi.orEmpty()
        val code = raw.toIntOrNull()
        val detail = if (code != null && code in 10_000..999_999) {
            "Có thể là ${code / 10_000}.${code / 100 % 100}.${code % 100} · ro.build.version.oneui=$raw"
        } else {
            raw.ifBlank { "Chưa đọc được phiên bản One UI. Phép đọc thuộc tính dùng Shizuku qua ADB." }
        }
        TestState.record("One UI", if (raw.isBlank()) Evidence.UNVERIFIED else Evidence.INFO, detail)
    }

    @SuppressLint("DiscouragedApi") // Names belong to the installed SystemUI package, not this application's R class.
    private fun inspectSystemUiResources(context: Context) {
        try {
            val packageName = "com.android.systemui"
            val resources = context.packageManager.getResourcesForApplication(packageName)
            val candidates = mapOf(
                "id" to listOf("wireless_charging_view", "wireless_charging_percentage", "charging_animation", "charging_ripple"),
                "layout" to listOf("wireless_charging_layout", "charging_animation"),
                "anim" to listOf("charging_animation"),
            )
            val matches = candidates.flatMap { (type, names) ->
                names.filter { resources.getIdentifier(it, type, packageName) != 0 }.map { "$type/$it" }
            }
            TestState.record("C · Resource SystemUI", Evidence.API_OK,
                if (matches.isEmpty()) "Không khớp tên ứng viên trên gói hiện tại. Đây là tập tên dò tìm có giới hạn."
                else "Resource đọc được · ${matches.joinToString()} · chưa xác định mối liên hệ với vòng tròn Samsung.")
            @Suppress("DEPRECATION")
            val app = context.packageManager.getApplicationInfo(packageName, 0)
            val relatedFiles = ZipFile(app.sourceDir).use { apk ->
                apk.entries().asSequence().map { it.name }
                    .filter { it.startsWith("res/") && RESOURCE_WORDS.containsMatchIn(it.substringAfterLast('/')) }
                    .take(28).toList()
            }
            TestState.record("C · Tên tệp resource SystemUI", Evidence.API_OK,
                relatedFiles.joinToString().ifBlank { "APK gốc không công khai tên tệp res/ có từ khóa phù hợp." })
        } catch (error: Exception) {
            TestState.failure("C · Resource SystemUI", "PackageManager.getResourcesForApplication", error)
        }
    }

    private fun nativeLimits() {
        TestState.record("C · Vòng tròn và dòng sạc gốc", Evidence.UNSUPPORTED,
            "Chưa tìm thấy API ghi công khai cho SystemUI Samsung. ADB shell chỉ đọc dữ liệu khảo sát.")
    }

    private fun report(evidence: Evidence, detail: String) {
        if (_state.value == detail) return
        _state.value = detail
        TestState.record("Shizuku", evidence, detail)
    }

    private val RESOURCE_WORDS = Regex("charg|battery|keyguard|doze", RegexOption.IGNORE_CASE)
}

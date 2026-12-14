package com.dexadvanced.shizuku

import android.app.Activity
import android.content.Context
import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.function.Consumer
import rikka.shizuku.Shizuku

enum class ShizukuStatus(val label: String, val labelRes: Int) {
    DISCONNECTED("Chưa kết nối Shizuku", R.string.shizuku_disconnected),
    UNSUPPORTED_VERSION("Cần Shizuku 13 trở lên", R.string.shizuku_version),
    PERMISSION_NEEDED("Chưa được cấp quyền Shizuku", R.string.shizuku_access_needed),
    UNSUPPORTED_UID("Shizuku cần chạy bằng ADB shell (UID 2000)", R.string.shizuku_shell_required),
    READY("Đã cấp quyền Shizuku · ADB shell", R.string.shizuku_ready),
    UNAVAILABLE("Không xác định được trạng thái Shizuku", R.string.shizuku_unavailable);

    fun getLabel(context: Context): String = context.getString(labelRes)
}

enum class ShizukuRequest {
    REQUESTED, ALREADY_REQUESTED, OPENED_MANAGER, MANAGER_MISSING, FAILED
}

object ShizukuAccess {
    private val main = Handler(Looper.getMainLooper())
    private val observers = mutableSetOf<(ShizukuStatus) -> Unit>()
    private var permissionPending = false

    init {
        Shizuku.addBinderReceivedListener {
            main.post { publish() }
        }
        Shizuku.addBinderDeadListener {
            main.post {
                permissionPending = false
                publish()
            }
        }
        Shizuku.addRequestPermissionResultListener { request, result ->
            if (request == REQUEST_CODE) {
                main.post {
                    permissionPending = false
                    val message = if (result == PackageManager.PERMISSION_GRANTED) {
                        "Đã cấp quyền Shizuku"
                    } else {
                        "Quyền Shizuku chưa được cấp"
                    }
                    Log.i("DeXAdvanced", message)
                    publish()
                }
            }
        }
    }

    fun status(): ShizukuStatus = runCatching {
        when {
            !Shizuku.pingBinder() -> ShizukuStatus.DISCONNECTED
            Shizuku.getVersion() < 13 -> ShizukuStatus.UNSUPPORTED_VERSION
            Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> ShizukuStatus.PERMISSION_NEEDED
            Shizuku.getUid() != 2000 -> ShizukuStatus.UNSUPPORTED_UID
            else -> ShizukuStatus.READY
        }
    }.getOrDefault(ShizukuStatus.UNAVAILABLE)

    fun observe(listener: (ShizukuStatus) -> Unit): AutoCloseable {
        observers.add(listener)
        return AutoCloseable { observers.remove(listener) }
    }

    fun requestPermission(activity: Activity): ShizukuRequest {
        val current = status()
        return runCatching {
            when {
                permissionPending -> ShizukuRequest.ALREADY_REQUESTED
                current == ShizukuStatus.PERMISSION_NEEDED && !Shizuku.shouldShowRequestPermissionRationale() -> {
                    Shizuku.requestPermission(REQUEST_CODE)
                    permissionPending = true
                    ShizukuRequest.REQUESTED
                }
                else -> openManager(activity)
            }
        }.getOrElse {
            DiagnosticLog.report(activity, "core", "shizuku.request-permission", it)
            ShizukuRequest.FAILED
        }
    }

    fun openManager(activity: Activity): ShizukuRequest = runCatching {
        val launch = activity.packageManager.getLaunchIntentForPackage(MANAGER)
        if (launch == null) ShizukuRequest.MANAGER_MISSING
        else {
            activity.startActivity(launch)
            ShizukuRequest.OPENED_MANAGER
        }
    }.getOrElse {
        DiagnosticLog.report(activity, "core", "shizuku.open-manager", it)
        ShizukuRequest.FAILED
    }

    fun observeStatus(listener: Consumer<ShizukuStatus>): AutoCloseable = observe(listener::accept)

    fun binder(): IBinder? = Shizuku.getBinder()

    @JvmOverloads
    fun service(
        component: ComponentName,
        processSuffix: String,
        version: Int,
        daemon: Boolean = false
    ): Shizuku.UserServiceArgs =
        Shizuku.UserServiceArgs(component).processNameSuffix(processSuffix).daemon(daemon).version(version)

    fun bind(service: Shizuku.UserServiceArgs, connection: ServiceConnection) =
        Shizuku.bindUserService(service, connection)

    fun unbind(service: Shizuku.UserServiceArgs, connection: ServiceConnection) =
        Shizuku.unbindUserService(service, connection, true)

    private fun publish() {
        val latest = status()
        observers.toList().forEach { it(latest) }
    }

    private const val REQUEST_CODE = 491
    private const val MANAGER = "moe.shizuku.privileged.api"
}

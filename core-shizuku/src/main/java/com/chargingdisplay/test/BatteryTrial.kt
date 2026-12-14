package com.chargingdisplay.test

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import java.util.concurrent.Executors

/** Single owner of Lab battery-protection writes. Journal stays in the base even if a split is absent. */
object BatteryTrial {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var running = false
    @Volatile private var inFlight = false
    @Volatile private var message = "Chưa chạy thử."
    private var stopWanted = false
    private var deadline = 0L
    private var tick: Runnable? = null
    private const val MARKER = "session"
    private const val JOURNAL = "changes"
    private const val DURATION = 60_000L

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("lab_battery_recovery_v1", Context.MODE_PRIVATE)
    private fun hasJournal(context: Context): Boolean = try {
        val p = prefs(context)
        p.getBoolean(MARKER, false) || p.contains(JOURNAL)
    } catch (_: Exception) { true }

    @JvmStatic fun pending(context: Context) = hasJournal(context)
    @JvmStatic fun busy() = inFlight
    @JvmStatic fun active() = running
    @JvmStatic fun detail() = message
    @JvmStatic fun supported() = Build.MANUFACTURER.equals("samsung", true) &&
        Process.myUserHandle() == UserHandle.getUserHandleForUid(0)

    private fun canOperate(context: Context): Boolean {
        if (!supported() || ShizukuAccess.status() != ShizukuStatus.READY) {
            message = "Cần Samsung, người dùng chính và Shizuku ADB shell đã cấp quyền."
            return false
        }
        if (runCatching {
                context.packageManager.packageInstaller.mySessions.any { it.appPackageName == context.packageName }
            }.getOrDefault(true)) {
            message = "Đang có phiên cài/gỡ APK; hãy xử lý trước."
            return false
        }
        return true
    }
    private fun wired(context: Context): Boolean = try {
        val b = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val p = b?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        (p and (BatteryManager.BATTERY_PLUGGED_AC or BatteryManager.BATTERY_PLUGGED_USB)) != 0 &&
            (p and BatteryManager.BATTERY_PLUGGED_WIRELESS) == 0
    } catch (_: Exception) { false }

    private fun read(p: SharedPreferences): List<ProtectionChange> {
        val s = p.getString(JOURNAL, null) ?: return emptyList()
        require(s.isNotEmpty()) { "Nhật ký không hợp lệ." }
        val changes = s.split(';').map { row ->
            val fields = row.split(',')
            require(fields.size == 3)
            val setting = ProtectionSetting.valueOf(fields[0])
            val original = fields[1].toInt()
            val desired = fields[2].toInt()
            require(original in setting.values && desired in setting.values)
            ProtectionChange(setting, original, desired)
        }
        require(changes.map { it.setting }.distinct().size == changes.size)
        return changes
    }
    private fun save(p: SharedPreferences, changes: List<ProtectionChange>) {
        val edit = p.edit()
        if (changes.isEmpty()) edit.remove(JOURNAL)
        else edit.putString(JOURNAL, changes.joinToString(";") { "${it.setting.name},${it.original},${it.desired}" })
        check(edit.commit()) { "Không ghi được nhật ký phục hồi." }
    }

    @JvmStatic @Synchronized fun begin(context: Context, limit: Int) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (com.dexadvanced.sdk.CoreServices.packageChange().isPreparingFor("bypass")) return
        val c = context.applicationContext
        if (inFlight || running) return
        if (hasJournal(c)) { message = "Cần khôi phục phiên trước."; return }
        if (limit !in BatteryProtectionLease.LIMITS || !canOperate(c)) return
        if (!wired(c)) { message = "Cần kết nối nguồn sạc có dây."; return }
        val p = prefs(c)
        if (!p.edit().putBoolean(MARKER, true).commit()) {
            message = "Không lưu được dấu phục hồi."; return
        }
        stopWanted = false
        inFlight = true
        message = "Đang kết nối UserService..."
        transact(c, true, limit)
    }

    @JvmStatic @Synchronized fun restore(context: Context) {
        check(Looper.myLooper() == Looper.getMainLooper())
        val c = context.applicationContext
        stopWanted = true
        running = false
        tick?.let(main::removeCallbacks)
        tick = null
        if (inFlight) { message = "Đang chờ thao tác hiện tại để hoàn nguyên."; return }
        if (!hasJournal(c)) return
        if (!canOperate(c)) return
        inFlight = true
        message = "Đang khôi phục cấu hình sạc..."
        transact(c, false, 0)
    }

    private fun schedule(c: Context) {
        deadline = SystemClock.elapsedRealtime() + DURATION
        val checkSession = object : Runnable {
            override fun run() {
                if (!running) return
                if (SystemClock.elapsedRealtime() >= deadline || !wired(c) ||
                    ShizukuAccess.status() != ShizukuStatus.READY) restore(c)
                else main.postDelayed(this, 1000)
            }
        }
        tick = checkSession
        main.postDelayed(checkSession, 1000)
    }

    private fun transact(c: Context, apply: Boolean, limit: Int) {
        val access = ShizukuAccess
        val args = access.service(ComponentName(c, BypassShellService::class.java), "lab_battery_trial", 1)
        var started = false
        var finished = false
        lateinit var connection: ServiceConnection
        lateinit var timeout: Runnable
        fun finish(ok: Boolean, report: String) {
            if (finished) return
            finished = true
            main.removeCallbacks(timeout)
            runCatching { access.unbind(args, connection) }
            inFlight = false
            message = report
            if (apply && ok) {
                if (stopWanted || !wired(c) || ShizukuAccess.status() != ShizukuStatus.READY) restore(c)
                else { running = true; schedule(c) }
            } else {
                running = false
                if (hasJournal(c)) message += " · Còn phục hồi; không gỡ/cập nhật Lab."
            }
        }
        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (finished || started) return
                started = true
                main.removeCallbacks(timeout)
                worker.execute {
                    var ok = false
                    var result = ""
                    try {
                        val p = prefs(c)
                        val shell = IBypassShell.Stub.asInterface(binder)
                        val lease = BatteryProtectionLease({ read(p) }, { save(p, it) })
                        if (apply) {
                            check(wired(c) && access.status() == ShizukuStatus.READY) { "Nguồn sạc hoặc quyền đã thay đổi." }
                            val report = lease.enable(shell, limit)
                            check(report.appliedLimit == limit) { report.detail }
                            result = report.detail + " · Phiên thử tối đa 60 giây khi ứng dụng còn hoạt động."
                        } else {
                            result = lease.restore(shell).detail
                            check(read(p).isEmpty())
                            check(p.edit().remove(MARKER).remove(JOURNAL).commit()) { "Không xóa được dấu phục hồi." }
                        }
                        ok = true
                    } catch (e: Exception) {
                        result = "Thao tác chưa hoàn tất: " + (e.message ?: e.javaClass.simpleName)
                    }
                    main.post { finish(ok, result) }
                }
            }
            override fun onServiceDisconnected(name: ComponentName) {
                if (!started) finish(false, "UserService mất kết nối.")
                else stopWanted = true
            }
        }
        timeout = Runnable { if (!started) finish(false, "Hết thời gian kết nối UserService.") }
        try {
            main.postDelayed(timeout, 8000)
            access.bind(args, connection)
        } catch (e: Exception) {
            finish(false, "Không kết nối được UserService: " + e.javaClass.simpleName)
        }
    }
}

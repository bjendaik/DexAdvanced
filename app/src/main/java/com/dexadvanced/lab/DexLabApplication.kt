package com.dexadvanced.lab

import android.app.Application
import com.chargingdisplay.test.BypassRecoveryProvider
import com.dexadvanced.shizuku.PhoneScreenRecovery
import com.dexadvanced.shizuku.DexSessionScale
import com.dexadvanced.shizuku.DisplayRecoveryProvider
import com.dexadvanced.shizuku.DiagnosticLog
import kotlin.concurrent.thread

class DexLabApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // The Camera worker uses the same UID, but only the host owns Core and package lifecycle tasks.
        if (getProcessName() != packageName) return
        LegacyUpgradeMigration.initialize(this)
        ModuleDataCleaner.initFreshInstallCleanup(this)
        DiagnosticLog.initialize { module -> diagnosticBuild(this, module) }
        CrashReport.install(this)
        ModulePackageChange.resume(this)
        thread(name = "lab-diagnostic-import") {
            runCatching { CrashReport.importLegacy(this) }
            runCatching { CrashReport.collectExits(this) }.onFailure {
                DiagnosticLog.record(this, "host", "android.exit-history", it)
            }
            PackageActivityLog.importLegacy(this)
        }
        BypassRecoveryProvider.register()
        PhoneScreenRecovery.register()
        DisplayRecoveryProvider.register()
        DisplayRecoveryProvider.monitor(this)
        DexSessionScale.monitor(this)
        ModuleUpdates.schedule(this)
    }
}

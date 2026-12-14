package com.dexadvanced.shizuku

import android.content.Context
import android.os.Binder
import android.os.Process

/** Read-only display topology for Lab features, even when Display Control is absent. */
class WiredDisplayProbe(context: Context) : IWiredDisplayProbe.Stub() {
    private val ownerUid = context.applicationInfo.uid

    override fun readState(): Int {
        if (Process.myUid() != 2000 || Binder.getCallingUid() != ownerUid) {
            throw SecurityException("Expected the Lab app and Shizuku shell")
        }
        val identity = Binder.clearCallingIdentity()
        return try {
            WiredDisplayRecovery.wiredState()
        } catch (_: Exception) {
            WiredDisplayRecovery.UNKNOWN
        } catch (_: LinkageError) {
            WiredDisplayRecovery.UNKNOWN
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    override fun destroy() {
        val caller = Binder.getCallingUid()
        if (Process.myUid() != 2000 || (caller != ownerUid && caller != 2000)) {
            throw SecurityException("Unexpected display probe shutdown caller")
        }
        Process.killProcess(Process.myPid())
    }
}

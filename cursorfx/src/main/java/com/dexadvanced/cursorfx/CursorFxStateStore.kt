package com.dexadvanced.cursorfx

import android.content.Context

data class CursorFxPersistedState(
    val activeOwned: Boolean = false,
    val pendingRestore: Boolean = false,
    val lastReason: String = "idle",
    val lastApiUsed: String = "",
    val lastCode: String = "",
)

/** Minimal SharedPreferences journal so recovery knows if a custom cursor was active before Shizuku/process loss. */
object CursorFxStateStore {
    private const val PREFS_NAME = "cursorfx_poc_state"
    private const val KEY_ACTIVE_OWNED = "active_owned"
    private const val KEY_PENDING_RESTORE = "pending_restore"
    private const val KEY_LAST_REASON = "last_reason"
    private const val KEY_LAST_API = "last_api"
    private const val KEY_LAST_CODE = "last_code"

    fun load(context: Context): CursorFxPersistedState {
        val p = prefs(context)
        return CursorFxPersistedState(
            activeOwned = p.getBoolean(KEY_ACTIVE_OWNED, false),
            pendingRestore = p.getBoolean(KEY_PENDING_RESTORE, false),
            lastReason = p.getString(KEY_LAST_REASON, "idle").orEmpty(),
            lastApiUsed = p.getString(KEY_LAST_API, "").orEmpty(),
            lastCode = p.getString(KEY_LAST_CODE, "").orEmpty(),
        )
    }

    fun markApplied(context: Context, apiUsed: String, code: String) {
        prefs(context).edit()
            .putBoolean(KEY_ACTIVE_OWNED, true)
            .putBoolean(KEY_PENDING_RESTORE, false)
            .putString(KEY_LAST_REASON, "applied")
            .putString(KEY_LAST_API, apiUsed)
            .putString(KEY_LAST_CODE, code)
            .apply()
    }

    fun markPendingRestore(context: Context, reason: String) {
        prefs(context).edit()
            .putBoolean(KEY_PENDING_RESTORE, true)
            .putString(KEY_LAST_REASON, reason)
            .apply()
    }

    fun markRestored(context: Context, reason: String, code: String) {
        prefs(context).edit()
            .putBoolean(KEY_ACTIVE_OWNED, false)
            .putBoolean(KEY_PENDING_RESTORE, false)
            .putString(KEY_LAST_REASON, reason)
            .putString(KEY_LAST_CODE, code)
            .apply()
    }

    fun clearAll(context: Context) {
        prefs(context).edit().clear().apply()
    }

    private fun prefs(context: Context) =
        (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}

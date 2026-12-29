package com.dexadvanced.lab

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.dexadvanced.notifications.ActivityNotifications
import com.dexadvanced.notifications.AppLocales
import com.dexadvanced.shizuku.DiagnosticLog
import org.json.JSONArray
import org.json.JSONObject

internal object PackageActivityLog {
    const val EXTRA_LOG = "package_activity_log"
    private const val CHANNEL = "lab_package_results"
    enum class Outcome { SUCCESS, FAILED, CANCELLED, DEX_ACTIVE }
    data class Entry(
        val id: String,
        val diagnosticId: String?,
        val legacyDetail: String?,
        val time: Long,
        val moduleId: String? = null,
        val action: String? = null,
        val outcome: String? = null,
        val title: String? = null,
        val detailSummary: String? = null,
    )

    private fun prefs(context: Context) = context.getSharedPreferences("package_activity", Context.MODE_PRIVATE)

    @Synchronized
    fun entries(context: Context): List<Entry> {
        val data = runCatching { JSONArray(prefs(context).getString("entries", "[]")) }.getOrDefault(JSONArray())
        return List(data.length()) { i ->
            val item = data.getJSONObject(i)
            val oldMessage = item.optString("message")
            val wasFailure = oldMessage.endsWith("See Activity log.") || oldMessage.endsWith("Xem Nhật ký hoạt động.")
            Entry(
                id = item.getString("id"),
                diagnosticId = item.optString("diagnosticId").ifBlank { null },
                legacyDetail = item.optString("detail").takeIf { wasFailure && it.isNotBlank() },
                time = item.getLong("time"),
                moduleId = item.optString("moduleId").ifBlank { null },
                action = item.optString("action").ifBlank { null },
                outcome = item.optString("outcome").ifBlank { null },
                title = item.optString("title").ifBlank { null },
                detailSummary = item.optString("detailSummary").ifBlank { null },
            )
        }
    }

    @JvmStatic
    fun finish(context: Context, request: ModulePackageChange.Operation, outcome: Outcome, detail: String): Boolean =
        finishInternal(context, request, outcome, detail, null)

    fun fail(context: Context, request: ModulePackageChange.Operation, error: Throwable): Boolean =
        finishInternal(context, request, Outcome.FAILED, "", error)

    @Synchronized
    fun importLegacy(context: Context) {
        val old = entries(context)
        if (old.none { it.legacyDetail != null }) return
        write(context, old.map { entry ->
            val detail = entry.legacyDetail ?: return@map entry
            val id = DiagnosticLog.detail(context, "unknown", "package.legacy",
                "LegacyPackageInstaller", detail, entry.time, entry.id, historical = true)
            if (id == null) return
            entry.copy(diagnosticId = id, legacyDetail = null)
        })
    }

    private fun write(context: Context, entries: List<Entry>) {
        val data = JSONArray()
        entries.forEach {
            val obj = JSONObject().put("id", it.id).put("diagnosticId", it.diagnosticId).put("time", it.time)
            if (it.moduleId != null) obj.put("moduleId", it.moduleId)
            if (it.action != null) obj.put("action", it.action)
            if (it.outcome != null) obj.put("outcome", it.outcome)
            if (it.title != null) obj.put("title", it.title)
            if (it.detailSummary != null) obj.put("detailSummary", it.detailSummary)
            data.put(obj)
        }
        prefs(context).edit().putString("entries", data.toString()).commit()
    }

    @Synchronized @SuppressLint("MissingPermission")
    private fun finishInternal(
        source: Context, request: ModulePackageChange.Operation, outcome: Outcome, detail: String, error: Throwable?,
    ): Boolean {
        val context = AppLocales.localizedContext(source)
        importLegacy(context)
        val previous = entries(context)
        if (previous.any { it.id == request.token }) return false
        val action = context.getString(when (request.action) {
            ModulePackageChange.Action.INSTALL -> R.string.package_action_install
            ModulePackageChange.Action.UPDATE, ModulePackageChange.Action.SPLIT_UPDATE -> R.string.package_action_update
            ModulePackageChange.Action.REMOVE -> R.string.package_action_remove
        })
        val subject = ModuleRegistry.find(context, request.moduleId)?.title(context) ?: request.title
        val message = when (error) {
            is ModulePackageChange.RemovalFailure ->
                context.getString(R.string.package_remove_failed, subject, context.getString(error.reason))
            is ModulePackageChange.UpdateCleanupFailure ->
                context.getString(R.string.z_package_update_failed, subject, context.getString(error.reason))
            else -> context.getString(when (outcome) {
                Outcome.SUCCESS -> R.string.package_result_ok
                Outcome.FAILED -> R.string.package_result_failed
                Outcome.CANCELLED -> R.string.package_result_cancelled
                Outcome.DEX_ACTIVE -> R.string.package_result_dex_active
            }, subject, action)
        }
        val module = request.moduleId ?: "host"
        val operation = "package.${request.action.name.lowercase()}"
        val diagnostic = if (outcome != Outcome.FAILED) null
            else if (error != null) DiagnosticLog.record(context, module, operation, error)
            else DiagnosticLog.detail(context, module, operation, "PackageInstaller", detail)
        if (outcome != Outcome.FAILED) DiagnosticLog.event(module, "$operation:${outcome.name}")
        val summary = DiagnosticLog.redact(
            error?.message?.ifBlank { error.javaClass.simpleName }
                ?: detail.ifBlank { message },
        ).take(200)
        write(
            context,
            listOf(
                Entry(
                    id = request.token,
                    diagnosticId = diagnostic,
                    legacyDetail = null,
                    time = System.currentTimeMillis(),
                    moduleId = module,
                    action = request.action.name,
                    outcome = outcome.name,
                    title = subject,
                    detailSummary = summary,
                ),
            ) + previous.take(39),
        )

        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(
            CHANNEL, context.getString(R.string.package_result_channel), NotificationManager.IMPORTANCE_DEFAULT,
        ))
        val posted = ActivityNotifications.enabled(context, CHANNEL) &&
            runCatching {
                val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (outcome == Outcome.FAILED) intent.putExtra(EXTRA_LOG, diagnostic ?: "report")
                val open = PendingIntent.getActivity(context, request.token.hashCode(), intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                manager.notify(request.token, 1, Notification.Builder(context, CHANNEL)
                    .setSmallIcon(R.drawable.ic_lab)
                    .setContentTitle(subject)
                    .setContentText(message)
                    .setStyle(Notification.BigTextStyle().bigText(message))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build())
            }.isSuccess
        if (!posted) Handler(Looper.getMainLooper()).post {
            Toast.makeText(context.applicationContext, message, Toast.LENGTH_SHORT).show()
        }
        return true
    }
}

package com.dexadvanced.acceptancebridge

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.dexadvanced.bridge.HostContext
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AcceptanceBridgePanel(
    host: HostContext,
    heading: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val vi = LocalConfiguration.current.locales[0].language.equals("vi", ignoreCase = true)

    var refreshNonce by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var hostSnapshot by remember { mutableStateOf<InstalledHostSnapshot?>(null) }
    var evaluation by remember { mutableStateOf<AcceptanceEvaluation?>(null) }

    var installing by remember { mutableStateOf(false) }
    var progressPercent by remember { mutableIntStateOf(0) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var pendingConfirmation by remember { mutableStateOf<Intent?>(null) }
    var activeSessionId by remember { mutableIntStateOf(-1) }

    fun launchConfirmation(intent: Intent) {
        val launched = runCatching {
            host.activity.startActivity(intent)
        }.recoverCatching {
            host.activity.startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
        if (!launched) {
            statusText = if (vi) {
                "Không tự mở được hộp thoại xác nhận của Android. Hãy nhấn nút Mở xác nhận bên dưới."
            } else {
                "Could not launch Android's confirmation dialog automatically. Tap Open confirmation below."
            }
        }
    }

    DisposableEffect(context) {
        val receiver = AcceptanceBridgeInstaller.registerResultReceiver(
            context = context,
            expectedSessionId = { activeSessionId },
        ) { event ->
            host.activity.runOnUiThread {
                when (event) {
                    is BridgeInstallEvent.ConfirmationRequired -> {
                        pendingConfirmation = event.intent
                        statusText = if (vi) {
                            "Đang chờ bạn xác nhận cập nhật trong hộp thoại hệ thống Android…"
                        } else {
                            "Waiting for your confirmation in Android's system installer dialog…"
                        }
                        launchConfirmation(event.intent)
                    }
                    BridgeInstallEvent.Succeeded -> {
                        installing = false
                        pendingConfirmation = null
                        activeSessionId = -1
                        statusText = if (vi) {
                            "Cập nhật lên Base Acceptance đã hoàn tất!"
                        } else {
                            "Acceptance Base update completed!"
                        }
                    }
                    BridgeInstallEvent.Cancelled -> {
                        installing = false
                        pendingConfirmation = null
                        activeSessionId = -1
                        statusText = if (vi) {
                            "Bạn đã hủy phiên cập nhật. Bản Base hiện tại và toàn bộ dữ liệu không thay đổi."
                        } else {
                            "Update cancelled. Your current Base and data were not modified."
                        }
                    }
                    is BridgeInstallEvent.Failed -> {
                        installing = false
                        pendingConfirmation = null
                        activeSessionId = -1
                        statusText = if (vi) event.messageVi else event.messageEn
                    }
                    is BridgeInstallEvent.Progress -> Unit
                }
            }
        }
        onDispose {
            runCatching { context.applicationContext.unregisterReceiver(receiver) }
        }
    }

    LaunchedEffect(refreshNonce) {
        loading = true
        loadError = null
        runCatching {
            AcceptanceBridgeInstaller.fetchAndEvaluate(context)
        }.onSuccess { (snap, eval) ->
            hostSnapshot = snap
            evaluation = eval
        }.onFailure { err ->
            loadError = err.message ?: err.javaClass.simpleName
        }
        loading = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        heading()

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (vi) "Cầu nối nâng cấp Base Acceptance (dùng một lần)" else "One-Time Acceptance Base Upgrade Bridge",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    if (vi) {
                        "Base 0.4.36 chỉ kiểm tra kênh Stable (latest.json). Module cầu nối DEV này đọc trực tiếp kênh Acceptance (acceptance.json), xác minh chữ ký chính thức, SHA-256 và chống hạ cấp, sau đó nâng cấp đồng bộ Base cùng toàn bộ module đang cài mà không cần ADB, USB hay gỡ ứng dụng."
                    } else {
                        "Base 0.4.36 only checks the Stable pointer (latest.json). This one-time DEV bridge reads the official Acceptance pointer (acceptance.json), verifies signing, SHA-256, and anti-downgrade rules, and upgrades Base together with all installed modules without ADB, USB, or uninstalling."
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                hostSnapshot?.let { snap ->
                    Text(
                        if (vi) "Base đang cài: ${snap.versionName} (versionCode ${snap.versionCode})"
                        else "Installed Base: ${snap.versionName} (versionCode ${snap.versionCode})",
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }

        if (loading) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (vi) "Đang kiểm tra acceptance.json và catalog…" else "Checking acceptance.json and catalog…")
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        } else if (loadError != null) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (vi) "Không thể tải thông tin Base Acceptance: $loadError"
                        else "Could not load Acceptance Base metadata: $loadError",
                        color = MaterialTheme.colorScheme.error,
                    )
                    OutlinedButton(onClick = { refreshNonce++ }) {
                        Text(if (vi) "Thử lại" else "Retry")
                    }
                }
            }
        } else {
            val snap = hostSnapshot
            val eval = evaluation
            if (snap != null && eval != null) {
                val canInstallUnknown = context.packageManager.canRequestPackageInstalls()
                val hasPendingRecovery = snap.pendingRecoveries.isNotEmpty()

                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            if (vi) "Ứng viên Base Acceptance: ${eval.targetVersionName} (versionCode ${eval.targetVersionCode})"
                            else "Acceptance Base Candidate: ${eval.targetVersionName} (versionCode ${eval.targetVersionCode})",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        if (eval.buildId.isNotBlank()) {
                            Text("Build ID: ${eval.buildId}", style = MaterialTheme.typography.bodySmall)
                        }
                        if (eval.targetCoreVersion.isNotBlank()) {
                            Text(
                                "Core ${eval.targetCoreVersion} · API ${eval.targetCoreApi}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (eval.totalDownloadBytes > 0L) {
                            val sizeText = Formatter.formatFileSize(context, eval.totalDownloadBytes)
                            Text(
                                if (vi) "Tổng dung lượng tải (Base + ${eval.matchedSplits.size} module): $sizeText"
                                else "Total download (Base + ${eval.matchedSplits.size} modules): $sizeText",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Text(
                            if (vi) "Các module đang cài sẽ được giữ nguyên & nâng cấp đồng bộ:"
                            else "Installed modules preserved & upgraded together:",
                            style = MaterialTheme.typography.labelLarge,
                        )
                        if (eval.matchedSplits.isEmpty()) {
                            Text(
                                if (vi) "• Không có module tùy chọn nào ngoài cầu nối này."
                                else "• No optional modules installed besides this bridge.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        } else {
                            for (split in eval.matchedSplits) {
                                val verText = if (split.installedVersion == split.targetVersion) {
                                    split.targetVersion
                                } else {
                                    "${split.installedVersion} → ${split.targetVersion}"
                                }
                                Text("• ${split.title} (${split.id}): $verText", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        Text(
                            if (vi) "Lưu ý: Module cầu nối này sẽ tự động được gỡ bỏ gọn gàng sau khi lên Base ${eval.targetVersionName} (vì Base mới đã hỗ trợ sẵn kênh Acceptance và OTA hai kênh)."
                            else "Note: This bridge module will be removed automatically during the upgrade to Base ${eval.targetVersionName} (which natively supports Acceptance and dual-channel OTA).",
                            style = MaterialTheme.typography.bodySmall,
                        )

                        if (hasPendingRecovery) {
                            Text(
                                if (vi) {
                                    "Phát hiện mục chờ phục hồi hệ thống (${snap.pendingRecoveries.joinToString()}). Hãy khôi phục trong Trung tâm phục hồi trước khi nâng cấp Base."
                                } else {
                                    "Pending system recovery detected (${snap.pendingRecoveries.joinToString()}). Restore it in System Recovery before upgrading Base."
                                },
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (!canInstallUnknown) {
                            Text(
                                if (vi) "Cần bật quyền \"Cài đặt ứng dụng không xác định\" cho DeX Advanced để Android cho phép cập nhật."
                                else "Enable \"Install unknown apps\" for DeX Advanced so Android allows the update.",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        val blockReason = if (vi) eval.blockReasonVi else eval.blockReasonEn
                        if (blockReason != null) {
                            Text(blockReason, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }

                        if (installing) {
                            LinearProgressIndicator(
                                progress = { (progressPercent / 100f).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text("$progressPercent%", style = MaterialTheme.typography.labelMedium)
                        }
                        statusText?.let { msg ->
                            Text(msg, style = MaterialTheme.typography.bodySmall)
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (!canInstallUnknown) {
                                Button(onClick = {
                                    val intent = Intent(
                                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                        Uri.parse("package:${context.packageName}"),
                                    )
                                    runCatching { host.activity.startActivity(intent) }
                                }) {
                                    Text(if (vi) "Cấp quyền cài đặt" else "Grant install permission")
                                }
                            } else {
                                Button(
                                    enabled = eval.available && !hasPendingRecovery && !installing,
                                    onClick = {
                                        installing = true
                                        progressPercent = 0
                                        pendingConfirmation = null
                                        statusText = if (vi) "Đang bắt đầu…" else "Starting…"
                                        scope.launch {
                                            AcceptanceBridgeInstaller.downloadAndCommit(
                                                context = context,
                                                expectedEvaluation = eval,
                                                onSessionCreated = { id -> activeSessionId = id },
                                            ) { event ->
                                                host.activity.runOnUiThread {
                                                    when (event) {
                                                        is BridgeInstallEvent.Progress -> {
                                                            progressPercent = event.percent
                                                            statusText = if (vi) event.labelVi else event.labelEn
                                                        }
                                                        is BridgeInstallEvent.Failed -> {
                                                            installing = false
                                                            activeSessionId = -1
                                                            statusText = if (vi) event.messageVi else event.messageEn
                                                        }
                                                        else -> Unit
                                                    }
                                                }
                                            }
                                        }
                                    },
                                ) {
                                    Text(
                                        if (vi) "Cập nhật lên Base ${eval.targetVersionName} (Acceptance)"
                                        else "Update to Base ${eval.targetVersionName} (Acceptance)",
                                    )
                                }
                            }

                            pendingConfirmation?.let { confirmIntent ->
                                OutlinedButton(onClick = { launchConfirmation(confirmIntent) }) {
                                    Text(if (vi) "Mở hộp thoại xác nhận Android" else "Open Android confirmation")
                                }
                            }

                            OutlinedButton(enabled = !installing, onClick = { refreshNonce++ }) {
                                Text(if (vi) "Kiểm tra lại" else "Refresh")
                            }
                        }
                    }
                }

                eval.releaseNotes?.let { notes ->
                    val features = if (vi) notes.featuresVi else notes.featuresEn
                    val fixes = if (vi) notes.fixesVi else notes.fixesEn
                    val improvements = if (vi) notes.improvementsVi else notes.improvementsEn
                    if (features.isNotEmpty() || fixes.isNotEmpty() || improvements.isNotEmpty()) {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    if (vi) "Ghi chú phát hành Base ${eval.targetVersionName} (${notes.releaseDate})"
                                    else "Base ${eval.targetVersionName} Release Notes (${notes.releaseDate})",
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                if (features.isNotEmpty()) {
                                    Text(if (vi) "Tính năng mới" else "Features", style = MaterialTheme.typography.labelLarge)
                                    features.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
                                }
                                if (fixes.isNotEmpty()) {
                                    Text(if (vi) "Sửa lỗi" else "Fixes", style = MaterialTheme.typography.labelLarge)
                                    fixes.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
                                }
                                if (improvements.isNotEmpty()) {
                                    Text(if (vi) "Cải tiến" else "Improvements", style = MaterialTheme.typography.labelLarge)
                                    improvements.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

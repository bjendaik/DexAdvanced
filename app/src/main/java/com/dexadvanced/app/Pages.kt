package com.dexadvanced.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chargingdisplay.test.BatteryProtectionStatus
import com.chargingdisplay.test.LogEntry
import com.dexadvanced.shizuku.ShizukuStatus
import com.nhb.sda.DisplayModule
import java.util.Locale
import vn.spenairmouse.dex.SpenStatus

@Composable
fun OverviewPage(
    displays: DisplayStatus,
    displayControls: DisplayModule.State?,
    battery: BatteryStatus,
    protection: BatteryProtectionStatus,
    pen: SpenStatus?,
    shizuku: ShizukuStatus,
    onToggleDisplay: () -> Unit,
    onToggleSpen: () -> Unit,
    onToggleProtection: () -> Unit
) {
    Page(Destination.OVERVIEW) {
        PairedPanels(
            first = {
                Panel("Màn hình") {
                    StatusLine("Điện thoại", displays.phone?.refreshLabel ?: "Không xác định")
                    if (displays.external.isEmpty()) StatusLine("Màn hình ngoài", "Không xác định")
                    displays.external.forEach { external ->
                        StatusLine("${external.name} · #${external.id}", "${external.resolution} · ${external.refreshLabel} (Android)")
                        displayControls?.signal()?.takeIf { it.displayId() == external.id }?.let { signal ->
                            val rate = String.format(Locale.getDefault(), "%.2f Hz", signal.rate())
                            StatusLine("Tín hiệu Qualcomm", "${signal.width()} × ${signal.height()} · $rate")
                        }
                    }
                    if (displayControls?.canToggle() == true) {
                        OutlinedButton(onToggleDisplay) {
                            Text(if (displayControls.highRefreshOn()) "Tắt Samsung High Refresh" else "Bật Samsung High Refresh")
                        }
                    }
                }
            },
            second = {
                Panel("Pin và sạc") {
                    StatusLine("Mức pin", battery.percentLabel)
                    StatusLine("Trạng thái sạc", battery.state)
                    StatusLine("Bảo vệ pin", protection.sessionLabel())
                    protection.appliedLimit?.let { StatusLine("Ngưỡng đã đọc lại", "$it%") }
                    OutlinedButton(onToggleProtection, enabled = !protection.stopping) {
                        Text(if (protection.running || protection.restorePending) "Khôi phục cấu hình sạc" else "Bật Bảo vệ pin")
                    }
                }
            }
        )
        val shizukuPanel: @Composable () -> Unit = {
            Panel("Shizuku") { Text(shizuku.label) }
        }
        if (pen == null) shizukuPanel()
        else PairedPanels(
            first = {
                Panel("S Pen Air Mouse") {
                    StatusLine("Phiên điều khiển", pen.sessionLabel())
                    StatusLine("S Pen", pen.connectionLabel())
                    Button(onToggleSpen, enabled = pen.sdkAvailable || pen.sessionRunning) {
                        Text(if (pen.sessionRunning) "Dừng Air Mouse" else "Bật Air Mouse")
                    }
                }
            },
            second = shizukuPanel,
        )
    }
}

@Composable
fun SettingsPage(
    appearance: Appearance,
    shizuku: ShizukuStatus,
    notificationsEnabled: Boolean,
    display: DisplayModule.State?,
    activityLog: List<String>,
    chargingLog: List<LogEntry>,
    onAppearance: (Appearance) -> Unit,
    onShizuku: () -> Unit,
    onRevokeShizuku: () -> Unit,
    onNotificationSettings: () -> Unit,
    onExport: () -> Unit,
    onImport: () -> Unit,
    updateState: UpdateState,
    onSoftwareUpdate: () -> Unit,
) {
    var showLog by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val installedNotes = remember(context) { ReleaseUpdates.installedNotes(context) }
    Page(Destination.SETTINGS) {
        Panel("Cập nhật phần mềm") {
            StatusLine("Phiên bản hiện tại", BuildConfig.VERSION_NAME)
            if (updateState.message.isNotEmpty()) Text(updateState.message)
            val notes = updateState.notes.ifBlank { installedNotes }
            if (notes.isNotEmpty()) {
                val title = if (updateState.notes.isNotBlank()) "Thay đổi của bản mới" else "Thay đổi trong bản đang dùng"
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(notes, style = MaterialTheme.typography.bodySmall)
            }
            OutlinedButton(onSoftwareUpdate, enabled = !updateState.busy) {
                Text(when {
                    updateState.readyToInstall -> "Tiếp tục cài đặt"
                    updateState.availableVersion != null -> "Tải và cài đặt"
                    else -> "Cập nhật"
                })
            }
        }
        Panel("Shizuku") {
            Text(shizuku.label)
            if (shizuku == ShizukuStatus.READY) {
                Text("Trong Shizuku, mở Quản lí ứng dụng rồi tắt DeX Advanced.",
                    style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onRevokeShizuku) { Text("Thu hồi quyền trong Shizuku") }
            } else {
                OutlinedButton(onShizuku) { Text("Quản lý quyền Shizuku") }
            }
        }
        Panel("Thông báo") {
            Text(if (notificationsEnabled) "Android cho phép thông báo" else "Thông báo đã tắt trong Android")
            OutlinedButton(onNotificationSettings) { Text("Bật hoặc tắt thông báo trong Android") }
        }
        PairedPanels(
            first = {
                Panel("Giao diện") {
                    Choices(AppTheme.entries, appearance.theme, AppTheme::label) {
                        onAppearance(appearance.copy(theme = it))
                    }
                }
            },
            second = {
                Panel("Vị trí menu") {
                    Choices(MenuPosition.entries, appearance.menu, MenuPosition::label) {
                        onAppearance(appearance.copy(menu = it))
                    }
                }
            }
        )
        Panel("Sao lưu và khôi phục") {
            Text("Lưu giao diện, hồ sơ màn hình và cài đặt các module vào một tệp JSON.")
            OutlinedButton(onExport) { Text("Sao lưu cấu hình") }
            OutlinedButton(onImport) { Text("Khôi phục cấu hình") }
        }
        Panel("Nhật ký hoạt động") {
            TextButton({ showLog = !showLog }) { Text(if (showLog) "Ẩn nhật ký" else "Xem nhật ký") }
            if (showLog) {
                val displayEvents = display?.events().orEmpty()
                if (displayEvents.isEmpty() && activityLog.isEmpty() && chargingLog.isEmpty()) {
                    Text("Chưa có hoạt động trong tiến trình hiện tại.")
                }
                if (displayEvents.isNotEmpty()) {
                    Text("Màn hình", style = MaterialTheme.typography.labelLarge)
                    displayEvents.asReversed().forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                if (activityLog.isNotEmpty()) {
                    Text("S Pen", style = MaterialTheme.typography.labelLarge)
                    activityLog.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                if (chargingLog.isNotEmpty()) {
                    Text("Bảo vệ pin", style = MaterialTheme.typography.labelLarge)
                    chargingLog.takeLast(30).asReversed().forEach {
                        Text(it.toString(), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

private fun BatteryProtectionStatus.sessionLabel(): String = when {
    stopping -> "Đang hoàn nguyên"
    running -> requestedLimit?.let { "Đang theo dõi · $it%" } ?: "Đang theo dõi"
    restorePending -> "Còn cấu hình cần hoàn nguyên"
    else -> "Chưa bật theo dõi"
}

private fun SpenStatus.sessionLabel() = when {
    !sdkAvailable -> "Thiếu Samsung S Pen Remote SDK"
    pointerReady -> "Chuột hệ thống đã được tạo"
    sessionRunning -> "Đang thiết lập phiên điều khiển"
    else -> "Đã tắt"
}

private fun SpenStatus.connectionLabel() =
    if (sdkAvailable) connectionMessage else "Không hỗ trợ trong bản build hiện tại"

@Composable
private fun StatusLine(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun Page(destination: Destination, content: @Composable ColumnScope.() -> Unit) {
    BoxWithConstraints(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.TopCenter
    ) {
        val padding = if (maxWidth >= 680.dp) 32.dp else 18.dp
        Column(
            Modifier.widthIn(max = 1050.dp).fillMaxWidth().padding(horizontal = padding, vertical = 22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            PageHeading(destination)
            content()
        }
    }
}

@Composable
internal fun PageHeading(destination: Destination) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(48.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(destination.icon), contentDescription = null,
                modifier = Modifier.size(26.dp), tint = MaterialTheme.colorScheme.onPrimary)
        }
        Text(destination.label, color = MaterialTheme.colorScheme.onBackground,
            style = MaterialTheme.typography.headlineMedium.copy(fontSize = 26.sp),
            fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun Panel(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun PairedPanels(first: @Composable () -> Unit, second: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 610.dp) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Column(Modifier.weight(1f)) { first() }
                Column(Modifier.weight(1f)) { second() }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                first()
                second()
            }
        }
    }
}

@Composable
private fun <T> Choices(values: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Column(Modifier.selectableGroup()) {
        values.forEach { choice ->
            Row(
                Modifier.fillMaxWidth()
                    .selectable(selected = choice == selected, role = Role.RadioButton, onClick = { onSelect(choice) })
                    .padding(vertical = 13.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected = choice == selected, onClick = null)
                Text(label(choice))
            }
        }
    }
}

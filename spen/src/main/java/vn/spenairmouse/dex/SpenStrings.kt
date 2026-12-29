package vn.spenairmouse.dex

import android.content.Context
import com.dexadvanced.notifications.AppLocales

/**
 * Localized VI/EN strings for new S Pen 1.0.1 UI elements.
 * Kept in Kotlin rather than res/values XML to preserve existing AAPT2 resource IDs
 * required for Base-compatible module-only OTA updates.
 */
internal object SpenStrings {
    fun isVietnamese(context: Context): Boolean {
        val localized = runCatching { AppLocales.localizedContext(context) }.getOrDefault(context)
        val locale = localized.resources.configuration.locales.let { list ->
            if (!list.isEmpty) list[0] else null
        }
        return locale?.language.equals("vi", ignoreCase = true)
    }

    fun cardMainTitle(vi: Boolean): String = "S Pen Air Mouse"

    fun switchAirMouseTitle(vi: Boolean): String = "S Pen Air Mouse"

    fun switchAirMouseSummaryOn(vi: Boolean): String =
        if (vi) "Đang bật phiên chuột bay" else "Air Mouse session active"

    fun switchAirMouseSummaryStarting(vi: Boolean): String =
        if (vi) "Đang khởi động phiên…" else "Starting session…"

    fun switchAirMouseSummaryOff(vi: Boolean): String =
        if (vi) "Bật để điều khiển con trỏ bằng S Pen" else "Turn on to control the pointer with S Pen"

    fun switchAutoConnectTitle(vi: Boolean): String =
        if (vi) "Tự động kết nối" else "Auto-connect"

    fun modeLabel(vi: Boolean, scroll: Boolean): String = when {
        vi && scroll -> "Chế độ: Cuộn trang"
        vi -> "Chế độ: Chuột"
        scroll -> "Mode: Scroll"
        else -> "Mode: Pointer"
    }

    fun batteryContentDescription(vi: Boolean, percent: Int): String =
        if (vi) "Pin S Pen $percent%" else "S Pen battery $percent%"

    fun tipBattery(vi: Boolean): String =
        if (vi) "Mức pin thực tế của S Pen khi thiết bị cung cấp."
        else "Live S Pen battery level when provided by the device."

    fun tipMode(vi: Boolean): String =
        if (vi) "Trạng thái chế độ hiện tại (Chuột hoặc Cuộn trang). Đổi chế độ bằng thao tác nút S Pen đã gán."
        else "Current pointer or scroll mode. Switch modes using the assigned S Pen button action."

    fun cardButtonCustomizationTitle(vi: Boolean): String =
        if (vi) "Tùy chỉnh nút S Pen" else "S Pen button actions"

    fun buttonCustomizationHint(vi: Boolean): String =
        if (vi) "Nhấn giữ và di chuyển để kéo thả. Đổi chế độ cuộn bằng nút S Pen đã gán."
        else "Press and move to drag and drop. Toggle scroll mode with the assigned button action."

    fun resetDefaults(vi: Boolean): String =
        if (vi) "Khôi phục mặc định" else "Reset to defaults"

    fun tipResetDefaults(vi: Boolean): String =
        if (vi) "Đưa toàn bộ thao tác nút S Pen về cấu hình mặc định."
        else "Restore all S Pen button mappings to their defaults."

    fun triggerLabel(vi: Boolean, trigger: PenButtonTrigger): String = when (trigger) {
        PenButtonTrigger.SINGLE_CLICK -> if (vi) "Bấm 1 lần" else "Single press"
        PenButtonTrigger.DOUBLE_CLICK -> if (vi) "Bấm 2 lần" else "Double press"
        PenButtonTrigger.TRIPLE_CLICK -> if (vi) "Bấm 3 lần" else "Triple press"
        PenButtonTrigger.LONG_PRESS -> if (vi) "Nhấn giữ" else "Long press"
    }

    fun actionLabel(vi: Boolean, action: PenButtonAction): String = when (action) {
        PenButtonAction.LEFT_CLICK -> if (vi) "Chuột trái" else "Left click"
        PenButtonAction.DOUBLE_CLICK -> if (vi) "Nhấp đúp chuột" else "Double click"
        PenButtonAction.RIGHT_CLICK -> if (vi) "Chuột phải" else "Right click"
        PenButtonAction.MIDDLE_CLICK -> if (vi) "Chuột giữa" else "Middle click"
        PenButtonAction.TOGGLE_SCROLL -> if (vi) "Bật/tắt chế độ cuộn" else "Toggle scroll mode"
        PenButtonAction.BACK -> if (vi) "Quay lại" else "Back"
        PenButtonAction.FORWARD -> if (vi) "Tiến tới" else "Forward"
        PenButtonAction.NONE -> if (vi) "Không làm gì" else "Do nothing"
    }

    fun tipTrigger(vi: Boolean, trigger: PenButtonTrigger): String = when (trigger) {
        PenButtonTrigger.SINGLE_CLICK ->
            if (vi) "Chọn hành động khi bấm nút S Pen 1 lần." else "Choose the action for a single S Pen button press."
        PenButtonTrigger.DOUBLE_CLICK ->
            if (vi) "Chọn hành động khi bấm nút S Pen 2 lần liên tiếp." else "Choose the action for a double S Pen button press."
        PenButtonTrigger.TRIPLE_CLICK ->
            if (vi) "Chọn hành động khi bấm nút S Pen 3 lần liên tiếp." else "Choose the action for a triple S Pen button press."
        PenButtonTrigger.LONG_PRESS ->
            if (vi) "Chọn hành động khi nhấn giữ nút S Pen mà không di chuyển." else "Choose the action when holding the S Pen button stationary."
    }

    fun cancel(vi: Boolean): String = if (vi) "Hủy" else "Cancel"

    fun dialogUnavailable(vi: Boolean): String =
        if (vi) "Không thể mở danh sách lựa chọn lúc này; hãy thử lại."
        else "Unable to open the action picker right now; please try again."
}

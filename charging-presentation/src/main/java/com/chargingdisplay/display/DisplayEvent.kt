package com.chargingdisplay.display

enum class Evidence(val label: String) {
    API_OK("API gọi thành công"),
    SENT("Đã gửi tới hệ thống"),
    CONFIRMED("Người dùng xác nhận đã thấy"),
    NOT_SEEN("Người dùng báo chưa thấy"),
    DENIED("Không được cấp quyền"),
    UNSUPPORTED("Không hỗ trợ"),
    UNVERIFIED("Chưa kiểm chứng"),
    ERROR("Lỗi"),
    INFO("Thông tin"),
}

fun interface DisplayLog {
    fun record(scope: String, evidence: Evidence, detail: String)
}

fun DisplayLog.failure(scope: String, operation: String, error: Exception) {
    val evidence = if (error is SecurityException) Evidence.DENIED else Evidence.ERROR
    record(scope, evidence, "$operation · ${error.javaClass.simpleName} · ${error.message.orEmpty()}")
}

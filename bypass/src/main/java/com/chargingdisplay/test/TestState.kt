package com.chargingdisplay.test

import com.chargingdisplay.display.DisplayLog
import com.chargingdisplay.display.Evidence
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

data class LogEntry(val time: String, val scope: String, val evidence: Evidence, val detail: String) {
    val isFailure: Boolean get() = evidence == Evidence.ERROR || evidence == Evidence.DENIED

    override fun toString() = "$time  [${evidence.label}]  $scope · $detail"
}

object TestState : DisplayLog {
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs = _logs.asStateFlow()
    private val stamp = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS")

    @Synchronized
    override fun record(scope: String, evidence: Evidence, detail: String) {
        val entry = LogEntry(LocalDateTime.now().format(stamp), scope, evidence, detail)
        _logs.value = (_logs.value + entry).takeLast(800)
    }
}

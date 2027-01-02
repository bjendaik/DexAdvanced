package com.dexadvanced.taskmanager

/**
 * Pure resource alert evaluator with sustained-duration gating, hysteresis, and cooldown.
 * Never triggers on stale, paused, or unavailable data. Never performs automatic actions.
 */
class ResourceAlertEngine(
    private val sustainMs: Long = DEFAULT_SUSTAIN_MS,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    private val exceededSinceMs = HashMap<AlertMetric, Long>()
    private val activeSet = HashSet<AlertMetric>()
    private val lastNotifiedMs = HashMap<AlertMetric, Long>()

    data class EvaluationOutput(
        val activeAlerts: List<ActiveAlert>,
        val newlyTriggered: List<ActiveAlert>,
    )

    fun reset() {
        exceededSinceMs.clear()
        activeSet.clear()
    }

    fun evaluate(
        config: AlertThresholdConfig,
        state: TaskManagerUiState,
        nowMs: Long,
    ): EvaluationOutput {
        if (!config.enabled || state.isPaused || state.isDataStale) {
            exceededSinceMs.clear()
            activeSet.clear()
            return EvaluationOutput(emptyList(), emptyList())
        }

        val candidates = listOf(
            Candidate(AlertMetric.CPU_PERCENT, config.cpuEnabled, state.cpu.usagePercent, config.cpuPercent, 5.0),
            Candidate(AlertMetric.RAM_PERCENT, config.ramEnabled, state.ram.usagePercent, config.ramPercent, 4.0),
            Candidate(AlertMetric.GPU_PERCENT, config.gpuEnabled, if (state.gpu.available) state.gpu.usagePercent else null, config.gpuPercent, 5.0),
            Candidate(AlertMetric.CPU_TEMP_C, config.cpuTempEnabled, state.cpu.temperatureC, config.cpuTempC, 3.0),
            Candidate(AlertMetric.GPU_TEMP_C, config.gpuTempEnabled, state.gpu.temperatureC, config.gpuTempC, 3.0),
            Candidate(AlertMetric.BATTERY_TEMP_C, config.batteryTempEnabled, state.battery.temperatureC, config.batteryTempC, 1.5),
            Candidate(
                AlertMetric.DISCHARGE_WATTS,
                config.dischargeEnabled,
                state.battery.signedPowerWatts?.takeIf { it < 0.0 }?.let { -it },
                config.dischargeWatts,
                0.8,
            ),
        )

        val active = ArrayList<ActiveAlert>()
        val triggered = ArrayList<ActiveAlert>()

        for (c in candidates) {
            val value = c.value?.takeIf { it.isFinite() }
            if (!c.enabled || value == null) {
                exceededSinceMs.remove(c.metric)
                activeSet.remove(c.metric)
                continue
            }

            if (value >= c.threshold) {
                val since = exceededSinceMs.getOrPut(c.metric) { nowMs }
                if (nowMs - since >= sustainMs) {
                    val alert = ActiveAlert(c.metric, value, c.threshold, nowMs)
                    active.add(alert)
                    val lastNotif = lastNotifiedMs[c.metric]
                    if (activeSet.add(c.metric) && (lastNotif == null || nowMs - lastNotif >= cooldownMs)) {
                        lastNotifiedMs[c.metric] = nowMs
                        triggered.add(alert)
                    }
                }
            } else if (value <= (c.threshold - c.hysteresis)) {
                exceededSinceMs.remove(c.metric)
                activeSet.remove(c.metric)
            } else if (c.metric in activeSet) {
                active.add(ActiveAlert(c.metric, value, c.threshold, nowMs))
            }
        }
        return EvaluationOutput(active, triggered)
    }

    private data class Candidate(
        val metric: AlertMetric,
        val enabled: Boolean,
        val value: Double?,
        val threshold: Double,
        val hysteresis: Double,
    )

    companion object {
        const val DEFAULT_SUSTAIN_MS = 10_000L
        const val DEFAULT_COOLDOWN_MS = 120_000L
    }
}

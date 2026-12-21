package io.carreader.core.guard

import io.carreader.core.text.CoreMessages

/** Check 1: the vehicle must be stationary (Reg. 2018/858 Annex X 2.9: read-only while driving). */
class VehicleStationaryCheck : SafetyCheck {
    override val name = CoreMessages.CHECK_STATIONARY.text()
    override suspend fun evaluate(request: MutationRequest, context: GuardContext): CheckResult {
        val speed = context.vehicleSpeedKmh() ?: return CheckResult.Fail(CoreMessages.SPEED_UNKNOWN.text())
        return if (speed == 0) CheckResult.Pass else CheckResult.Fail(CoreMessages.MOVING.text(speed))
    }
}

/** Check 2: battery voltage above a floor, so the ECU does not brown out mid-operation. */
class BatteryVoltageCheck(private val minimumVolts: Double = 12.0) : SafetyCheck {
    override val name = CoreMessages.CHECK_BATTERY.text(minimumVolts)
    override suspend fun evaluate(request: MutationRequest, context: GuardContext): CheckResult {
        val v = context.batteryVoltage() ?: return CheckResult.Fail(CoreMessages.BATTERY_UNKNOWN.text())
        return if (v >= minimumVolts) CheckResult.Pass else CheckResult.Fail(CoreMessages.LOW_BATTERY.text(formatVolts(v)))
    }
}

/**
 * Check 3: adapter class. Clearing DTCs is allowed on any adapter; writes (coding included) and routines need a certified one
 * (clones drop long sessions, the main cause of bricked ECUs).
 */
class AdapterCapabilityCheck : SafetyCheck {
    override val name = CoreMessages.CHECK_ADAPTER.text()
    override suspend fun evaluate(request: MutationRequest, context: GuardContext): CheckResult {
        val adapter = context.adapter ?: return CheckResult.Fail(CoreMessages.ADAPTER_NOT_INITIALIZED.text())
        val needsCertified = request.kind == MutationKind.WRITE_DATA || request.kind == MutationKind.ROUTINE ||
            request.kind == MutationKind.WRITE_CODING
        return if (!needsCertified || adapter.certified) CheckResult.Pass
        else CheckResult.Fail(CoreMessages.CERTIFIED_ADAPTER.text(adapter.identity))
    }
}

/**
 * Engine off, ignition on. A running engine always blocks. No RPM answer is ambiguous (engine off, lost frame,
 * PID unsupported): it blocks writes and routines, and only warns for DTC clears.
 */
class EngineOffCheck : SafetyCheck {
    override val name = CoreMessages.CHECK_ENGINE_OFF.text()
    override suspend fun evaluate(request: MutationRequest, context: GuardContext): CheckResult {
        val rpm = context.engineRpm()
        val clear = request.kind == MutationKind.CLEAR_EMISSION_DTC || request.kind == MutationKind.CLEAR_ECU_DTC
        return when {
            rpm == null && clear -> CheckResult.Warn(CoreMessages.RPM_UNKNOWN_WARN.text())
            rpm == null -> CheckResult.Fail(CoreMessages.RPM_UNKNOWN.text())
            rpm == 0 -> CheckResult.Pass
            else -> CheckResult.Fail(CoreMessages.ENGINE_RUNNING.text(rpm))
        }
    }
}

internal fun formatVolts(v: Double): String = (kotlin.math.round(v * 10) / 10.0).toString()

object StandardChecks {
    fun all(): List<SafetyCheck> = listOf(VehicleStationaryCheck(), EngineOffCheck(), BatteryVoltageCheck(), AdapterCapabilityCheck())
}

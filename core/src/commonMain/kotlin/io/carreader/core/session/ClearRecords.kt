package io.carreader.core.session

import io.carreader.core.brand.EcuReport
import io.carreader.core.obd2.Dtc
import io.carreader.core.obd2.FreezeFrame
import io.carreader.core.obd2.ReadinessReport

/**
 * The records a fault-code clear erases, as text for the audit log. Clearing is the one operation of this app that
 * removes information from the car, so what the car held is written down first, in a form a person can read later.
 */
internal object ClearRecords {
    /** What service 04 erases: stored and pending codes, the freeze frame and the monitor results. */
    fun emission(
        readiness: ReadinessReport,
        stored: List<Dtc>,
        pending: List<Dtc>?,
        permanent: List<Dtc>?,
        freezeFrame: FreezeFrame?,
        freezeFrameRead: Boolean,
    ): String = buildString {
        append("MIL ").append(if (readiness.milOn) "on" else "off")
        append("; stored codes reported by the car: ").append(readiness.storedDtcCount)
        append("; stored: ").append(codes(stored))
        append("; pending: ").append(pending?.let(::codes) ?: NOT_READ)
        // Permanent codes are not erased by service 04; they are listed so the record is complete.
        append("; permanent: ").append(permanent?.let(::codes) ?: NOT_READ)
        append("; freeze frame: ")
        append(
            when {
                !freezeFrameRead -> NOT_READ
                freezeFrame == null -> "none"
                else -> "${freezeFrame.triggerDtc ?: "no code"} [" +
                    freezeFrame.values.joinToString(", ") { "${it.name}=${it.text}" } + "]"
            },
        )
        val supported = readiness.monitors.filter { it.supported }
        append("; monitors complete: ").append(supported.filter { it.complete }.joinToString(", ") { it.name }.ifEmpty { "none" })
        append("; monitors not complete: ").append(supported.filterNot { it.complete }.joinToString(", ") { it.name }.ifEmpty { "none" })
    }

    /** What service 14 erases in one control unit: its fault memory. */
    fun ecu(report: EcuReport): String = buildString {
        append("faults: ").append(codes(report.dtcs))
        // Everything the unit returned, with the status byte as sent: the clear erases these records too.
        append("; every record in the fault memory: ").append(codes(report.memoryRecords))
    }

    private fun codes(dtcs: List<Dtc>): String =
        if (dtcs.isEmpty()) "none" else dtcs.joinToString(", ") { dtc ->
            buildString {
                append(dtc.code)
                dtc.failureType?.let { append('-').append(hex2(it)) }
                dtc.statusByte?.let { append(" status ").append(hex2(it)) }
                dtc.ecu?.let { append(" @").append(it) }
            }
        }

    private fun hex2(v: Int) = v.toString(16).uppercase().padStart(2, '0')

    private const val NOT_READ = "not readable"
}

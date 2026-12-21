package io.carreader.core.brand

import io.carreader.core.link.BusUnavailableException
import io.carreader.core.link.EcuAddress
import io.carreader.core.obd2.Dtc
import io.carreader.core.obd2.DtcCodec
import io.carreader.core.obd2.DtcDescriptions
import io.carreader.core.obd2.DtcSource
import io.carreader.core.obd2.LiveValue
import io.carreader.core.text.CoreMessages
import io.carreader.core.uds.FailureTypes
import io.carreader.core.uds.NegativeResponseException
import io.carreader.core.uds.NoResponseException
import io.carreader.core.uds.SessionReason
import io.carreader.core.uds.UdsClient
import io.carreader.core.uds.UdsDtcRecord
import io.carreader.core.uds.UdsSession
import io.carreader.core.uds.UdsTimeoutAdjustable
import io.carreader.core.util.toHex
import kotlinx.coroutines.CancellationException

/** Generic (SAE) DTC text source, so the brand base does not hard-wire one table. */
fun interface GenericDtcText {
    fun describe(code: String): String?

    companion object {
        val None = GenericDtcText { null }

        /** Generic SAE J2012 texts from [DtcDescriptions]. */
        val Sae = GenericDtcText { DtcDescriptions.describe(it) }
    }
}

/** How an identification DID is shown. */
enum class IdFormat { ASCII, HEX }

/** One identification value read on scan, e.g. "Part number" ← F187. */
data class IdentificationDid(val label: String, val did: Int, val format: IdFormat = IdFormat.ASCII)

/**
 * Reusable base for brands whose control units speak UDS (ISO 14229) on CAN. A brand supplies tables only:
 * [ecuCatalog], [identificationDids], [dataCatalog] and optionally [describeManufacturerDtc]; the scan,
 * identification, DTC conversion and data reading algorithms live here.
 *
 * Reads work in the default session. The extended session (0x10 03) is opened only where there is a stated reason
 * ([SessionReason]): the unit answered "service / sub-function not supported in the active session" (0x7F, 0x7E),
 * or the [ScaledDataItem] being read declares that it needs it. "Request out of range" (0x31) and "conditions not
 * correct" (0x22) are the ordinary answers to an identifier a unit does not have: they never open a session. The
 * session state belongs to the connection, not to one read ([UdsClient.enterExtendedSession]): a scan hands each
 * unit back in the default session, and the session does the same when live data or the mileage check ends.
 */
abstract class UdsBrandModule(
    private val genericText: GenericDtcText = GenericDtcText.Sae,
) : BrandModule {

    protected abstract fun ecuCatalog(vehicle: VehicleContext): List<EcuDescriptor>

    protected abstract val identificationDids: List<IdentificationDid>

    /** The labels of the identification values a scan can show (each a declared message). */
    val identificationLabels: List<String> get() = identificationDids.map { it.label }

    protected abstract fun dataCatalog(ecu: EcuDescriptor, vehicle: VehicleContext): List<DataItem>

    protected open fun describeManufacturerDtc(ecu: EcuDescriptor, code: String, failureType: Int?): String? = null

    /** Status masks tried in order for 0x19 0x02; the next one is tried when an ECU rejects the mask. */
    protected open fun dtcStatusMasks(ecu: EcuDescriptor): List<Int> = listOf(0xFF, 0x2F, 0x0C)

    /** DID read to detect presence; its value is reused for identification when it is in the list. */
    protected open val probeDid: Int = 0xF187

    /** Short timeout for the presence probe, so absent ECUs cost little. */
    protected open val probeTimeoutMs: Long = 500

    /** Wait for a search candidate's answer: one adapter timeout at its shortest (ATST 32, 200 ms). */
    protected open val searchTimeoutMs: Long = 200

    override suspend fun searchScan(ecu: EcuDescriptor, uds: UdsClient): EcuReport? {
        if (ecu.protocol != EcuProtocol.UDS) return null
        val probe = (uds as? UdsTimeoutAdjustable)?.withTimeout(searchTimeoutMs) ?: uds
        if (!answersTesterPresent(probe, ecu.address)) return null
        return scan(ecu, uds)
    }

    /** Text attached to an ECU that did not answer (e.g. "this car may use another protocol"). */
    protected open fun absentNote(ecu: EcuDescriptor): String? = null

    /**
     * Hook for observations across a whole scan (e.g. "only the engine answered: the car probably uses a
     * protocol this adapter cannot reach"). The session or UI calls it with every report of the scan.
     */
    override fun scanNotes(vehicle: VehicleContext, reports: List<EcuReport>): List<String> = emptyList()

    final override fun ecus(vehicle: VehicleContext): List<EcuDescriptor> = ecuCatalog(vehicle)

    final override fun dataItems(ecu: EcuDescriptor, vehicle: VehicleContext): List<DataItem> = dataCatalog(ecu, vehicle)

    override fun describeDtc(ecu: EcuDescriptor, code: String, failureType: Int?): String? {
        val base = describeManufacturerDtc(ecu, code, failureType) ?: genericText.describe(code)
        val ft = failureType?.takeIf { it != 0 }?.let(FailureTypes::describe)
        return listOfNotNull(base, ft).joinToString(" — ").ifEmpty { null }
    }

    override suspend fun scan(ecu: EcuDescriptor, uds: UdsClient): EcuReport {
        if (ecu.protocol != EcuProtocol.UDS) {
            return EcuReport(ecu, present = false, error = CoreMessages.UNSUPPORTED_PROTOCOL.text(ecu.protocol))
        }
        val address = ecu.address
        val probe = (uds as? UdsTimeoutAdjustable)?.withTimeout(probeTimeoutMs) ?: uds
        var probeDenied = false
        val probed: ByteArray? = try {
            probe.readDataByIdentifier(address, probeDid)
        } catch (e: NegativeResponseException) {
            probeDenied = e.nrc in ACCESS_DENIED_NRCS
            null // it answered, so it is there
        } catch (e: NoResponseException) {
            // Silent to the quick probe. A unit behind a gateway can be slower than the adapter's adaptive timing
            // allows after quick answers of the engine: it is asked once more with the adapter at its most patient
            // before it counts as absent.
            val patient = (uds as? UdsTimeoutAdjustable)?.patiently()
            if (!answersTesterPresent(probe, address) && (patient == null || !answersTesterPresent(patient, address))) {
                return EcuReport(ecu, present = false, error = absentNote(ecu))
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: BusUnavailableException) {
            // The bus of this unit is not there or not reachable: the unit was not asked, which is not a failure.
            return EcuReport(ecu, present = false, error = e.message)
        } catch (e: Exception) {
            return EcuReport(ecu, present = false, error = CoreMessages.PROBE_FAILED.text(e.message))
        }

        val state = ScanState(uds, address)
        val errors = mutableListOf<String>()
        val identification = try {
            readIdentification(state, probed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errors += CoreMessages.IDENTIFICATION_FAILED.text(e.message)
            emptyList()
        }
        var dtcError: String? = null
        val faults = try {
            readDtcs(ecu, state)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            dtcError = e.message ?: e::class.simpleName
            errors += CoreMessages.DTC_READ_FAILED.text(e.message)
            FaultRead(FaultMemory.UDS, emptyList())
        }
        if (state.extended) {
            try { uds.leaveExtendedSession(address) } catch (e: CancellationException) { throw e } catch (_: Exception) {}
        }
        return EcuReport(
            ecu, present = true, identification = identification, dtcs = faults.dtcs,
            error = errors.joinToString("; ").ifEmpty { null },
            errors = errors,
            accessDenied = probeDenied || state.accessDenied,
            dtcError = dtcError,
            faultMemory = faults.memory,
            memoryRecords = faults.records,
        )
    }

    override suspend fun readData(ecu: EcuDescriptor, item: DataItem, uds: UdsClient): LiveValue? {
        if (item.service != DataServices.READ_DATA_BY_IDENTIFIER && item.service != DataServices.READ_DATA_BY_LOCAL_IDENTIFIER) {
            return null // a service this module does not send
        }
        val state = ScanState(uds, ecu.address)
        if ((item as? ScaledDataItem)?.requiredSession == UdsSession.EXTENDED.id) state.enterExtended(SessionReason.DECLARED_BY_TABLE)
        return try {
            val data = state.withSessionFallback {
                when (item.service) {
                    DataServices.READ_DATA_BY_LOCAL_IDENTIFIER -> uds.readDataByLocalIdentifier(ecu.address, item.did)
                    else -> uds.readDataByIdentifier(ecu.address, item.did)
                }
            }
            item.decode(data).copy(ecu = "${ecu.code} ${ecu.name}")
        } catch (e: NegativeResponseException) {
            null
        } catch (e: NoResponseException) {
            null
        } catch (e: IllegalArgumentException) {
            null // answer shorter than the signal layout: wrong variant for this car
        } catch (e: io.carreader.core.uds.UdsProtocolException) {
            null
        } catch (e: io.carreader.core.link.LinkException) {
            null
        }
    }

    private suspend fun answersTesterPresent(uds: UdsClient, address: EcuAddress): Boolean = try {
        uds.testerPresent(address)
        true
    } catch (e: NegativeResponseException) {
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    private suspend fun readIdentification(state: ScanState, probed: ByteArray?): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for (id in identificationDids) {
            val data = if (id.did == probeDid && probed != null) probed else try {
                // Not recorded as an access refusal: units often lock single identification DIDs (VIN, serial).
                state.withSessionFallback(recordRefusal = false) { state.uds.readDataByIdentifier(state.address, id.did) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null // one bad answer must not drop the identification values already read
            }
            val text = data?.let { decodeIdentification(it, id.format) }
            if (!text.isNullOrEmpty()) out += id.label to text
        }
        return out
    }

    /** [dtcs] are the faults to show; [records] is everything the unit returned, with the status as sent. */
    private class FaultRead(val memory: FaultMemory, val dtcs: List<Dtc>, val records: List<Dtc> = dtcs)

    private suspend fun readDtcs(ecu: EcuDescriptor, state: ScanState): FaultRead {
        val masks = dtcStatusMasks(ecu).ifEmpty { listOf(0xFF) }
        var lastError: NegativeResponseException? = null
        for (mask in masks) {
            val records: List<UdsDtcRecord> = try {
                state.withSessionFallback { state.uds.readDtcsByStatus(state.address, mask) }
            } catch (e: NegativeResponseException) {
                if (e.nrc == NRC_OUT_OF_RANGE || e.nrc == NRC_INVALID_FORMAT) { lastError = e; continue }
                // The unit does not know the UDS service at all: it speaks KWP2000 (units of the 2000s kept it
                // on CAN). Its own answer says so, so it is asked the KWP2000 way.
                if (e.nrc == NRC_SERVICE_NOT_SUPPORTED) return readKwpDtcs(ecu, state, e)
                throw e
            }
            // Report only records with a fault bit (testFailed, ...ThisCycle, pending, confirmed, ...SinceLastClear):
            // many ECUs list every supported DTC as "not yet tested" (0x50) after a clear.
            return FaultRead(
                FaultMemory.UDS,
                dtcs = records.filter { it.status and mask and FAULT_BITS != 0 }.map { toDtc(ecu, it) },
                records = records.map { toDtc(ecu, it).copy(statusByte = it.rawStatus) },
            )
        }
        throw lastError ?: IllegalStateException("No status mask accepted")
    }

    /**
     * KWP2000 fault memory (service 0x18). The codes are shown; the KWP2000 status byte has another layout than
     * the UDS one and is not interpreted, so these faults carry no state. When the unit refuses this service too,
     * the UDS refusal [udsRefusal] is what the report shows.
     */
    private suspend fun readKwpDtcs(ecu: EcuDescriptor, state: ScanState, udsRefusal: NegativeResponseException): FaultRead {
        val records = try {
            state.uds.readKwpDtcs(state.address)
        } catch (e: NegativeResponseException) {
            throw udsRefusal
        }
        val dtcs = records.map { record ->
            val code = DtcCodec.format(record.dtc)
            Dtc(code = code, source = DtcSource.ECU, description = describeDtc(ecu, code, null), ecu = "${ecu.code} ${ecu.name}")
        }
        return FaultRead(FaultMemory.KWP2000, dtcs)
    }

    private fun toDtc(ecu: EcuDescriptor, record: UdsDtcRecord): Dtc {
        val code = DtcCodec.formatUds(record.dtc)
        return Dtc(
            code = code,
            source = DtcSource.ECU,
            description = describeDtc(ecu, code, record.failureType),
            failureType = record.failureType,
            statusByte = record.status,
            ecu = "${ecu.code} ${ecu.name}",
        )
    }

    /** Session bookkeeping for one ECU: switches to the extended session at most once, on refusal. */
    private class ScanState(val uds: UdsClient, val address: EcuAddress) {
        var extended = false
            private set
        private var extendedFailed = false
        /** An access-control refusal (0x33 / 0x34) of the DTC read was seen on this unit. */
        var accessDenied = false
            private set

        suspend fun enterExtended(reason: SessionReason): Boolean {
            if (extended) return true
            if (extendedFailed) return false
            return try {
                uds.enterExtendedSession(address, reason)
                extended = true
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                extendedFailed = true
                false
            }
        }

        suspend fun <T> withSessionFallback(recordRefusal: Boolean = true, block: suspend () -> T): T = try {
            try {
                block()
            } catch (e: NegativeResponseException) {
                if (!extended && e.nrc in SESSION_NRCS && enterExtended(SessionReason.REQUESTED_BY_UNIT)) block() else throw e
            }
        } catch (e: NegativeResponseException) {
            if (recordRefusal && e.nrc in ACCESS_DENIED_NRCS) accessDenied = true
            throw e
        }
    }

    companion object {
        private const val NRC_SERVICE_NOT_SUPPORTED = 0x11
        private const val NRC_INVALID_FORMAT = 0x13
        private const val NRC_OUT_OF_RANGE = 0x31
        /**
         * serviceNotSupportedInActiveSession and subFunctionNotSupportedInActiveSession: the only answers by which a
         * unit says that another session is needed.
         */
        private val SESSION_NRCS = setOf(0x7F, 0x7E)

        /** ISO 14229-1 securityAccessDenied (0x33) and authenticationRequired (0x34, 2020 edition). */
        val ACCESS_DENIED_NRCS: Set<Int> = setOf(0x33, 0x34)

        /** ASCII when printable (padding 0x00/0x20/0xFF trimmed), otherwise hex. */
        fun decodeIdentification(data: ByteArray, format: IdFormat): String {
            if (format == IdFormat.HEX) return data.toHex("")
            val trimmed = data.dropWhile { isPad(it) }.dropLastWhile { isPad(it) }.toByteArray()
            if (trimmed.isEmpty()) return ""
            val printable = trimmed.all { (it.toInt() and 0xFF) in 0x20..0x7E }
            return if (printable) trimmed.decodeToString().trim() else data.toHex()
        }

        private fun isPad(b: Byte): Boolean = b.toInt() and 0xFF in setOf(0x00, 0x20, 0xFF)
    }
}

/** ISO 14229 DTC status bits that mean a fault was seen: 0x01, 0x02, 0x04, 0x08, 0x20. */
internal const val FAULT_BITS = 0x2F

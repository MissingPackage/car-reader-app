package io.carreader.core.session

import io.carreader.core.brand.BrandModule
import io.carreader.core.brand.DataItem
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.EcuReport
import io.carreader.core.brand.VehicleContext
import io.carreader.core.coding.CodingBackup
import io.carreader.core.coding.CodingSnapshot
import io.carreader.core.history.VehicleHistory
import io.carreader.core.link.AdapterInfo
import io.carreader.core.link.BusProtocol
import io.carreader.core.mileage.CounterReading
import io.carreader.core.obd2.Dtc
import io.carreader.core.obd2.DtcSource
import io.carreader.core.obd2.FreezeFrame
import io.carreader.core.obd2.LiveValue
import io.carreader.core.obd2.PidDefinition
import io.carreader.core.obd2.ReadinessReport
import io.carreader.core.obd2.VehicleIdentification
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow

sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data class Connecting(val step: String) : ConnectionState
    data class Connected(val adapter: AdapterInfo, val protocol: BusProtocol?) : ConnectionState
    data class Failed(val reason: String) : ConnectionState
}

/** Summary shown on the home screen after connect. */
data class VehicleSummary(
    val identification: VehicleIdentification,
    val context: VehicleContext,
    val brand: BrandModule?,
    val batteryVoltage: Double?,
    /** How [brand] was chosen. */
    val brandChoice: BrandChoice = if (brand == null) BrandChoice.NONE else BrandChoice.BY_VIN,
    /**
     * False when no vehicle bus answered the protocol search (ignition off, or the car not reachable): nothing
     * else was asked, and [VehicleSession.identify] can be called again once the ignition is on.
     */
    val busFound: Boolean = true,
)

/** How the brand module of a [VehicleSummary] was chosen. */
enum class BrandChoice {
    /** No module serves the car. */
    NONE,

    /** From the VIN (or the module was forced when the session was made). */
    BY_VIN,

    /** No VIN could be read: assumed from what the bus showed ([io.carreader.core.brand.BrandModule.likelyWithoutVin]). */
    ASSUMED,

    /** Chosen by the user ([VehicleSession.chooseBrand]). */
    BY_USER,
}

/**
 * Application facade: the only API the UI uses. It composes the link, the OBD-II port, the UDS client,
 * the brand registry and the WriteGuard. One instance per connection.
 */
interface VehicleSession {
    val state: StateFlow<ConnectionState>

    suspend fun connect(): ConnectionState

    suspend fun disconnect()

    /** VIN, brand detection, battery voltage. */
    suspend fun identify(): VehicleSummary

    /** The brand modules this session can use, for a user who chooses one ([chooseBrand]). */
    val availableBrands: List<BrandModule> get() = emptyList()

    /**
     * Uses the brand module [brandId] for this car (null: none, standard OBD-II only), when the VIN does not tell
     * it. Returns the updated summary; scans and data started afterwards use that module.
     */
    suspend fun chooseBrand(brandId: String?): VehicleSummary = identify()

    // Phase 1: standard OBD-II
    suspend fun supportedPids(): List<PidDefinition>
    fun liveData(pids: List<PidDefinition>, periodMs: Long = 500): Flow<List<LiveValue>>
    suspend fun readDtcs(source: DtcSource): List<Dtc>
    suspend fun readAllEmissionDtcs(): List<Dtc>
    suspend fun readiness(): ReadinessReport?
    suspend fun freezeFrame(): FreezeFrame?
    /** Guarded. Throws GuardDenied when blocked. */
    suspend fun clearEmissionDtcs(): Boolean

    // Phase 2: brand modules
    /** Probes every ECU the brand knows, emitting a report per ECU as it completes. */
    fun scanEcus(): Flow<EcuReport>
    /** Notes about a completed scan from the brand module (e.g. unsupported transport). */
    fun scanNotes(reports: List<EcuReport>): List<String> = emptyList()
    fun brandDataItems(ecu: EcuDescriptor): List<DataItem>
    suspend fun readBrandData(ecu: EcuDescriptor, items: List<DataItem>): List<LiveValue>
    /** Guarded. Throws GuardDenied when blocked. */
    suspend fun clearEcuDtcs(ecu: EcuDescriptor)

    // Mileage check (read only)
    /** How many counters [readCounters] will report, for progress. */
    suspend fun counterCount(): Int = 0
    /**
     * Reads every mileage and operating-time counter known for this car (standard OBD-II plus the brand's
     * catalog), emitting one reading per counter and answering unit. Read services only.
     */
    fun readCounters(): Flow<CounterReading> = emptyFlow()
    /** The brand's notes on counters it cannot read (English). */
    fun counterNotes(): List<String> = emptyList()

    // Long coding (phase 3: limited, reversible writes through the WriteGuard)
    /** Whether the brand can read the coding of [ecu]; the screen offers coding only then. */
    fun codingSupported(ecu: EcuDescriptor): Boolean = false

    /** Reads the unit's identity and long coding, and the brand's named settings for it. Read services only. */
    suspend fun readCoding(ecu: EcuDescriptor): CodingSnapshot = throw UnsupportedOperationException()

    /**
     * Guarded. Writes [planned] to the unit whose coding was [snapshot]. Before anything is sent, the coding is read
     * again (it must still be [CodingSnapshot.coding]) and saved as a [CodingBackup]; after the write it is read back
     * and compared. Throws GuardDenied when blocked, [io.carreader.core.coding.CodingVerifyException] when the unit
     * reads back another coding. Returns the coding the unit holds afterwards.
     */
    suspend fun writeCoding(snapshot: CodingSnapshot, planned: ByteArray): ByteArray = throw UnsupportedOperationException()

    /** The saved codings of [ecu] on this car, oldest first: the first one is the coding before the first change. */
    suspend fun codingBackups(ecu: EcuDescriptor): List<CodingBackup> = emptyList()

    /** Guarded. Puts [backup] back, with the same protections as [writeCoding] (the coding replaced is saved too). */
    suspend fun restoreCoding(snapshot: CodingSnapshot, backup: CodingBackup): ByteArray = throw UnsupportedOperationException()

    // Vehicle history (read only)
    /**
     * Reads the car's past: the stored records (mileage, date) of every fault in [reports] (a module scan), the
     * brand's crash counters and service resets, and the dated mileages in order. [currentKm] is today's mileage
     * from a confirmed value (the mileage check's reference), used to find the mileage in the stored records.
     */
    suspend fun readHistory(reports: List<EcuReport>, currentKm: Double?): VehicleHistory = VehicleHistory.EMPTY
}

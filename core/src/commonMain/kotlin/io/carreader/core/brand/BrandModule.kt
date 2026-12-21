package io.carreader.core.brand

import io.carreader.core.coding.CodingMessages
import io.carreader.core.coding.LongCodingProtocol
import io.carreader.core.link.BusActivity
import io.carreader.core.link.CanBus
import io.carreader.core.link.EcuAddress
import io.carreader.core.history.HistoryCatalog
import io.carreader.core.mileage.CounterCatalog
import io.carreader.core.obd2.Dtc
import io.carreader.core.obd2.LiveValue
import io.carreader.core.text.CoreMessages
import io.carreader.core.text.MessageCatalog
import io.carreader.core.text.MessageSet
import io.carreader.core.uds.UdsClient
import io.carreader.core.vin.Manufacturer
import io.carreader.core.vin.Vin
import io.carreader.core.vin.VinModelYear

/** What we know about the car when choosing and driving a brand module. */
data class VehicleContext(
    val vin: Vin?,
    val manufacturer: Manufacturer?,
    /**
     * Model year, when the VIN carries it for this manufacturer ([BrandModule.vinCarriesModelYear]); null when not
     * known. Brand modules use it to apply the model-year filters of their tables.
     */
    val modelYear: Int? = null,
    val canBus: Boolean,
    /** The diagnostic bus uses 29-bit CAN identifiers (ISO 15765-4 protocols 7 and 9). */
    val extendedCan: Boolean = false,
    /** CAN buses the adapter can reach: units on other buses are not probed. */
    val adapterBuses: Set<CanBus> = setOf(CanBus.HS_CAN),
    /**
     * What a short, silent listen on the diagnostic bus (pins 6/14) showed at connection: frames arriving unasked
     * mean the connector sits on a production bus, silence means it is behind a gateway. Null when the adapter
     * cannot listen or the bus is not CAN. Brand modules use it to decide which request ids are safe to send.
     */
    val obdBus: BusActivity? = null,
    /** The measurement of the bus on pins 3/11, once the driver has taken it (see [CanBus.SECOND_CAN]). */
    val secondBus: BusActivity? = null,
    /** CAN ids of the units that answered OBD-II (7E8, 18DAF110...). */
    val obdResponders: Set<Int> = emptySet(),
) {
    /** The diagnostic connector is known to sit behind a gateway: no unasked traffic was heard on pins 6/14. */
    val obdBusIsolated: Boolean get() = obdBus?.quiet == true
}

enum class EcuProtocol { UDS, KWP2000 }

/**
 * A control unit a brand module knows how to reach. [code] is the brand's own address label (VAG "01").
 *
 * [obdResponseId] is the id the same unit answers legislated OBD-II requests with, where the brand reaches it on
 * other ids (ISO 15765-4 gives 7E8 to the engine control unit and 7E9 to the transmission). The mileage check
 * needs it so that one unit read both ways is one witness, not two.
 */
data class EcuDescriptor(
    val code: String,
    val name: String,
    val address: EcuAddress,
    val protocol: EcuProtocol = EcuProtocol.UDS,
    val obdResponseId: Int? = null,
)

/** Read services a [DataItem] can use. Both only read: they are on the WriteGuard read-only allow-list. */
object DataServices {
    /** UDS ReadDataByIdentifier: 2-byte identifier. */
    const val READ_DATA_BY_IDENTIFIER = 0x22

    /** KWP2000 ReadDataByLocalIdentifier, still used on CAN by Toyota: 1-byte identifier. */
    const val READ_DATA_BY_LOCAL_IDENTIFIER = 0x21
}

/**
 * A brand-specific measurement: [did] read with [service] (UDS 0x22 by default, KWP2000 0x21 for 1-byte local
 * identifiers), the answer after the identifier echo decoded by [decode].
 */
interface DataItem {
    val key: String
    val name: String
    val unit: String
    val did: Int
    val service: Int get() = DataServices.READ_DATA_BY_IDENTIFIER
    fun decode(data: ByteArray): LiveValue

    /** How well the table row behind this item is known to describe the connected car. */
    val fit: DataFit get() = DataFit.MATCHED

    /** The model whose table the row comes from ("Toyota Camry"), for the texts of [fit]; null when there is none. */
    val origin: String? get() = null
}

/**
 * How well a table row is known to describe the connected car. Community tables are written per model and model
 * year, and the app often knows neither: a row decoded for another model can show a plausible, wrong number, so
 * every item says where it stands and the UI lists the unverified ones apart.
 */
enum class DataFit {
    /** From the table of this car's model, and not marked unverified for its model year. */
    MATCHED,

    /** The model is not known, but two or more model tables of the brand define the value identically and none differently. */
    COMMON,

    /** The model is not known and only one model's table has the value ([DataItem.origin]). */
    SINGLE_MODEL,

    /** The model is not known and the brand's tables decode these bits differently: at most one variant is right. */
    MODEL_CONFLICT,

    /** The source marks the row as not verified for this car's model year. */
    YEAR_UNVERIFIED,

    /** The row applies to, or is verified for, some model years only, and this car's model year is not known. */
    YEAR_UNKNOWN,

    /**
     * No table describes the value: its place and scaling were found on this car by measurement, the same
     * identifier read live giving what the car shows now (see [io.carreader.core.history.FieldIdentifier]).
     */
    MEASURED,
    ;

    /** The row can be shown as a value of this car without a caveat. */
    val verified: Boolean get() = this == MATCHED || this == COMMON || this == MEASURED
}

/** Result of interrogating one ECU. */
data class EcuReport(
    val ecu: EcuDescriptor,
    val present: Boolean,
    val identification: List<Pair<String, String>> = emptyList(),
    val dtcs: List<Dtc> = emptyList(),
    val error: String? = null,
    /**
     * The unit refused its presence probe or its DTC read with an access-control negative response (0x33
     * securityAccessDenied or 0x34 authenticationRequired): typical of a secure gateway. Refusals of single
     * identification DIDs do not count (units often lock the VIN or serial); the probe DID does, because it is
     * the first request a unit gets and a gateway that blocks the unit refuses it. See [SecureGatewayCheck].
     */
    val accessDenied: Boolean = false,
    /** Why the fault memory could not be read, when it could not: [dtcs] is then empty without meaning "no faults". */
    val dtcError: String? = null,
    /** Which fault memory service the unit answered; a KWP2000 memory is read, never cleared. */
    val faultMemory: FaultMemory = FaultMemory.UDS,
    /** What went wrong while reading the unit, one message each; [error] is the same joined for logs. */
    val errors: List<String> = listOfNotNull(error),
    /**
     * Every record the unit returned from its fault memory, with the status byte as it sent it: also the ones that
     * are not shown as faults ([dtcs] leaves out "not tested yet" entries and status bits the unit says it does
     * not implement). A clear erases all of them, so this is what is saved before one.
     */
    val memoryRecords: List<Dtc> = dtcs,
)

/** A third-party data set bundled in a brand module: its name, where it was taken from, and at which revision. */
data class DataSource(val name: String, val url: String) {
    /** The commit the copy was taken at, when the address names one (".../blob/<commit>/..."). */
    val revision: String? get() = url.substringAfter("/blob/", "").substringBefore('/').ifEmpty { null }
}

/** The service a unit gives its fault memory with. */
enum class FaultMemory {
    /** ISO 14229 ReadDTCInformation (0x19): 3-byte codes with the UDS status byte. */
    UDS,

    /** ISO 14230 ReadDiagnosticTroubleCodesByStatus (0x18): 2-byte codes, status not interpreted. */
    KWP2000,
}

/**
 * Port: everything brand-specific. A new brand = a new implementation (usually extending [UdsBrandModule]),
 * registered in [BrandRegistry]. Brand modules never write by themselves: mutations go through the session and
 * WriteGuard (a [LongCodingProtocol] says how to write a coding; the session decides when, inside the guard).
 */
interface BrandModule {
    val id: String
    val displayName: String

    /** The texts this module shows to people (notes, unit names), with their codes, for an interface to translate. */
    val messages: MessageSet get() = MessageSet.None

    /** The third-party tables this module is built from, for the attribution an application must show. */
    val dataSources: List<DataSource> get() = emptyList()

    fun supports(vehicle: VehicleContext): Boolean

    /**
     * For a car whose VIN could not be read at all: whether what the bus shows ([VehicleContext.extendedCan],
     * [VehicleContext.obdResponders]) makes this brand the likely one. The session then uses this module, says the
     * brand was assumed, and lets the user choose another. Only a module whose requests are safe on a car of
     * another brand may claim one this way. False by default.
     */
    fun likelyWithoutVin(vehicle: VehicleContext): Boolean = false

    /**
     * Whether position 10 of [vin] is the model year for this brand. True by default only for North American
     * VINs, where the law requires it; a brand whose VINs carry it everywhere overrides this.
     */
    fun vinCarriesModelYear(vin: Vin): Boolean = VinModelYear.northAmerican(vin)

    /** ECUs to probe for this vehicle, most important first. */
    fun ecus(vehicle: VehicleContext): List<EcuDescriptor>

    /** Probe one ECU: presence, identification, DTCs. Never throws for an absent ECU: returns present=false. */
    suspend fun scan(ecu: EcuDescriptor, uds: UdsClient): EcuReport

    /**
     * Addresses to search after [ecus]: the brand's diagnostic id range, so units its catalog does not list are
     * found by asking the car instead of being assumed absent. Ids of [ecus] are skipped by the caller.
     */
    fun searchCandidates(vehicle: VehicleContext): List<EcuDescriptor> = emptyList()

    /**
     * One quick probe of a search candidate; the full [scan] only when the unit answers. Null when it stayed
     * silent: a candidate is a guess, so its silence is not reported.
     */
    suspend fun searchScan(ecu: EcuDescriptor, uds: UdsClient): EcuReport? = null

    /** Brand measurements available on [ecu]. */
    fun dataItems(ecu: EcuDescriptor, vehicle: VehicleContext): List<DataItem>

    suspend fun readData(ecu: EcuDescriptor, item: DataItem, uds: UdsClient): LiveValue?

    /** Text for a manufacturer code, null when unknown. */
    fun describeDtc(ecu: EcuDescriptor, code: String, failureType: Int?): String?

    /** Notes about a whole scan (e.g. "this car probably uses VW TP2.0, not supported yet"). */
    fun scanNotes(vehicle: VehicleContext, reports: List<EcuReport>): List<String> = emptyList()

    /** Mileage and operating-time counters of this brand, for the mileage check; null when it knows none. */
    val counterCatalog: CounterCatalog? get() = null

    /** How this brand reads and writes the long coding of its units; null when it does not. */
    val longCoding: LongCodingProtocol? get() = null

    /** What this brand can read about the car's past (crash counters, service resets); null when it knows nothing. */
    val historyCatalog: HistoryCatalog? get() = null
}

/** Holds every brand module; the session asks it which one fits the connected car. */
class BrandRegistry(private val modules: List<BrandModule>) {
    fun all(): List<BrandModule> = modules
    fun forVehicle(vehicle: VehicleContext): BrandModule? = modules.firstOrNull { it.supports(vehicle) }

    /** The one module that finds a car without a VIN likely to be its own ([BrandModule.likelyWithoutVin]); null when none or several do. */
    fun likelyWithoutVin(vehicle: VehicleContext): BrandModule? =
        if (vehicle.vin != null) null else modules.filter { it.likelyWithoutVin(vehicle) }.singleOrNull()
    fun byId(id: String): BrandModule? = modules.firstOrNull { it.id == id }

    /** Every message the core and these brand modules can show, plus the [more] sets of the application itself. */
    fun messages(vararg more: MessageSet): MessageCatalog =
        MessageCatalog(listOf(CoreMessages, CodingMessages) + modules.map { it.messages } + more)
}

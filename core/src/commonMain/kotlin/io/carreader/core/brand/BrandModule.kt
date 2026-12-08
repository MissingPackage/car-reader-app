package io.carreader.core.brand

import io.carreader.core.link.BusActivity
import io.carreader.core.link.CanBus
import io.carreader.core.link.EcuAddress
import io.carreader.core.mileage.CounterCatalog
import io.carreader.core.obd2.Dtc
import io.carreader.core.obd2.LiveValue
import io.carreader.core.uds.UdsClient
import io.carreader.core.vin.Manufacturer
import io.carreader.core.vin.Vin

/** What we know about the car when choosing and driving a brand module. */
data class VehicleContext(
    val vin: Vin?,
    val manufacturer: Manufacturer?,
    /** Model year if known (user input or decoded); brand modules may pick variants with it. */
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
) {
    /** The diagnostic connector is known to sit behind a gateway: no unasked traffic was heard on pins 6/14. */
    val obdBusIsolated: Boolean get() = obdBus?.quiet == true
}

enum class EcuProtocol { UDS, KWP2000 }

/** A control unit a brand module knows how to reach. [code] is the brand's own address label (VAG "01"). */
data class EcuDescriptor(
    val code: String,
    val name: String,
    val address: EcuAddress,
    val protocol: EcuProtocol = EcuProtocol.UDS,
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
)

/**
 * Port: everything brand-specific. A new brand = a new implementation (usually extending [UdsBrandModule]),
 * registered in [BrandRegistry]. Brand modules never write: mutations go through the session and WriteGuard.
 */
interface BrandModule {
    val id: String
    val displayName: String

    fun supports(vehicle: VehicleContext): Boolean

    /** ECUs to probe for this vehicle, most important first. */
    fun ecus(vehicle: VehicleContext): List<EcuDescriptor>

    /** Probe one ECU: presence, identification, DTCs. Never throws for an absent ECU: returns present=false. */
    suspend fun scan(ecu: EcuDescriptor, uds: UdsClient): EcuReport

    /** Brand measurements available on [ecu]. */
    fun dataItems(ecu: EcuDescriptor, vehicle: VehicleContext): List<DataItem>

    suspend fun readData(ecu: EcuDescriptor, item: DataItem, uds: UdsClient): LiveValue?

    /** Text for a manufacturer code, null when unknown. */
    fun describeDtc(ecu: EcuDescriptor, code: String, failureType: Int?): String?

    /** Notes about a whole scan (e.g. "this car probably uses VW TP2.0, not supported yet"). */
    fun scanNotes(vehicle: VehicleContext, reports: List<EcuReport>): List<String> = emptyList()

    /** Mileage and operating-time counters of this brand, for the mileage check; null when it knows none. */
    val counterCatalog: CounterCatalog? get() = null
}

/** Holds every brand module; the session asks it which one fits the connected car. */
class BrandRegistry(private val modules: List<BrandModule>) {
    fun all(): List<BrandModule> = modules
    fun forVehicle(vehicle: VehicleContext): BrandModule? = modules.firstOrNull { it.supports(vehicle) }
    fun byId(id: String): BrandModule? = modules.firstOrNull { it.id == id }
}

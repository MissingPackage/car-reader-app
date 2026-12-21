package io.carreader.app.session

import io.carreader.brands.vag.VagCodingCatalog
import io.carreader.core.coding.CodingBackup
import io.carreader.core.coding.CodingBackupStore
import io.carreader.core.coding.CodingChangedException
import io.carreader.core.coding.CodingDiff
import io.carreader.core.coding.CodingMessages
import io.carreader.core.coding.CodingRules
import io.carreader.core.coding.CodingSnapshot
import io.carreader.core.coding.UnitIdentity
import io.carreader.core.guard.GuardDenied
import io.carreader.core.util.hexToBytes
import io.carreader.app.transport.TransportMessages
import io.carreader.core.brand.BrandModule
import io.carreader.core.brand.DataItem
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.EcuReport
import io.carreader.core.brand.VehicleContext
import io.carreader.core.guard.AuditLog
import io.carreader.core.guard.ConfirmationPort
import io.carreader.core.guard.GuardContext
import io.carreader.core.guard.GuardPolicy
import io.carreader.core.guard.MutationKind
import io.carreader.core.guard.MutationRequest
import io.carreader.core.guard.StandardChecks
import io.carreader.core.guard.WriteGuard
import io.carreader.core.link.AdapterChip
import io.carreader.core.link.AdapterInfo
import io.carreader.core.link.BusProtocol
import io.carreader.core.link.EcuAddress
import io.carreader.core.obd2.Dtc
import io.carreader.core.obd2.DtcSource
import io.carreader.core.obd2.FreezeFrame
import io.carreader.core.obd2.LiveValue
import io.carreader.core.obd2.MonitorStatus
import io.carreader.core.obd2.PidDefinition
import io.carreader.core.obd2.ReadinessReport
import io.carreader.core.obd2.VehicleIdentification
import io.carreader.core.session.ConnectionState
import io.carreader.core.session.VehicleSession
import io.carreader.core.session.VehicleSummary
import io.carreader.core.mileage.CounterReader
import io.carreader.core.mileage.CounterReading
import io.carreader.core.mileage.CounterSource
import io.carreader.core.mileage.ReadingStatus
import io.carreader.core.mileage.StandardCounters
import io.carreader.core.text.CoreMessages
import io.carreader.core.uds.UdsClient
import io.carreader.brands.vag.VagBrandModule
import io.carreader.core.vin.Manufacturer
import io.carreader.core.vin.Vin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * In-app fake [VehicleSession]: a VW Passat B8 with canned data. Used by Compose previews, JVM tests, and as the
 * stand-in until the real session is wired in [SessionFactory]. Mutations run through a real [WriteGuard] so
 * the settings switch, the checks and the confirmation dialog behave as they will on a car.
 */
class PreviewVehicleSession(
    private val transportDescription: String = "Preview adapter",
    policy: GuardPolicy = GuardPolicy.Disabled,
    confirmation: ConfirmationPort = ConfirmationPort { _, _ -> false },
    audit: AuditLog = AuditLog { },
    private val clock: () -> Long = { 0L },
    private val stepDelayMs: Long = 0L,
    private val failConnectWith: String? = null,
) : VehicleSession {
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val guard = WriteGuard(policy, StandardChecks.all(), confirmation, audit, clock)
    private var storedDtcs = sampleStored
    private val ecuDtcs = sampleEcuDtcs.toMutableMap()
    private var tick = 0

    val adapter = AdapterInfo(
        identity = "Preview adapter",
        firmware = "1.0",
        chip = AdapterChip.SIMULATOR,
        supportsStCommands = false,
        supportsVoltage = true,
        supportsHeaders = true,
        certified = false,
    )

    private val guardContext = object : GuardContext {
        override val adapter: AdapterInfo get() = this@PreviewVehicleSession.adapter
        override val busProtocol: BusProtocol = BusProtocol.CAN_11_500
        override suspend fun vehicleSpeedKmh(): Int = 0
        override suspend fun engineRpm(): Int = 0
        override suspend fun batteryVoltage(): Double = 12.4
    }

    override suspend fun connect(): ConnectionState {
        for (step in listOf("Opening $transportDescription", "Resetting adapter", "Searching protocol")) {
            _state.value = ConnectionState.Connecting(step)
            delay(stepDelayMs)
        }
        val result = if (failConnectWith != null) {
            ConnectionState.Failed(failConnectWith)
        } else {
            ConnectionState.Connected(adapter, BusProtocol.CAN_11_500)
        }
        _state.value = result
        return result
    }

    override suspend fun disconnect() {
        _state.value = ConnectionState.Disconnected
    }

    override suspend fun identify(): VehicleSummary {
        delay(stepDelayMs)
        val vin = Vin.parseOrNull(SAMPLE_VIN)
        return VehicleSummary(
            identification = VehicleIdentification(vin = SAMPLE_VIN, calibrationIds = listOf("04L906026FT"), ecuNames = listOf("ECM-EngineControl")),
            context = VehicleContext(vin, Manufacturer("Volkswagen AG", "Volkswagen", "vag", "Germany"), 2018, canBus = true),
            brand = PreviewBrandModule,
            batteryVoltage = 12.4,
        )
    }

    override suspend fun supportedPids(): List<PidDefinition> = previewPids

    override fun liveData(pids: List<PidDefinition>, periodMs: Long): Flow<List<LiveValue>> = flow {
        while (true) {
            tick++
            emit(pids.map { (it as? PreviewPid)?.sample(tick) ?: it.decode(ByteArray(it.bytes)) })
            delay(periodMs)
        }
    }

    override suspend fun readDtcs(source: DtcSource): List<Dtc> = when (source) {
        DtcSource.STORED -> storedDtcs
        DtcSource.PENDING -> listOf(Dtc("P0420", DtcSource.PENDING, "Catalyst system efficiency below threshold (bank 1)", ecu = "7E8"))
        DtcSource.PERMANENT -> emptyList()
        DtcSource.ECU -> emptyList()
    }

    override suspend fun readAllEmissionDtcs(): List<Dtc> =
        readDtcs(DtcSource.STORED) + readDtcs(DtcSource.PENDING) + readDtcs(DtcSource.PERMANENT)

    override suspend fun readiness(): ReadinessReport = ReadinessReport(
        milOn = storedDtcs.isNotEmpty(),
        storedDtcCount = storedDtcs.size,
        compressionIgnition = true,
        monitors = listOf(
            MonitorStatus(CoreMessages.MONITOR_MISFIRE.text(), supported = true, complete = true),
            MonitorStatus(CoreMessages.MONITOR_FUEL_SYSTEM.text(), supported = true, complete = true),
            MonitorStatus(CoreMessages.MONITOR_COMPONENTS.text(), supported = true, complete = true),
            MonitorStatus(CoreMessages.MONITOR_NMHC_CATALYST.text(), supported = true, complete = false),
            MonitorStatus(CoreMessages.MONITOR_NOX_SCR.text(), supported = true, complete = false),
            MonitorStatus(CoreMessages.MONITOR_BOOST.text(), supported = true, complete = true),
            MonitorStatus(CoreMessages.MONITOR_EXHAUST_SENSOR.text(), supported = true, complete = true),
            MonitorStatus(CoreMessages.MONITOR_PM_FILTER.text(), supported = true, complete = true),
            MonitorStatus(CoreMessages.MONITOR_EGR_VVT.text(), supported = true, complete = true),
            MonitorStatus(CoreMessages.MONITOR_HEATED_CATALYST.text(), supported = false, complete = false),
        ),
    )

    override suspend fun freezeFrame(): FreezeFrame? = storedDtcs.firstOrNull()?.let {
        FreezeFrame(
            frameIndex = 0,
            triggerDtc = it.code,
            values = listOf(
                LiveValue("rpm", "Engine speed", 2150.0, "rpm", "2150 rpm"),
                LiveValue("speed", "Vehicle speed", 64.0, "km/h", "64 km/h"),
                LiveValue("coolant", "Coolant temperature", 88.0, "°C", "88 °C"),
                LiveValue("load", "Calculated engine load", 41.2, "%", "41.2 %"),
            ),
        )
    }

    override suspend fun clearEmissionDtcs(): Boolean {
        val request = MutationRequest(MutationKind.CLEAR_EMISSION_DTC, EcuAddress.OBD_FUNCTIONAL, CoreMessages.TARGET_ALL_EMISSION.text(), CoreMessages.DESC_CLEAR_EMISSION.text())
        return guard.execute(request, guardContext, evidence = { "stored: " + storedDtcs.joinToString(", ") { it.code }.ifEmpty { "none" } }) {
            storedDtcs = emptyList()
            true
        }
    }

    override fun scanEcus(): Flow<EcuReport> = flow {
        for (ecu in previewEcus) {
            delay(stepDelayMs)
            emit(reportFor(ecu))
        }
    }

    private fun reportFor(ecu: EcuDescriptor): EcuReport = when (ecu.code) {
        "44" -> EcuReport(ecu, present = false)
        "5F" -> EcuReport(ecu, present = false, error = TransportMessages.DEMO_NO_RESPONSE.text())
        else -> EcuReport(
            ecu = ecu,
            present = true,
            identification = listOf(
                CoreMessages.ID_PART_NUMBER.text() to "5Q0907530${ecu.code}",
                CoreMessages.ID_SOFTWARE_VERSION.text() to "0${ecu.code}2",
                CoreMessages.ID_HARDWARE_NUMBER.text() to "5Q0907530",
                CoreMessages.ID_SYSTEM_NAME.text() to ecu.name.uppercase(),
            ),
            dtcs = ecuDtcs[ecu.code].orEmpty(),
        )
    }

    override fun brandDataItems(ecu: EcuDescriptor): List<DataItem> = PreviewBrandModule.dataItems(ecu, VehicleContext(null, null, canBus = true))

    override suspend fun readBrandData(ecu: EcuDescriptor, items: List<DataItem>): List<LiveValue> {
        delay(stepDelayMs)
        tick++
        return items.map { it.decode(byteArrayOf((tick % 50).toByte(), 0x10)) }
    }

    override suspend fun clearEcuDtcs(ecu: EcuDescriptor) {
        val request = MutationRequest(MutationKind.CLEAR_ECU_DTC, ecu.address, "${ecu.code} ${ecu.name} (${ecu.address.requestId.toString(16).uppercase()})", CoreMessages.DESC_CLEAR_ECU.text())
        guard.execute(request, guardContext, evidence = { "fault memory: " + ecuDtcs[ecu.code].orEmpty().joinToString(", ") { it.code }.ifEmpty { "none" } }) {
            ecuDtcs.remove(ecu.code)
        }
    }

    // Long coding: the preview Passat's instrument cluster, with the same rules as a real session (emission units refused,
    // the coding saved before every write). The cluster is not a family the VW catalog names, so only the byte editor applies.
    private var clusterCoding = "1D0E18412388CF0500".hexToBytes()
    private val codingBackups = CodingBackupStore.InMemory()
    private val clusterIdentity = UnitIdentity("3G0920751B", "0411", "EV_DashBoardVWMQB37X")

    override fun codingSupported(ecu: EcuDescriptor): Boolean = ecu.code in setOf("17", "01")

    override suspend fun readCoding(ecu: EcuDescriptor): CodingSnapshot {
        delay(stepDelayMs)
        val emission = ecu.address.requestId in CodingRules.EMISSION_UNITS
        val identity = if (emission) UnitIdentity("04L906021DT", "6301", "EV_ECM20TDI01104L906021DT") else clusterIdentity
        val coding = if (emission) "0114000032240800EF00".hexToBytes() else clusterCoding.copyOf()
        return CodingSnapshot(ecu, identity, coding, VagCodingCatalog.catalog.profileFor(identity), if (emission) CodingMessages.REFUSED_EMISSION.text() else null)
    }

    override suspend fun writeCoding(snapshot: CodingSnapshot, planned: ByteArray): ByteArray {
        val ecu = snapshot.ecu
        val request = MutationRequest(
            MutationKind.WRITE_CODING, ecu.address, "${ecu.code} ${ecu.name} (${ecu.address.requestId.toString(16).uppercase()})",
            CodingMessages.DESC_WRITE.text(CodingDiff.describe(snapshot.coding, planned).joinToString("; ")),
            identifiers = setOf(0x0600, 0xF198, 0xF199),
        )
        snapshot.refusal?.let { throw GuardDenied(request, listOf(it)) }
        return guard.execute(request, guardContext, evidence = {
            if (!clusterCoding.contentEquals(snapshot.coding)) throw CodingChangedException(snapshot.coding, clusterCoding)
            CodingBackup(clock(), SAMPLE_VIN, ecu.code, ecu.address.requestId, clusterIdentity, clusterCoding.copyOf(), planned).also { codingBackups.save(it) }.describe()
        }) {
            clusterCoding = planned.copyOf()
            planned
        }
    }

    override suspend fun codingBackups(ecu: EcuDescriptor): List<CodingBackup> = codingBackups.list(SAMPLE_VIN, ecu.address.requestId)

    override suspend fun restoreCoding(snapshot: CodingSnapshot, backup: CodingBackup): ByteArray = writeCoding(snapshot, backup.coding)

    // Mileage: the preview car shows a rolled-back cluster (the same layout as the real VW catalog).
    private val counterContext get() = VehicleContext(Vin.parseOrNull(SAMPLE_VIN), Manufacturer("Volkswagen AG", "Volkswagen", "vag", "Germany"), 2016, canBus = true)
    private val vagCounters = VagBrandModule().counterCatalog
    private fun counterSources(): List<CounterSource> = vagCounters.sources(counterContext) + StandardCounters.sources(counterContext)

    override suspend fun counterCount(): Int = counterSources().size

    override fun readCounters(): Flow<CounterReading> = flow {
        for (source in counterSources()) {
            delay(stepDelayMs)
            val module = source.ecu?.let(CounterReader::moduleLabel) ?: CoreMessages.OBD_MODULE_UNIT.text("7E8")
            val value = sampleCounters[source.id.substringAfter('.').substringAfter("PASSAT_")]
            emit(
                when {
                    source.id == "obd.A6" -> CounterReading(source, CounterReader.OBD_MODULE, null, ReadingStatus.NOT_SUPPORTED)
                    value == null -> CounterReading(source, module, null, ReadingStatus.NOT_RECORDED)
                    else -> CounterReading(source, module, value, ReadingStatus.OK)
                },
            )
        }
    }

    override fun counterNotes(): List<String> = vagCounters.notes(counterContext)

    /** A fixed-value PID for previews; [sample] varies the value over time. */
    class PreviewPid(
        override val pid: Int,
        override val key: String,
        override val name: String,
        override val unit: String,
        private val base: Double,
        private val amplitude: Double,
    ) : PidDefinition {
        override val bytes: Int = 2
        override fun decode(data: ByteArray): LiveValue = value(base)
        fun sample(tick: Int): LiveValue = value(base + amplitude * sin(tick / 3.0 + pid))
        private fun value(v: Double): LiveValue {
            val rounded = (v * 10).roundToInt() / 10.0
            return LiveValue(key, name, rounded, unit, "$rounded $unit", ecu = "7E8")
        }
    }

    private class PreviewDataItem(
        override val key: String,
        override val name: String,
        override val unit: String,
        override val did: Int,
        private val scale: Double,
        private val offset: Double,
    ) : DataItem {
        override fun decode(data: ByteArray): LiveValue {
            val raw = data.firstOrNull()?.toInt()?.and(0xFF) ?: 0
            val v = ((raw * scale + offset) * 10).roundToInt() / 10.0
            return LiveValue(key, name, v, unit, "$v $unit")
        }
    }

    object PreviewBrandModule : BrandModule {
        override val id = "preview"
        override val displayName = "Volkswagen group (preview)"
        override fun supports(vehicle: VehicleContext) = vehicle.manufacturer?.groupId == "vag"
        override fun ecus(vehicle: VehicleContext): List<EcuDescriptor> = previewEcus
        override suspend fun scan(ecu: EcuDescriptor, uds: UdsClient) = EcuReport(ecu, present = false)
        override fun dataItems(ecu: EcuDescriptor, vehicle: VehicleContext): List<DataItem> = when (ecu.code) {
            "01" -> listOf(
                PreviewDataItem("dpf_soot", "DPF soot mass", "g", 0x1234, 0.5, 2.0),
                PreviewDataItem("oil_temp", "Oil temperature", "°C", 0x1235, 1.0, 60.0),
            )
            "17" -> listOf(PreviewDataItem("fuel_level", "Fuel level", "l", 0x2203, 1.0, 10.0))
            else -> emptyList()
        }
        override suspend fun readData(ecu: EcuDescriptor, item: DataItem, uds: UdsClient): LiveValue? = null
        override fun describeDtc(ecu: EcuDescriptor, code: String, failureType: Int?): String? = null
    }

    companion object {
        /** Counter values by OBDb id without the model prefix (or the J1979 PID): cluster 60 000 km behind. */
        private val sampleCounters: Map<String, Double> = mapOf(
            "ODO_MILEAGE_HR" to 27_412.4, "ODO_DASH" to 27_412.0,
            "ODO" to 87_409.0, "ODO_HD" to 87_412.1, "ODO_V1" to 87_412.0, "MQB_TCM_ODO_2" to 87_412.0,
            "CHAIN_ELONGATION" to 61_240.0, "CHAIN_ELONGATION_INLET" to 61_240.0,
            "PQ35_CLUTCH_1_ADAPT_KISS_POINT_PART_1_ODO_READING" to 71_350.0,
            "PQ35_CLUTCH_2_ADAPT_KISS_POINT_PART_1_ODO_READING" to 83_020.0,
            "BDD_ODO" to 87_202.0, "TPMS_ODO_RDG_AT_LAST_ADAPT" to 85_512.0, "TPMS_ODO_RDG_AT_LAST_WARN" to 82_012.0,
            "DRIVE_TIME" to 2_050.0, "7F" to 2_310.0,
        )

        const val SAMPLE_VIN = "WVWZZZ3CZJE012345"

        val previewPids: List<PidDefinition> = listOf(
            PreviewPid(0x0C, "rpm", "Engine speed", "rpm", 820.0, 40.0),
            PreviewPid(0x0D, "speed", "Vehicle speed", "km/h", 0.0, 0.0),
            PreviewPid(0x05, "coolant", "Coolant temperature", "°C", 86.0, 2.0),
            PreviewPid(0x04, "load", "Calculated engine load", "%", 18.0, 3.0),
            PreviewPid(0x0B, "map", "Intake manifold pressure", "kPa", 101.0, 4.0),
            PreviewPid(0x0F, "iat", "Intake air temperature", "°C", 24.0, 1.0),
            PreviewPid(0x42, "voltage", "Control module voltage", "V", 14.1, 0.1),
        )

        private fun ecu(code: String, name: String, request: Int, response: Int) =
            EcuDescriptor(code, name, EcuAddress(request, response))

        val previewEcus: List<EcuDescriptor> = listOf(
            ecu("01", "Engine", 0x7E0, 0x7E8),
            ecu("02", "Transmission", 0x7E1, 0x7E9),
            ecu("03", "Brakes (ABS/ESC)", 0x713, 0x77D),
            ecu("15", "Airbag", 0x715, 0x77F),
            ecu("17", "Instruments", 0x714, 0x77E),
            ecu("19", "Gateway", 0x710, 0x77A),
            ecu("44", "Steering assist", 0x712, 0x77C),
            ecu("5F", "Information electronics", 0x773, 0x7DD),
        )

        private val sampleStored = listOf(
            Dtc("P0401", DtcSource.STORED, "Exhaust gas recirculation flow insufficient", ecu = "7E8"),
        )

        private val sampleEcuDtcs = mapOf(
            "01" to listOf(Dtc("P0401", DtcSource.ECU, "Exhaust gas recirculation flow insufficient", failureType = 0x00, statusByte = 0x2F, ecu = "01 Engine")),
            "15" to listOf(Dtc("B1013", DtcSource.ECU, "Passenger seat belt switch", failureType = 0x13, statusByte = 0x09, ecu = "15 Airbag")),
            "19" to listOf(Dtc("U1121", DtcSource.ECU, null, failureType = 0x00, statusByte = 0x08, ecu = "19 Gateway")),
        )
    }
}

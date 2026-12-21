package io.carreader.core.session

import io.carreader.core.brand.BrandModule
import io.carreader.core.brand.BrandRegistry
import io.carreader.core.brand.DataItem
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.EcuReport
import io.carreader.core.brand.EcuProtocol
import io.carreader.core.brand.FaultMemory
import io.carreader.core.coding.CodingBackup
import io.carreader.core.coding.CodingBackupFailedException
import io.carreader.core.coding.CodingBackupStore
import io.carreader.core.coding.CodingChangedException
import io.carreader.core.coding.CodingDiff
import io.carreader.core.coding.CodingMessages
import io.carreader.core.coding.CodingRules
import io.carreader.core.coding.CodingSnapshot
import io.carreader.core.coding.CodingUnitChangedException
import io.carreader.core.coding.CodingVerifyException
import io.carreader.core.coding.LongCodingProtocol
import io.carreader.core.guard.GuardDenied
import io.carreader.core.util.CivilDate
import io.carreader.core.util.toHex
import io.carreader.core.brand.VehicleContext
import io.carreader.core.guard.AuditLog
import io.carreader.core.guard.ConfirmationPort
import io.carreader.core.guard.GatedLink
import io.carreader.core.guard.GuardContext
import io.carreader.core.guard.GuardPolicy
import io.carreader.core.guard.MutationKind
import io.carreader.core.guard.MutationRequest
import io.carreader.core.guard.SafetyCheck
import io.carreader.core.guard.StandardChecks
import io.carreader.core.guard.WriteGuard
import io.carreader.core.link.AdapterInfo
import io.carreader.core.link.BusProtocol
import io.carreader.core.link.CanBus
import io.carreader.core.link.DiagnosticLink
import io.carreader.core.link.EcuAddress
import io.carreader.core.link.elm.ElmLink
import io.carreader.core.log.Direction
import io.carreader.core.log.TrafficEntry
import io.carreader.core.log.TrafficLog
import io.carreader.core.mileage.CounterReader
import io.carreader.core.mileage.CounterReading
import io.carreader.core.obd2.Dtc
import io.carreader.core.obd2.DtcSource
import io.carreader.core.obd2.FreezeFrame
import io.carreader.core.obd2.LiveValue
import io.carreader.core.obd2.Obd2Port
import io.carreader.core.obd2.Obd2Service
import io.carreader.core.obd2.PidDefinition
import io.carreader.core.obd2.ReadinessReport
import io.carreader.core.obd2.StandardPids
import io.carreader.core.obd2.VehicleIdentification
import io.carreader.core.text.CoreMessages
import io.carreader.core.transport.Transport
import io.carreader.core.transport.TransportException
import io.carreader.core.util.hex4
import io.carreader.core.util.toHex
import io.carreader.core.link.LinkException
import io.carreader.core.uds.DefaultUdsClient
import io.carreader.core.history.CalendarDate
import io.carreader.core.history.HistoryReader
import io.carreader.core.history.VehicleHistory
import io.carreader.core.uds.NegativeResponseException
import io.carreader.core.uds.SessionReason
import io.carreader.core.uds.ExtendedSessions
import io.carreader.core.uds.SessionTrackingUdsClient
import io.carreader.core.uds.UdsClient
import io.carreader.core.vin.UnitVinReader
import io.carreader.core.vin.Vin
import io.carreader.core.vin.VinModelYear
import io.carreader.core.vin.WmiResolver
import io.carreader.core.vin.WmiTable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext

/**
 * Default [VehicleSession]: wires transport → ELM driver → [GatedLink] → OBD-II / UDS → brand module.
 * Every upper layer receives the gated link only, so mutations can only happen inside [WriteGuard.execute].
 */
class DefaultVehicleSession(
    transport: Transport,
    private val brands: BrandRegistry,
    policy: GuardPolicy,
    confirmation: ConfirmationPort,
    audit: AuditLog,
    private val traffic: TrafficLog,
    private val clock: () -> Long,
    checks: List<SafetyCheck> = StandardChecks.all(),
    private val wmi: WmiResolver = WmiTable,
    /** Lets the UI force a brand module (e.g. VIN unreadable). */
    private val forcedBrandId: String? = null,
    /** Where a coding is saved before it is overwritten. An app that writes to cars passes a durable store. */
    private val codingBackups: CodingBackupStore = CodingBackupStore.InMemory(),
) : VehicleSession {

    private val rawLink: DiagnosticLink = ElmLink(transport, traffic, clock)
    private val guard = WriteGuard(policy, checks, confirmation, audit, clock)
    private val link: GatedLink = GatedLink(rawLink, guard)
    private val obd: Obd2Port = Obd2Service(link)
    /** One session state for the whole connection: scan, live data and mileage check share it. */
    private val uds = SessionTrackingUdsClient(
        DefaultUdsClient(link),
        ExtendedSessions(permit = { target, reason -> link.permitExtendedSession(target, reason.text) }, clock = clock),
    )

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private var summary: VehicleSummary? = null

    private val guardContext = object : GuardContext {
        override val adapter: AdapterInfo? get() = rawLink.adapterInfo
        override val busProtocol: BusProtocol? get() = rawLink.busProtocol
        override suspend fun vehicleSpeedKmh(): Int? = readFirst(0x0D)?.toInt()
        override suspend fun engineRpm(): Int? = readFirst(0x0C)?.toInt()
        override suspend fun batteryVoltage(): Double? =
            runCatchingNonCancel { rawLink.readBatteryVoltage() } ?: readFirst(0x42)
    }

    private suspend fun readFirst(pid: Int): Double? {
        val def = StandardPids.byPid(pid) ?: return null
        return runCatchingNonCancel { obd.readPid(def).firstNotNullOfOrNull { it.value } }
    }

    override suspend fun connect(): ConnectionState {
        _state.value = ConnectionState.Connecting(CoreMessages.INITIALIZING.text())
        info("connect")
        return try {
            val adapter = rawLink.initialize()
            ConnectionState.Connected(adapter, rawLink.busProtocol).also { _state.value = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            error("connect failed: ${e.message}")
            runCatchingNonCancel { rawLink.close() }
            ConnectionState.Failed(e.message ?: e::class.simpleName ?: CoreMessages.CONNECTION_FAILED.text()).also { _state.value = it }
        }
    }

    /** Every unit a brand read put in the extended diagnostic session goes back to the default one. */
    private suspend fun releaseSessions() {
        runCatchingNonCancel { uds.leaveAllExtendedSessions() }
    }

    override suspend fun disconnect() {
        if (_state.value is ConnectionState.Connected) releaseSessions()
        runCatchingNonCancel { rawLink.close() }
        _state.value = ConnectionState.Disconnected
        info("disconnected")
    }

    /**
     * The model year from VIN position 10, only where that position is known to hold it: for the brand's VINs
     * when a module serves the car, else for North American VINs. A year that would not fit the measured bus is
     * left unknown.
     */
    private fun modelYear(vin: Vin?, brand: BrandModule?, canBus: Boolean): Int? {
        if (vin == null) return null
        val carried = brand?.takeIf { it.supports(VehicleContext(vin, wmi.resolve(vin), canBus = canBus)) }
            ?.vinCarriesModelYear(vin) ?: VinModelYear.northAmerican(vin)
        if (!carried) return null
        return VinModelYear.decode(vin, canBus, VinModelYear.yearOf(clock(), notBefore = BUILD_YEAR))
    }

    override suspend fun identify(): VehicleSummary {
        // No bus at connection (ignition off): one more search, and nothing else while there is none. Every OBD-II
        // request would start its own search, and a cheap clone spends about 5 s on each (field log, 2026-12-21).
        if (rawLink.busProtocol == null) {
            val found = runCatchingNonCancel { rawLink.searchProtocol() }
            if (found == null) return noBusSummary()
            info("vehicle bus found: ${found.label}")
            (_state.value as? ConnectionState.Connected)?.let { connected ->
                _state.value = connected.copy(adapter = rawLink.adapterInfo ?: connected.adapter, protocol = found)
            }
        }
        var id = runCatchingNonCancel { obd.identification() } ?: VehicleIdentification(vin = null)
        val bus = rawLink.busProtocol
        if (Vin.parseOrNull(id.vin) == null && bus?.isCan == true && id.responders.isNotEmpty()) {
            // Service 09 02 gave no VIN: ask the units that answered, with the manufacturer read services.
            info("no VIN in service 09: asking ${id.responders.joinToString { it.toString(16).uppercase() }} for it")
            runCatchingNonCancel { UnitVinReader(link).read(id.responders) }?.let { (vin, source) ->
                info("VIN read with ${source.request} from ${source.responseId.toString(16).uppercase()}")
                id = id.copy(vin = vin, vinSource = source)
            }
        }
        val vin = Vin.parseOrNull(id.vin)
        val manufacturer = vin?.let(wmi::resolve)
        // A short, silent listen: is the connector on a production bus or behind a gateway? Nothing is transmitted.
        val obdBus = if (bus?.isCan == true) runCatchingNonCancel { rawLink.listen(CanBus.HS_CAN) } else null
        val unknownYear = VehicleContext(
            vin, manufacturer, modelYear = null, canBus = bus?.isCan == true, extendedCan = bus?.extendedId == true,
            adapterBuses = rawLink.adapterInfo?.canBuses ?: setOf(CanBus.HS_CAN),
            obdBus = obdBus,
            obdResponders = id.responders.toSet(),
        )
        val (brand, choice) = when {
            forcedBrandId != null -> brands.byId(forcedBrandId) to BrandChoice.BY_VIN
            else -> brands.forVehicle(unknownYear)?.let { it to BrandChoice.BY_VIN }
                ?: brands.likelyWithoutVin(unknownYear)?.let { it to BrandChoice.ASSUMED }
                ?: (null to BrandChoice.NONE)
        }
        if (choice == BrandChoice.ASSUMED) info("no VIN: brand module ${brand?.id} assumed from the bus")
        val context = unknownYear.copy(modelYear = modelYear(vin, brand, unknownYear.canBus))
        val voltage = guardContext.batteryVoltage()
        return VehicleSummary(id, context, brand, voltage, brandChoice = if (brand == null) BrandChoice.NONE else choice)
            .also { summary = it }
    }

    /** No bus answered: the voltage only, and a summary that says so. */
    private suspend fun noBusSummary(): VehicleSummary {
        val voltage = runCatchingNonCancel { rawLink.readBatteryVoltage() }
        info("no vehicle bus: identification skipped" + (voltage?.let { " (battery $it V)" } ?: ""))
        val context = VehicleContext(vin = null, manufacturer = null, canBus = false)
        return VehicleSummary(VehicleIdentification(vin = null), context, brand = null, batteryVoltage = voltage, busFound = false)
            .also { summary = it }
    }

    override val availableBrands: List<BrandModule> get() = brands.all()

    override suspend fun chooseBrand(brandId: String?): VehicleSummary {
        val current = currentSummary()
        if (!current.busFound) return current
        val brand = brandId?.let { brands.byId(it) ?: throw IllegalArgumentException("Unknown brand module $brandId") }
        info("brand module chosen by the user: ${brand?.id ?: "none"}")
        val choice = when {
            brand == null -> BrandChoice.NONE
            brand.supports(current.context) -> BrandChoice.BY_VIN
            else -> BrandChoice.BY_USER
        }
        return current.copy(brand = brand, brandChoice = choice).also { summary = it }
    }

    private suspend fun currentSummary(): VehicleSummary = summary ?: identify()

    override suspend fun supportedPids(): List<PidDefinition> {
        val supported = watchLoss { obd.supportedPids() }
        return StandardPids.all.filter { it.pid in supported && it.pid != 0x01 }
    }

    override fun liveData(pids: List<PidDefinition>, periodMs: Long): Flow<List<LiveValue>> = flow {
        var emptyRounds = 0
        while (currentCoroutineContext().isActive) {
            val started = clock()
            val values = pids.flatMap { pid -> readPidOrFail(pid) }
            emptyRounds = if (values.isEmpty() && pids.isNotEmpty()) emptyRounds + 1 else 0
            if (emptyRounds >= MAX_EMPTY_ROUNDS) {
                throw LinkException(CoreMessages.NO_ANSWER_ROUNDS.text(emptyRounds))
            }
            emit(values)
            val elapsed = clock() - started
            delay((periodMs - elapsed).coerceAtLeast(50))
        }
    }

    /** One PID; a lost transport fails the session (so the UI shows it) instead of freezing the last values. */
    private suspend fun readPidOrFail(pid: PidDefinition): List<LiveValue> = try {
        obd.readPid(pid)
    } catch (e: CancellationException) {
        throw e
    } catch (e: TransportException) {
        markLost(e)
        throw e
    } catch (e: Throwable) {
        if (e.cause is TransportException) { markLost(e); throw e }
        error("${e::class.simpleName}: ${e.message}")
        emptyList()
    }

    private fun markLost(e: Throwable) {
        error("connection lost: ${e.message}")
        _state.value = ConnectionState.Failed(CoreMessages.CONNECTION_LOST.text(e.message ?: CoreMessages.ADAPTER_UNREACHABLE.text()))
    }

    override suspend fun readDtcs(source: DtcSource): List<Dtc> = watchLoss { obd.readDtcs(source) }

    override suspend fun readAllEmissionDtcs(): List<Dtc> =
        listOf(DtcSource.STORED, DtcSource.PENDING, DtcSource.PERMANENT).flatMap { src ->
            runCatchingNonCancel { obd.readDtcs(src) } ?: emptyList()
        }

    override suspend fun readiness(): ReadinessReport? = watchLoss { obd.readiness() }

    override suspend fun freezeFrame(): FreezeFrame? = watchLoss { obd.freezeFrame(0) }

    override suspend fun clearEmissionDtcs(): Boolean {
        val request = MutationRequest(
            MutationKind.CLEAR_EMISSION_DTC,
            target = EcuAddress.OBD_FUNCTIONAL,
            targetLabel = CoreMessages.TARGET_ALL_EMISSION.text(),
            description = CoreMessages.DESC_CLEAR_EMISSION.text(),
        )
        return guard.execute(request, guardContext, evidence = ::emissionRecords) { obd.clearEmissionDtcs() }
    }

    /**
     * Reads what service 04 erases. It fails, and with it the clear, when the car does not answer or reports stored
     * codes that cannot be read: nothing is erased that was not read first.
     */
    private suspend fun emissionRecords(): String {
        val readiness = obd.readiness() ?: throw LinkException(CoreMessages.CLEAR_NO_STATUS.text())
        val stored = obd.readDtcs(DtcSource.STORED)
        if (readiness.storedDtcCount > 0 && stored.isEmpty()) {
            throw LinkException(CoreMessages.CLEAR_CODES_UNREADABLE.text(readiness.storedDtcCount))
        }
        // The count is the sum over the units that answered: fewer codes read than counted means the answer of one
        // unit is missing, and its codes would be erased unread.
        if (stored.size < readiness.storedDtcCount) {
            throw LinkException(CoreMessages.CLEAR_CODES_PARTLY_READ.text(readiness.storedDtcCount, stored.size))
        }
        // Service 04 erases the pending codes and the freeze frame too. A car that has none answers with none; a
        // read that fails is not that, and stops the clear.
        val pending = try {
            obd.readDtcs(DtcSource.PENDING)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw LinkException(CoreMessages.CLEAR_PENDING_UNREADABLE.text(e.message ?: e::class.simpleName))
        }
        val frame = try {
            obd.freezeFrame(0)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw LinkException(CoreMessages.CLEAR_FRAME_UNREADABLE.text(e.message ?: e::class.simpleName))
        }
        // Permanent codes are not erased by service 04: listed when they can be read.
        val permanent = runCatchingNonCancel { obd.readDtcs(DtcSource.PERMANENT) }
        return ClearRecords.emission(readiness, stored, pending, permanent, frame, freezeFrameRead = true)
            .also { info("fault code clear, records read: $it") }
    }

    override fun scanEcus(): Flow<EcuReport> = flow {
        val s = currentSummary()
        val brand = s.brand ?: return@flow
        try {
            val listed = brand.ecus(s.context)
            for (ecu in listed) {
                val report = runCatchingNonCancel { brand.scan(ecu, uds) }
                    ?: EcuReport(ecu, present = false, error = CoreMessages.SCAN_FAILED.text())
                emit(report)
            }
            // Then the rest of the brand's address range: only the units that answer are reported.
            val known = listed.map { it.address }.toSet()
            val candidates = brand.searchCandidates(s.context).filter { it.address !in known }
            if (candidates.isNotEmpty()) info("module scan: searching ${candidates.size} more addresses")
            for (candidate in candidates) {
                if (_state.value is ConnectionState.Failed) break
                val report = runCatchingNonCancel { brand.searchScan(candidate, uds) } ?: continue
                info("module scan: ${candidate.code} answered the search")
                emit(report)
            }
        } finally {
            // A scan cancelled in the middle of a unit must not leave it in the extended session.
            uds.leaveAllExtendedSessions()
        }
    }

    override fun scanNotes(reports: List<EcuReport>): List<String> {
        val s = summary ?: return emptyList()
        return s.brand?.scanNotes(measured(s.context), reports) ?: emptyList()
    }

    override fun brandDataItems(ecu: EcuDescriptor): List<DataItem> {
        val s = summary ?: return emptyList()
        return s.brand?.dataItems(ecu, s.context) ?: emptyList()
    }

    override suspend fun readBrandData(ecu: EcuDescriptor, items: List<DataItem>): List<LiveValue> {
        val brand = currentSummary().brand ?: return emptyList()
        // Many signals share one DID: read each DID once per refresh. Rows that need the extended session open it
        // once for the unit, and the unit is handed back in the default session when the refresh ends.
        val cached = DidCachingUdsClient(uds)
        return try {
            items.mapNotNull { item -> runCatchingNonCancel { brand.readData(ecu, item, cached) } }
        } finally {
            uds.leaveAllExtendedSessions()
        }
    }

    override suspend fun clearEcuDtcs(ecu: EcuDescriptor) {
        requireBrandConfirmed()
        val request = MutationRequest(
            MutationKind.CLEAR_ECU_DTC,
            target = ecu.address,
            targetLabel = "${ecu.code} ${ecu.name} (${ecu.address.requestId.toString(16).uppercase()})",
            description = CoreMessages.DESC_CLEAR_ECU.text(),
        )
        guard.execute(request, guardContext, evidence = { ecuRecords(ecu) }) { clearInSessionTheUnitAccepts(ecu) }
    }

    /**
     * 14 FF FF FF in the default session first. A unit that refuses it there ([CLEAR_SESSION_NRCS]; VW group units
     * answer 0x11 rather than 0x7F) is asked once more in the extended session: a refusal means nothing was erased,
     * so the second request is not a repetition of a clear that may have happened. The unit is handed back in the
     * default session whatever the outcome. A refusal in the extended session too is reported as such, with the
     * OBD-II clear (service 04) named for the emission units, which take that one instead.
     */
    private suspend fun clearInSessionTheUnitAccepts(ecu: EcuDescriptor) {
        val address = ecu.address
        try {
            uds.clearDiagnosticInformation(address)
            return
        } catch (e: NegativeResponseException) {
            if (e.nrc !in CLEAR_SESSION_NRCS) throw e
            info("fault memory clear ${ecu.code}: refused in the default session (${e.message}), asking in the extended session")
        }
        try {
            uds.enterExtendedSession(address, SessionReason.CLEAR_REFUSED)
            uds.clearDiagnosticInformation(address)
        } catch (e: NegativeResponseException) {
            val obdUnit = address.requestId in OBD_UNITS && !address.extendedId
            throw LinkException(
                if (obdUnit) CoreMessages.CLEAR_REFUSED_OBD.text(e.message) else CoreMessages.CLEAR_REFUSED.text(e.message),
                e,
            )
        } finally {
            try { uds.leaveExtendedSession(address) } catch (e: CancellationException) { throw e } catch (_: Exception) {}
        }
    }

    /** Reads the fault memory service 14 erases; fails, and with it the clear, when the unit does not give it. */
    private suspend fun ecuRecords(ecu: EcuDescriptor): String {
        val brand = currentSummary().brand ?: throw LinkException(CoreMessages.CLEAR_NO_BRAND.text())
        val report = try {
            brand.scan(ecu, uds)
        } finally {
            uds.leaveAllExtendedSessions()
        }
        if (!report.present) throw LinkException(report.error ?: CoreMessages.CLEAR_UNIT_SILENT.text())
        report.dtcError?.let { throw LinkException(CoreMessages.CLEAR_MEMORY_UNREADABLE.text(it)) }
        // The clear request of this app is the UDS one (14 FF FF FF). A KWP2000 unit takes another form of it,
        // which nothing here has been checked against, so its memory is read and left alone.
        if (report.faultMemory == FaultMemory.KWP2000) throw LinkException(CoreMessages.CLEAR_KWP_UNSUPPORTED.text())
        return ClearRecords.ecu(report).also { info("fault memory clear ${ecu.code}, records read: $it") }
    }

    private fun counterReader(brand: BrandModule?) = CounterReader(obd, uds, brand, brandUds = DidCachingUdsClient(uds))

    override suspend fun counterCount(): Int {
        val s = currentSummary()
        return counterReader(s.brand).sources(s.context).size
    }

    override fun readCounters(): Flow<CounterReading> = flow {
        val s = currentSummary()
        info("mileage check: reading counters")
        try {
            counterReader(s.brand).read(s.context).collect { emit(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e is TransportException || e.cause is TransportException) markLost(e)
            throw e
        } finally {
            if (_state.value is ConnectionState.Connected) uds.leaveAllExtendedSessions()
        }
    }

    override fun counterNotes(): List<String> {
        val s = summary ?: return emptyList()
        return counterReader(s.brand).notes(measured(s.context))
    }

    // ---- long coding

    /**
     * Brand-specific writes (unit fault clears, coding) only on a car whose brand the VIN confirmed: an assumed or
     * user-chosen module may be the wrong one, and its write requests would then reach a unit of another maker.
     */
    private fun requireBrandConfirmed() {
        val choice = summary?.brandChoice ?: return
        if (choice == BrandChoice.ASSUMED || choice == BrandChoice.BY_USER) throw LinkException(CoreMessages.BRAND_NOT_CONFIRMED.text())
    }

    private fun brandConfirmed(): Boolean = summary?.brandChoice.let { it != BrandChoice.ASSUMED && it != BrandChoice.BY_USER }

    private fun codingProtocol(ecu: EcuDescriptor): LongCodingProtocol {
        requireBrandConfirmed()
        val protocol = summary?.brand?.longCoding ?: throw LinkException(CodingMessages.REFUSED_NO_PROTOCOL.text())
        if (ecu.protocol != EcuProtocol.UDS) throw LinkException(CodingMessages.REFUSED_NOT_UDS.text())
        if (!protocol.supports(ecu)) throw LinkException(CodingMessages.REFUSED_NO_PROTOCOL.text())
        return protocol
    }

    override fun codingSupported(ecu: EcuDescriptor): Boolean =
        brandConfirmed() && ecu.protocol == EcuProtocol.UDS && summary?.brand?.longCoding?.supports(ecu) == true

    override suspend fun readCoding(ecu: EcuDescriptor): CodingSnapshot = watchLoss {
        val protocol = codingProtocol(ecu)
        try {
            val identity = protocol.identity(ecu, uds)
            val coding = protocol.read(ecu, uds)
            info("coding ${ecu.code}: read ${coding.toHex("")} (part ${identity.partNumber}, data set ${identity.dataSet})")
            CodingSnapshot(ecu, identity, coding, protocol.catalog.profileFor(identity), CodingRules.refusal(ecu, protocol))
        } finally {
            uds.leaveAllExtendedSessions()
        }
    }

    override suspend fun writeCoding(snapshot: CodingSnapshot, planned: ByteArray): ByteArray =
        writeGuarded(snapshot, planned, CodingMessages.DESC_WRITE.text(CodingDiff.describe(snapshot.coding, planned).joinToString("; ")))

    override suspend fun restoreCoding(snapshot: CodingSnapshot, backup: CodingBackup): ByteArray {
        if (!backup.fits(snapshot.identity) || backup.requestId != snapshot.ecu.address.requestId) {
            throw LinkException(CodingMessages.BACKUP_OTHER_UNIT.text(backup.identity.partNumber, snapshot.identity.partNumber))
        }
        if (backup.coding.contentEquals(snapshot.coding)) throw LinkException(CodingMessages.BACKUP_SAME.text())
        val description = CodingMessages.DESC_RESTORE.text(CivilDate.fromEpochMs(backup.timestampMs), backup.coding.toHex(""))
        return writeGuarded(snapshot, backup.coding, description)
    }

    override suspend fun codingBackups(ecu: EcuDescriptor): List<CodingBackup> =
        codingBackups.list(summary?.identification?.vin, ecu.address.requestId)

    /**
     * The one way a coding reaches a unit. Inside the guard, before anything is sent: the unit is read again and must
     * still be the same part with the same coding, and that coding is saved ([CodingBackupStore]); the guard refuses
     * the write when either fails. Then the brand's protocol writes, the coding is read back and compared, and the
     * unit is handed back in the default session whatever happened.
     */
    private suspend fun writeGuarded(snapshot: CodingSnapshot, planned: ByteArray, description: String): ByteArray {
        val ecu = snapshot.ecu
        val protocol = codingProtocol(ecu)
        val request = MutationRequest(
            MutationKind.WRITE_CODING,
            target = ecu.address,
            targetLabel = "${ecu.code} ${ecu.name} (${ecu.address.requestId.toString(16).uppercase()})",
            description = description,
            identifiers = protocol.writeIdentifiers,
        )
        CodingRules.refusal(ecu, protocol)?.let { throw GuardDenied(request, listOf(it)) }
        if (planned.size != snapshot.coding.size) throw LinkException(CodingMessages.WRONG_LENGTH.text(planned.size, snapshot.coding.size))
        if (planned.contentEquals(snapshot.coding)) return planned
        val vin = summary?.identification?.vin
        return guard.execute(
            request,
            guardContext,
            evidence = {
                try {
                    val identity = protocol.identity(ecu, uds)
                    if (identity.partNumber != snapshot.identity.partNumber) {
                        throw CodingUnitChangedException(snapshot.identity.partNumber, identity.partNumber)
                    }
                    val now = protocol.read(ecu, uds)
                    if (!now.contentEquals(snapshot.coding)) throw CodingChangedException(snapshot.coding, now)
                    val backup = CodingBackup(clock(), vin, ecu.code, ecu.address.requestId, identity, now, planned)
                    try {
                        codingBackups.save(backup)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        throw CodingBackupFailedException(e)
                    }
                    backup.describe().also { info("coding ${ecu.code}: saved before writing: $it") }
                } finally {
                    uds.leaveAllExtendedSessions()
                }
            },
            after = {
                try {
                    "coding " + protocol.read(ecu, uds).toHex("")
                } finally {
                    uds.leaveAllExtendedSessions()
                }
            },
        ) {
            try {
                protocol.write(ecu, uds, planned, clock())
                val back = protocol.read(ecu, uds)
                info("coding ${ecu.code}: wrote ${planned.toHex("")}, reads back ${back.toHex("")}")
                if (!back.contentEquals(planned)) throw CodingVerifyException(planned, back)
                back
            } finally {
                uds.leaveAllExtendedSessions()
            }
        }
    }

    // ---- vehicle history

    override suspend fun readHistory(reports: List<EcuReport>, currentKm: Double?): VehicleHistory {
        val s = currentSummary()
        info("vehicle history: reading stored fault records, crash counters and service resets")
        val today = CalendarDate.ofEpochMillis(clock()).takeIf { it.year >= BUILD_YEAR }
        return try {
            HistoryReader(uds, s.brand, today, brandUds = DidCachingUdsClient(uds)).read(measured(s.context), reports, currentKm)
                .also { h ->
                    info("vehicle history: ${h.faults.size} faults, ${h.faults.sumOf { it.occurrences.size }} stored records, " +
                        "${h.stamps.size} mileages, ${h.timeline.points.size} dated mileages, ${h.timeline.decreases.size} decreases")
                    for (f in h.faults) {
                        info("history ${f.module} ${f.dtc.code}: mileage id ${f.mileageDid?.hex4()}, date id " +
                            "${f.dateDid?.hex4()}, records ${f.occurrences.joinToString { "${it.record}:${it.km}/${it.date} ${it.fields}" }}" +
                            (f.extendedData?.let { ", extended ${it.toHex()}" } ?: "") + (f.problem?.let { ", $it" } ?: ""))
                    }
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e is TransportException || e.cause is TransportException) markLost(e)
            throw e
        } finally {
            if (_state.value is ConnectionState.Connected) uds.leaveAllExtendedSessions()
        }
    }

    /** The context with what the driver has measured on pins 3/11 since the car was identified. */
    private fun measured(context: VehicleContext): VehicleContext = context.copy(secondBus = rawLink.secondBusActivity)

    /** The brand module in use, for UI hints. */
    fun brand(): BrandModule? = summary?.brand

    private companion object {
        const val MAX_EMPTY_ROUNDS = 5

        /** The year this code was written: the phone's clock cannot be earlier, whatever it says. */
        const val BUILD_YEAR = 2026

        /**
         * Refusals of 0x14 after which the extended session is tried: 0x7F and 0x7E say the active session does not
         * allow it; 0x11 is what VW group units answer in the default session although they clear in the
         * extended one (Audi Q5 FY, P008A, 2026-12).
         */
        val CLEAR_SESSION_NRCS = setOf(0x11, 0x7E, 0x7F)

        /** The OBD-II emission units, which also clear with service 04. */
        val OBD_UNITS = 0x7E0..0x7E7
    }

    private fun info(text: String) = traffic.record(TrafficEntry(clock(), Direction.INFO, text))
    private fun error(text: String) = traffic.record(TrafficEntry(clock(), Direction.ERROR, text))

    /** Any operation that hits a lost transport flips the session to Failed, so every screen can show it. */
    private suspend fun <T> watchLoss(block: suspend () -> T): T = try {
        block()
    } catch (e: TransportException) {
        markLost(e); throw e
    } catch (e: LinkException) {
        if (e.cause is TransportException) markLost(e)
        throw e
    }

    private suspend fun <T> runCatchingNonCancel(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: TransportException) {
        markLost(e)
        null
    } catch (e: Throwable) {
        if (e.cause is TransportException) markLost(e)
        error("${e::class.simpleName}: ${e.message}")
        null
    }
}

/**
 * Per-refresh cache of ReadDataByIdentifier and ReadDataByLocalIdentifier answers (a Toyota local identifier
 * returns one block that many values are decoded from); everything else passes through.
 */
internal class DidCachingUdsClient(private val inner: UdsClient) : UdsClient by inner {
    private val cache = HashMap<Triple<EcuAddress, Int, Int>, ByteArray>()
    override suspend fun readDataByIdentifier(target: EcuAddress, did: Int): ByteArray =
        cache.getOrPutSuspend(Triple(target, 0x22, did)) { inner.readDataByIdentifier(target, did) }

    override suspend fun readDataByLocalIdentifier(target: EcuAddress, localId: Int): ByteArray =
        cache.getOrPutSuspend(Triple(target, 0x21, localId)) { inner.readDataByLocalIdentifier(target, localId) }

    private suspend fun <K> HashMap<K, ByteArray>.getOrPutSuspend(key: K, read: suspend () -> ByteArray): ByteArray =
        this[key] ?: read().also { this[key] = it }
}

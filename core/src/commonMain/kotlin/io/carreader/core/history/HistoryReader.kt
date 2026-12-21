package io.carreader.core.history

import io.carreader.core.brand.BrandModule
import io.carreader.core.brand.DataFit
import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.EcuProtocol
import io.carreader.core.brand.EcuReport
import io.carreader.core.brand.FaultMemory
import io.carreader.core.brand.VehicleContext
import io.carreader.core.link.EcuAddress
import io.carreader.core.mileage.CounterKind
import io.carreader.core.mileage.CounterOrigin
import io.carreader.core.mileage.CounterReader
import io.carreader.core.mileage.CounterReading
import io.carreader.core.mileage.CounterRole
import io.carreader.core.mileage.CounterSource
import io.carreader.core.mileage.CounterUnits
import io.carreader.core.mileage.MileageTolerance
import io.carreader.core.mileage.ReadingStatus
import io.carreader.core.obd2.Dtc
import io.carreader.core.obd2.DtcCodec
import io.carreader.core.text.CoreMessages
import io.carreader.core.transport.TransportException
import io.carreader.core.uds.NegativeResponseException
import io.carreader.core.uds.NoResponseException
import io.carreader.core.uds.SessionReason
import io.carreader.core.uds.UdsClient
import io.carreader.core.uds.UdsTimeoutAdjustable
import io.carreader.core.util.hex4
import kotlinx.coroutines.CancellationException

/**
 * Reads the car's past through read services only (UDS 0x19 0x03 / 0x04 / 0x06 and 0x22):
 *
 * - for every fault a unit holds (the records of a module scan), its snapshot records and extended data; the
 *   mileage and date in the snapshots are found by measurement ([FieldIdentifier]): each snapshot identifier is
 *   read live from the same unit, and one whose live value is today's mileage (or date) is that field;
 * - the brand's [HistoryCatalog]: airbag crash counters and service resets;
 * - from both, the dated mileages of the car in date order ([MileageTimeline]), and the fault mileages as event
 *   stamps for the mileage check.
 *
 * A unit asked for the extended session ("not in the active session", 0x7F / 0x7E) gets it once, with that reason,
 * and is handed back. Units, faults and identifiers the car does not answer are named, never filled in.
 */
class HistoryReader(
    private val uds: UdsClient,
    private val brand: BrandModule?,
    /** Today by the phone's clock; null when the clock is not plausible (dates are then not identified). */
    private val today: CalendarDate?,
    /** UDS client for the brand reads (e.g. with a per-read DID cache); defaults to [uds]. */
    private val brandUds: UdsClient = uds,
    private val tolerance: MileageTolerance = MileageTolerance(),
    private val probeTimeoutMs: Long = 500,
    /** Faults asked per unit: a unit with a full memory would otherwise keep the screen busy for minutes. */
    private val maxFaultsPerUnit: Int = MAX_FAULTS_PER_UNIT,
) {
    /**
     * [reports] are the results of a module scan; [currentKm] is the car's mileage now, from a value whose decoding
     * is confirmed (the mileage check's reference), or null when there is none: without it no snapshot field can
     * be identified as the mileage.
     */
    suspend fun read(vehicle: VehicleContext, reports: List<EcuReport>, currentKm: Double?): VehicleHistory {
        val notes = ArrayList<String>()
        totalRows = brand?.counterCatalog?.sources(vehicle).orEmpty()
            .filter { it.kind == CounterKind.DISTANCE && (it.role == CounterRole.DASHBOARD || it.role == CounterRole.TOTAL) }
            .mapNotNull { it.origin as? CounterOrigin.BrandData }
        val withFaults = reports.filter { it.present && it.ecu.protocol == EcuProtocol.UDS && it.faultMemory == FaultMemory.UDS && it.memoryRecords.isNotEmpty() }
        if (reports.none { it.present }) notes += CoreMessages.HISTORY_NO_SCAN.text()
        if (withFaults.isNotEmpty() && currentKm == null) notes += CoreMessages.HISTORY_NO_CURRENT_KM.text()
        val faults = ArrayList<FaultHistory>()
        for (report in withFaults) faults += UnitReader(report.ecu, vehicle, currentKm).faults(report.memoryRecords.take(maxFaultsPerUnit))
        if (withFaults.isNotEmpty()) notes += CoreMessages.HISTORY_MEASURED_NOTE.text()

        val catalog = brand?.historyCatalog
        val sources = catalog?.sources(vehicle) ?: emptyList()
        val presence = HashMap<EcuAddress, Boolean>()
        val crashes = ArrayList<CrashCountReading>()
        val distances = HashMap<ServiceKind, Pair<HistorySource, Double?>>()
        val days = HashMap<ServiceKind, Pair<HistorySource, Double?>>()
        val statuses = HashMap<ServiceKind, HistoryStatus>()
        for (source in sources) {
            val present = presence.getOrPut(source.ecu.address) { answers(source.ecu) }
            val value = if (present) softly { brand?.readData(source.ecu, source.item, brandUds) } else null
            val status = when {
                !present -> HistoryStatus.UNIT_ABSENT
                value?.value == null -> HistoryStatus.NOT_SUPPORTED
                else -> HistoryStatus.OK
            }
            when (source) {
                is HistorySource.CrashCount ->
                    crashes += CrashCountReading(source, value?.value?.takeIf { status == HistoryStatus.OK }?.toInt(), status)
                is HistorySource.ServiceDistance -> {
                    val km = value?.value?.let { v -> CounterUnits.toKm(value.unit)?.let { it * v } }
                    distances[source.service] = source to km
                    if (status != HistoryStatus.OK) statuses.merge(source.service, status, ::worse)
                }
                is HistorySource.ServiceDays -> {
                    days[source.service] = source to value?.value
                    if (status != HistoryStatus.OK) statuses.merge(source.service, status, ::worse)
                }
            }
        }
        val services = (distances.keys + days.keys).sortedBy { it.ordinal }.map { kind ->
            service(kind, distances[kind], days[kind], statuses[kind], currentKm)
        }
        for (ecu in sources.map { it.ecu }.distinctBy { it.address }) {
            if (presence[ecu.address] == true) softly { uds.leaveExtendedSession(ecu.address) }
        }
        notes += catalog?.notes(vehicle) ?: emptyList()

        val points = faults.flatMap { f ->
            f.occurrences.mapNotNull { o ->
                val km = o.km ?: return@mapNotNull null
                val date = o.date ?: return@mapNotNull null
                TimelinePoint(date, km, TimelineEvent.Fault(f.module, f.dtc.code, o.record), verified = mileageFit(f).verified)
            }
        } + services.mapNotNull { s ->
            val km = s.kmAtReset ?: return@mapNotNull null
            val date = s.dateOfReset ?: return@mapNotNull null
            TimelinePoint(date, km, TimelineEvent.Service(s.module, s.service), verified = s.verified)
        }
        val earliest = CalendarDate(vehicle.modelYear?.minus(1) ?: EARLIEST_UNKNOWN_YEAR, 1, 1)
        val timeline = MileageTimeline(tolerance).check(points, today, earliest)
        return VehicleHistory(faults, crashes, services, stamps(faults), timeline, today, notes)
    }

    private fun worse(a: HistoryStatus, b: HistoryStatus): HistoryStatus = if (a.ordinal >= b.ordinal) a else b

    private fun service(
        kind: ServiceKind,
        distance: Pair<HistorySource, Double?>?,
        days: Pair<HistorySource, Double?>?,
        status: HistoryStatus?,
        currentKm: Double?,
    ): ServiceReset {
        val kmSince = distance?.second
        val daysSince = days?.second?.toInt()
        // A distance since the reset above the whole mileage, or days before the age of cars, is a wrong decoding.
        val implausible = (kmSince != null && currentKm != null && kmSince > currentKm + tolerance.at(currentKm)) ||
            (daysSince != null && (daysSince < 0 || daysSince > MAX_DAYS_SINCE_SERVICE))
        val module = (distance ?: days)!!.first.ecu.let { "${it.code} ${it.name}" }
        val verified = listOfNotNull(distance?.first, days?.first).all { it.item.fit.verified }
        if (implausible) return ServiceReset(kind, kmSince, daysSince, null, null, HistoryStatus.IMPLAUSIBLE, verified, module)
        val kmAt = if (kmSince != null && currentKm != null) (currentKm - kmSince).coerceAtLeast(0.0) else null
        val dateAt = if (daysSince != null && today != null) today.plusDays(-daysSince.toLong()) else null
        val overall = if (kmSince == null && daysSince == null) status ?: HistoryStatus.NOT_SUPPORTED else HistoryStatus.OK
        return ServiceReset(kind, kmSince, daysSince, kmAt, dateAt, overall, verified, module)
    }

    private fun mileageFit(f: FaultHistory): DataFit {
        val did = f.mileageDid ?: return DataFit.MEASURED
        return knownMileage(f.ecu, did)?.item?.fit ?: DataFit.MEASURED
    }

    private fun stamps(faults: List<FaultHistory>): List<CounterReading> = faults.flatMap { f ->
        val did = f.mileageDid ?: return@flatMap emptyList()
        f.occurrences.mapNotNull { o ->
            val km = o.km ?: return@mapNotNull null
            if (km <= 0.0) return@mapNotNull null
            val source = CounterSource(
                id = "fault.${f.ecu.code}.${f.dtc.code}.${o.record}",
                kind = CounterKind.DISTANCE,
                role = CounterRole.EVENT_STAMP,
                label = CoreMessages.HISTORY_FAULT_STAMP.text(f.dtc.code, o.record),
                origin = CounterOrigin.FaultRecord(f.ecu, f.dtc.code, o.record, did, mileageFit(f)),
                provenance = "UDS 0x19 0x04 snapshot record ${o.record}, identifier ${did.hex4()}",
            )
            CounterReading(source, f.module, km, ReadingStatus.OK)
        }
    }

    /** The brand's running-total rows for the car being read: known ways to decode a snapshot field. */
    private var totalRows: List<CounterOrigin.BrandData> = emptyList()

    /** A counter row of the brand for this unit and identifier: a known way to decode a snapshot field. */
    private fun knownMileage(ecu: EcuDescriptor, did: Int): CounterOrigin.BrandData? =
        totalRows.firstOrNull { it.ecu.address == ecu.address && it.item.did == did }

    /** The faults of one unit, with the identifiers read live from it kept for every fault. */
    private inner class UnitReader(val ecu: EcuDescriptor, val vehicle: VehicleContext, val currentKm: Double?) {
        val address = ecu.address
        private val live = HashMap<Int, ByteArray?>()

        /** Lengths learned from records asked alone, where the last identifier held the rest of the answer. */
        private val learned = HashMap<Int, Int>()
        private var identification: List<Pair<Int, Int>>? = null
        private var identificationAsked = false
        private var extended = false

        suspend fun faults(records: List<Dtc>): List<FaultHistory> {
            val out = ArrayList<FaultHistory>()
            try {
                for (dtc in records) out += fault(dtc) ?: continue
            } finally {
                if (extended) softly { uds.leaveExtendedSession(address) }
            }
            return identify(out)
        }

        private suspend fun fault(dtc: Dtc): FaultHistory? {
            val code = DtcCodec.parse(dtc.code) ?: return null
            val number = (code shl 8) or ((dtc.failureType ?: 0) and 0xFF)
            val body = try {
                inSession { uds.readDtcSnapshotRecords(address, number, ALL_RECORDS) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TransportException) {
                throw e
            } catch (e: NegativeResponseException) {
                val problem = if (e.nrc == NRC_OUT_OF_RANGE) CoreMessages.HISTORY_NO_SNAPSHOT.text()
                else CoreMessages.HISTORY_SNAPSHOT_REFUSED.text(e.message)
                return FaultHistory(ecu, dtc, number, emptyList(), extendedData(number), problem = problem)
            } catch (e: Exception) {
                if (e.cause is TransportException) throw e
                return FaultHistory(ecu, dtc, number, emptyList(), problem = CoreMessages.HISTORY_SNAPSHOT_REFUSED.text(e.message))
            }
            var parse = parseMeasuring(body, singleRecord = false) ?: return FaultHistory(
                ecu, dtc, number, emptyList(), extendedData(number), problem = CoreMessages.HISTORY_SNAPSHOT_REFUSED.text("short answer"),
            )
            // Where an identifier's length is unknown, the record it stopped in is asked alone: its last identifier
            // then holds what is left, which gives the length, and the whole answer is split again with it.
            val singles = HashMap<Int, SnapshotRecord>()
            val asked = HashSet<Int>()
            suspend fun askAlone(n: Int): SnapshotParse? {
                if (!asked.add(n)) return null
                val one = softly { inSession { uds.readDtcSnapshotRecords(address, number, n) } } ?: return null
                val p = parseMeasuring(one, singleRecord = true) ?: return null
                for (r in p.records.filter { it.complete }) {
                    singles[r.number] = r
                    r.fields.lastOrNull()?.let { learned[it.did] = it.data.size }
                }
                return p
            }
            while (parse.missingLength != null) {
                val stuck = parse.stuckRecord ?: break
                val alone = askAlone(stuck) ?: break
                if (alone.missingLength != null) break
                parse = parseMeasuring(body, singleRecord = false) ?: break
            }
            var problem: String? = null
            var unparsed: ByteArray? = null
            if (parse.missingLength != null) {
                // The records the unit lists that the answer could not reach are asked one by one as well.
                val listed = snapshotNumbers(number)
                for (n in listed.orEmpty()) if (parse.records.none { it.number == n && it.complete }) askAlone(n)
                val covered = listed != null && listed.all { n -> singles.containsKey(n) || parse.records.any { it.number == n && it.complete } }
                if (!covered) {
                    problem = CoreMessages.HISTORY_SNAPSHOT_PARTIAL.text(parse.missingLength!!.hex4())
                    unparsed = parse.rest
                }
            }
            // A complete reading of a record wins over a partial one of the same record.
            val records = (parse.records + singles.values).sortedBy { !it.complete }.distinctBy { it.number }.sortedBy { it.number }
            if (records.isEmpty() && problem == null) problem = CoreMessages.HISTORY_NO_SNAPSHOT.text()
            val occurrences = records.map { FaultOccurrence(it.number, null, null, it.fields, it.complete) }
            return FaultHistory(ecu, dtc, number, occurrences, extendedData(number), problem = problem, unparsed = unparsed)
        }

        /** Parses [body], reading the identifiers whose length is needed live from the unit, each once. */
        private suspend fun parseMeasuring(body: ByteArray, singleRecord: Boolean): SnapshotParse? {
            if (body.size < 4) return null
            val tried = HashSet<Int>()
            while (true) {
                val lengths = learned + live.entries.mapNotNull { (did, data) -> data?.let { did to it.size } }.toMap()
                val parse = SnapshotParser.parse(body, lengths, singleRecord)
                val missing = parse.missingLength ?: return parse
                if (!tried.add(missing) || liveValue(missing) == null) return parse
            }
        }

        private suspend fun liveValue(did: Int): ByteArray? {
            if (live.containsKey(did)) return live[did]
            val data = try {
                inSession { uds.readDataByIdentifier(address, did) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: TransportException) {
                throw e
            } catch (e: Exception) {
                if (e.cause is TransportException) throw e
                null
            }
            live[did] = data
            return data
        }

        private suspend fun snapshotNumbers(number: Int): List<Int>? {
            if (!identificationAsked) {
                identificationAsked = true
                identification = try {
                    inSession { uds.readDtcSnapshotIdentification(address) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TransportException) {
                    throw e
                } catch (e: Exception) {
                    if (e.cause is TransportException) throw e
                    null
                }
            }
            return identification?.filter { it.first == number }?.map { it.second }?.takeIf { it.isNotEmpty() }
        }

        private suspend fun extendedData(number: Int): ByteArray? = try {
            val body = inSession { uds.readDtcExtendedData(address, number, ALL_RECORDS) }
            if (body.size > 4) body.copyOfRange(4, body.size) else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: TransportException) {
            throw e
        } catch (e: Exception) {
            if (e.cause is TransportException) throw e
            null
        }

        /**
         * Finds the mileage and date identifiers of this unit's snapshots and decodes every occurrence with them. An
         * identifier counts only when its snapshot data has the length of its live value (one field, one layout).
         */
        private suspend fun identify(faults: List<FaultHistory>): List<FaultHistory> {
            val dids = faults.flatMap { f -> f.occurrences.flatMap { o -> o.fields.map { it.did } } }.distinct()
            var mileage: Pair<Int, (ByteArray) -> Double?>? = null
            var date: Pair<Int, DateLayout>? = null
            for (did in dids) {
                val sizes = faults.flatMap { f -> f.occurrences.flatMap { o -> o.fields.filter { it.did == did }.map { it.data.size } } }.toSet()
                val known = knownMileage(ecu, did)
                if (mileage == null && known != null) {
                    mileage = did to { data: ByteArray ->
                        runCatching { known.item.decode(data) }.getOrNull()?.let { CounterReader.normalize(dummy(known), "", it).value }
                    }
                }
                val data = liveValue(did) ?: continue
                if (sizes != setOf(data.size)) continue
                if (mileage == null) FieldIdentifier.mileage(data, currentKm)?.let { layout -> mileage = did to layout::decode }
                if (date == null) FieldIdentifier.date(data, today)?.let { layout -> date = did to layout }
            }
            val m = mileage
            val d = date
            if (m == null && d == null) return faults
            return faults.map { f ->
                f.copy(
                    mileageDid = m?.first,
                    dateDid = d?.first,
                    occurrences = f.occurrences.map { o ->
                        o.copy(
                            km = m?.let { (did, decode) -> o.fields.firstOrNull { it.did == did }?.data?.let(decode) },
                            date = d?.let { (did, layout) -> o.fields.firstOrNull { it.did == did }?.data?.let(layout::decode) },
                        )
                    },
                )
            }
        }

        private fun dummy(origin: CounterOrigin.BrandData) = CounterSource(
            "history.${origin.item.did.hex4()}", CounterKind.DISTANCE, CounterRole.EVENT_STAMP, origin.item.name, origin, "",
        )

        /** Runs [block]; on "not in the active session" opens the extended session once (stated reason) and retries. */
        private suspend fun <T> inSession(block: suspend () -> T): T = try {
            block()
        } catch (e: NegativeResponseException) {
            if (extended || e.nrc !in SESSION_NRCS) throw e
            uds.enterExtendedSession(address, SessionReason.REQUESTED_BY_UNIT)
            extended = true
            block()
        }
    }

    private suspend fun answers(ecu: EcuDescriptor): Boolean {
        val adjustable = uds as? UdsTimeoutAdjustable
        val probes = if (adjustable == null) listOf(uds) else listOf(adjustable.withTimeout(probeTimeoutMs), adjustable.patiently())
        for (probe in probes) {
            try {
                probe.testerPresent(ecu.address)
                return true
            } catch (e: NegativeResponseException) {
                return true
            } catch (e: NoResponseException) {
                continue
            } catch (e: CancellationException) {
                throw e
            } catch (e: TransportException) {
                throw e
            } catch (e: Exception) {
                if (e.cause is TransportException) throw e
            }
        }
        return false
    }

    /** Runs [block]; a lost adapter and cancellation propagate, any other failure gives null. */
    private suspend fun <T> softly(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: TransportException) {
        throw e
    } catch (e: Exception) {
        if (e.cause is TransportException) throw e
        null
    }

    companion object {
        const val MAX_FAULTS_PER_UNIT = 30
        private const val ALL_RECORDS = 0xFF
        private const val NRC_OUT_OF_RANGE = 0x31

        /** "Sub-function / service not supported in the active session". */
        private val SESSION_NRCS = setOf(0x7E, 0x7F)

        /** A service reset longer ago than this (30 years) is a wrong decoding, not a car's history. */
        private const val MAX_DAYS_SINCE_SERVICE = 30 * 366

        /** Without a model year, records dated before this year are taken as a clock that was never set. */
        private const val EARLIEST_UNKNOWN_YEAR = 2000
    }
}

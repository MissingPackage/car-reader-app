package io.carreader.core.uds

import io.carreader.core.link.EcuAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Which units this connection put in the extended session, shared by every client of the connection (scan, live
 * data and mileage check, and the short-timeout copies used for probing).
 *
 * A unit leaves the extended session by itself when nothing is asked of it for the S3 time (ISO 14229-2: 5 s), so
 * an entry older than [S3_MARGIN_MS] is not relied on for reading: the session is opened again when needed.
 *
 * Handing back relies on nothing: every unit that was sent `10 03` gets `10 01`, however long ago that was and
 * whether or not the `10 03` was answered. The unit's timer is restarted by requests this class does not see
 * (the functional OBD-II requests of live data, requests whose answer was lost), so its own fall-back cannot be
 * counted on; `10 01` to a unit already in the default session changes nothing.
 */
class ExtendedSessions(
    /** Called before every `10 03`, with the reason: the gate lets the request through only after this. */
    private val permit: suspend (EcuAddress, SessionReason) -> Unit = { _, _ -> },
    private val clock: () -> Long = { 0L },
) {
    private val lock = Mutex()
    /** Unit that was sent `10 03` -> time of the last request it answered since. */
    private val open = LinkedHashMap<EcuAddress, Long>()

    private fun alive(target: EcuAddress): Boolean = open[target]?.let { clock() - it < S3_MARGIN_MS } == true

    /** Units that were sent `10 03` and have not been handed back yet. */
    suspend fun openUnits(): List<EcuAddress> = lock.withLock { open.keys.toList() }

    internal suspend fun touch(target: EcuAddress) = lock.withLock {
        if (alive(target)) open[target] = clock()
    }

    internal suspend fun enter(target: EcuAddress, reason: SessionReason, client: UdsClient) = lock.withLock {
        if (alive(target)) {
            open[target] = clock()
            return@withLock
        }
        permit(target, reason)
        // Recorded before it is sent: a request that was cancelled, or whose answer was lost, may have reached
        // the unit all the same, and the unit is then owed a `10 01`. Only the unit's own refusal takes it back.
        open[target] = clock()
        try {
            client.startSession(target, UdsSession.EXTENDED)
        } catch (e: NegativeResponseException) {
            open.remove(target)
            throw e
        }
        open[target] = clock()
    }

    internal suspend fun leave(target: EcuAddress, client: UdsClient) = lock.withLock {
        if (open.remove(target) != null) client.startSession(target, UdsSession.DEFAULT)
    }

    /**
     * Hands every unit still in the extended session back in the default one. Runs to its end even when the
     * caller is cancelled (a screen closed in the middle of a read must not leave units behind).
     */
    suspend fun leaveAll(client: UdsClient) = withContext(NonCancellable) {
        for (target in openUnits()) {
            try {
                leave(target, client)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The unit falls back by itself after the S3 time; nothing else to do.
            }
        }
    }

    companion object {
        /** S3 is 5000 ms; one second of margin for the transport's delays. */
        const val S3_MARGIN_MS = 4000L
    }
}

/**
 * A [UdsClient] that keeps the session state per unit in [sessions] instead of per read: `10 03` goes out once
 * per unit while the session lasts, `10 01` only to units that received `10 03`, and every request to a unit keeps
 * its entry alive (any request restarts the unit's S3 timer).
 */
class SessionTrackingUdsClient(
    private val inner: UdsClient,
    val sessions: ExtendedSessions,
) : UdsClient, UdsTimeoutAdjustable {

    override fun withTimeout(timeoutMs: Long): UdsClient =
        SessionTrackingUdsClient((inner as? UdsTimeoutAdjustable)?.withTimeout(timeoutMs) ?: inner, sessions)

    override fun patiently(): UdsClient = SessionTrackingUdsClient((inner as? UdsTimeoutAdjustable)?.patiently() ?: inner, sessions)

    override suspend fun startSession(target: EcuAddress, session: UdsSession) {
        // Callers that do not give a reason get the plain request (the gate refuses a `10 03` without a permit).
        when (session) {
            UdsSession.DEFAULT -> sessions.leave(target, inner)
            UdsSession.EXTENDED -> inner.startSession(target, session)
        }
    }

    override suspend fun enterExtendedSession(target: EcuAddress, reason: SessionReason) = sessions.enter(target, reason, inner)

    override suspend fun leaveExtendedSession(target: EcuAddress) = sessions.leave(target, inner)

    /** Every unit this connection opened the extended session on goes back to the default one. */
    suspend fun leaveAllExtendedSessions() = sessions.leaveAll(inner)

    override suspend fun testerPresent(target: EcuAddress) = tracked(target) { inner.testerPresent(target) }

    override suspend fun readDataByIdentifier(target: EcuAddress, did: Int): ByteArray =
        tracked(target) { inner.readDataByIdentifier(target, did) }

    override suspend fun readDataByLocalIdentifier(target: EcuAddress, localId: Int): ByteArray =
        tracked(target) { inner.readDataByLocalIdentifier(target, localId) }

    override suspend fun readDtcsByStatus(target: EcuAddress, statusMask: Int): List<UdsDtcRecord> =
        tracked(target) { inner.readDtcsByStatus(target, statusMask) }

    override suspend fun readKwpDtcs(target: EcuAddress): List<KwpDtcRecord> = tracked(target) { inner.readKwpDtcs(target) }

    override suspend fun writeDataByIdentifier(target: EcuAddress, did: Int, data: ByteArray) =
        tracked(target) { inner.writeDataByIdentifier(target, did, data) }

    override suspend fun readDtcSnapshotIdentification(target: EcuAddress): List<Pair<Int, Int>> =
        tracked(target) { inner.readDtcSnapshotIdentification(target) }

    override suspend fun readDtcSnapshotRecords(target: EcuAddress, dtc: Int, record: Int): ByteArray =
        tracked(target) { inner.readDtcSnapshotRecords(target, dtc, record) }

    override suspend fun readDtcExtendedData(target: EcuAddress, dtc: Int, record: Int): ByteArray =
        tracked(target) { inner.readDtcExtendedData(target, dtc, record) }

    override suspend fun clearDiagnosticInformation(target: EcuAddress, group: Int) =
        tracked(target) { inner.clearDiagnosticInformation(target, group) }

    /** A unit that answered (positively or negatively) restarted its S3 timer. */
    private suspend fun <T> tracked(target: EcuAddress, block: suspend () -> T): T {
        try {
            return block().also { sessions.touch(target) }
        } catch (e: NegativeResponseException) {
            sessions.touch(target)
            throw e
        }
    }
}

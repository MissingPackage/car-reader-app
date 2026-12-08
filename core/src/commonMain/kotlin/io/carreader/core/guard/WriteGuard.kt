package io.carreader.core.guard

import io.carreader.core.link.AdapterInfo
import io.carreader.core.link.BusActivity
import io.carreader.core.link.BusProtocol
import io.carreader.core.link.CanBus
import io.carreader.core.link.DiagnosticLink
import io.carreader.core.link.EcuAddress
import io.carreader.core.link.EcuResponse
import io.carreader.core.link.RequestOptions
import io.carreader.core.text.CoreMessages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** What a mutating operation does, for checks, confirmation text, the audit log and the permit scope. */
enum class MutationKind(val label: String, val serviceIds: Set<Int>) {
    CLEAR_EMISSION_DTC("Clear OBD-II emission DTCs (service 04)", setOf(0x04)),
    CLEAR_ECU_DTC("Clear ECU DTCs (UDS/KWP 14)", setOf(0x14)),
    WRITE_DATA("Write data by identifier (UDS 2E)", setOf(0x2E)),
    ROUTINE("Routine control (UDS 31)", setOf(0x31)),

    /**
     * A change to a non-default read session (UDS 10 03). Not a write, and never approved through
     * [WriteGuard.execute]: the gate lets it through only with a stated reason ([GatedLink.permitExtendedSession]).
     */
    SESSION_CHANGE("Diagnostic session change (UDS 10)", setOf(0x10)),
    ;

    /**
     * The operation erases records the car holds (fault codes, freeze frames, monitor results). [WriteGuard.execute]
     * runs it only after those records were read from the car and saved in the audit log.
     */
    val erasesRecords: Boolean get() = this == CLEAR_EMISSION_DTC || this == CLEAR_ECU_DTC
}

data class MutationRequest(
    val kind: MutationKind,
    /** The only address the permit lets the mutating service reach. */
    val target: EcuAddress,
    /** Who is affected, for people, e.g. "01 Engine (7E0)" or "All emission ECUs". */
    val targetLabel: String,
    /** One-line human description shown in the confirmation dialog. */
    val description: String,
)

/** Result of one safety check. [Warn] is shown to the user but does not block. */
sealed interface CheckResult {
    data object Pass : CheckResult
    data class Warn(val reason: String) : CheckResult
    data class Fail(val reason: String) : CheckResult
}

/** One precondition a mutation must satisfy. Implementations are composable and individually testable. */
interface SafetyCheck {
    val name: String
    suspend fun evaluate(request: MutationRequest, context: GuardContext): CheckResult
}

/** Read-only view the checks use to probe the vehicle. Read requests pass the gate without a permit. */
interface GuardContext {
    val adapter: AdapterInfo?
    val busProtocol: BusProtocol?
    suspend fun vehicleSpeedKmh(): Int?
    suspend fun engineRpm(): Int?
    suspend fun batteryVoltage(): Double?
}

/** Port: asks the user to confirm a mutation. The Android UI implements it with a dialog. */
fun interface ConfirmationPort {
    suspend fun confirm(request: MutationRequest, checks: List<Pair<String, CheckResult>>): Boolean
}

/**
 * Port: durable record of every mutation attempt and its outcome. [record] throws when the event could not be
 * stored. The guard decides what that means: an outcome that cannot be recorded changes nothing, but the records
 * read before a clear are a precondition, and the clear does not run when they were not stored.
 */
fun interface AuditLog {
    suspend fun record(event: AuditEvent)
}

data class AuditEvent(
    val timestampMs: Long,
    val request: MutationRequest,
    val outcome: String,
    val checks: List<Pair<String, CheckResult>> = emptyList(),
    /** What was read from the car for this event: the records saved before a clear, or what was read back after it. */
    val details: String? = null,
)

/** User-level switch. Implementations must default to disabled: test builds run on real cars. */
interface GuardPolicy {
    val mutationsEnabled: Boolean
    val allowedKinds: Set<MutationKind>
    fun allows(kind: MutationKind): Boolean = mutationsEnabled && kind in allowedKinds

    /** Never allows anything. */
    object Disabled : GuardPolicy {
        override val mutationsEnabled = false
        override val allowedKinds = emptySet<MutationKind>()
    }
}

/**
 * Policy of the first test builds: only DTC clears can ever be enabled, and only when the user switched the
 * setting on. Writes and routines stay impossible whatever the setting says.
 */
class ClearOnlyPolicy(private val enabled: () -> Boolean) : GuardPolicy {
    override val mutationsEnabled: Boolean get() = enabled()
    override val allowedKinds = setOf(MutationKind.CLEAR_EMISSION_DTC, MutationKind.CLEAR_ECU_DTC)
}

class GuardDenied(val request: MutationRequest?, val reasons: List<String>) :
    Exception("Blocked ${request?.kind ?: "request"}: ${reasons.joinToString("; ")}")

/**
 * Proof, carried in the coroutine context, that [WriteGuard.execute] approved one mutation. It is scoped to
 * the coroutine running the action (not global), to the approved service ids and to the approved target.
 */
class MutationPermit internal constructor(val request: MutationRequest, internal val guard: WriteGuard) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<MutationPermit>

    fun covers(target: EcuAddress, sid: Int): Boolean = sid in request.kind.serviceIds && target == request.target
}

/**
 * The single gate for every mutating request. [GatedLink] (handed to all upper layers) refuses state-changing
 * requests unless they run inside [execute], which runs the policy, every [SafetyCheck], the user confirmation,
 * every check again (the dialog may stay open for minutes), and audits every exit.
 *
 * An operation that erases records ([MutationKind.erasesRecords]) also needs evidence: the records are read from
 * the car and saved in the audit log first, and the operation does not run when they cannot be read. They are
 * read again afterwards, so the log shows what the car held before and what it holds after.
 */
class WriteGuard(
    private val policy: GuardPolicy,
    private val checks: List<SafetyCheck>,
    private val confirmation: ConfirmationPort,
    private val audit: AuditLog,
    private val clock: () -> Long,
) {
    private val mutex = Mutex()

    /**
     * @param evidence reads, with read-only requests, the records [action] is about to erase and returns them as
     * text for the audit log. Mandatory for [MutationKind.erasesRecords]; it throws when the records cannot be read.
     */
    suspend fun <T> execute(
        request: MutationRequest,
        context: GuardContext,
        evidence: (suspend () -> String)? = null,
        action: suspend () -> T,
    ): T {
        check(currentCoroutineContext()[MutationPermit] == null) { "Nested WriteGuard.execute is not allowed" }
        return mutex.withLock {
            var results: List<Pair<String, CheckResult>> = emptyList()
            var attempted = false
            try {
                if (!policy.allows(request.kind)) {
                    throw GuardDenied(request, listOf(CoreMessages.DISABLED.text()))
                }
                if (request.kind.erasesRecords && evidence == null) {
                    throw GuardDenied(request, listOf(NO_EVIDENCE))
                }
                results = runChecks(request, context)
                if (!confirmation.confirm(request, results)) {
                    throw GuardDenied(request, listOf(CoreMessages.CANCELLED.text()))
                }
                results = runChecks(request, context)
                if (evidence != null) saveEvidence(request, evidence)
                currentCoroutineContext().ensureActive()
                // From here the request can leave the phone. What follows runs to its end even when the caller is
                // cancelled (the screen closed, the user disconnected): a request is never abandoned half-way with
                // its outcome unrecorded, and the car is read again whatever happened, because a request that
                // failed on the way back may have been carried out all the same.
                withContext(NonCancellable) {
                    attempted = true
                    val outcome = runCatching { withContext(MutationPermit(request, this@WriteGuard)) { action() } }
                    val failure = outcome.exceptionOrNull()
                    val text = if (failure == null) "executed" else "failed, result unknown: ${failure::class.simpleName}: ${failure.message}"
                    safeAudit(AuditEvent(clock(), request, text, results))
                    if (evidence != null) readBack(request, evidence)
                    outcome.getOrThrow()
                }
            } catch (e: Throwable) {
                if (!attempted) {
                    val outcome = when (e) {
                        is GuardDenied -> "denied: ${e.reasons.joinToString("; ")}"
                        is CancellationException -> "cancelled"
                        else -> "failed: ${e::class.simpleName}: ${e.message}"
                    }
                    // A cancelled caller could not write anything: the entry is written all the same.
                    withContext(NonCancellable) { safeAudit(AuditEvent(clock(), request, outcome, results)) }
                }
                throw e
            }
        }
    }

    /** Reads what is about to be erased and records it; the operation is refused when that fails. */
    private suspend fun saveEvidence(request: MutationRequest, evidence: suspend () -> String) {
        val saved = try {
            evidence()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw GuardDenied(request, listOf(CoreMessages.EVIDENCE_UNREADABLE.text(e.message ?: e::class.simpleName)))
        }
        // Unlike other audit entries this one is a precondition: nothing is erased unless its record was written.
        try {
            audit.record(AuditEvent(clock(), request, "saved before clearing", details = saved))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw GuardDenied(request, listOf(CoreMessages.EVIDENCE_NOT_SAVED.text(e.message ?: e::class.simpleName)))
        }
    }

    /** After the operation: what the car holds now. A failure here is recorded and changes nothing. */
    private suspend fun readBack(request: MutationRequest, evidence: suspend () -> String) {
        val event = try {
            AuditEvent(clock(), request, "read back after clearing", details = evidence())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AuditEvent(clock(), request, "read back after clearing failed: ${e.message ?: e::class.simpleName}")
        }
        safeAudit(event)
    }

    private suspend fun runChecks(request: MutationRequest, context: GuardContext): List<Pair<String, CheckResult>> {
        val results = checks.map { check ->
            val result = try {
                check.evaluate(request, context)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                CheckResult.Fail(CoreMessages.NOT_VERIFIED.text(check.name, e.message))
            }
            check.name to result
        }
        val failures = results.mapNotNull { (_, r) -> (r as? CheckResult.Fail)?.reason }
        if (failures.isNotEmpty()) throw GuardDenied(request, failures)
        return results
    }

    internal suspend fun recordSessionChange(target: EcuAddress, reason: String) {
        val request = MutationRequest(
            MutationKind.SESSION_CHANGE, target, "0x${target.requestId.toString(16).uppercase()}",
            "Extended diagnostic session for reading: $reason",
        )
        safeAudit(AuditEvent(clock(), request, "session opened"))
    }

    internal suspend fun recordGateDenial(target: EcuAddress, sid: Int) {
        val request = MutationRequest(
            MutationKind.entries.firstOrNull { sid in it.serviceIds } ?: MutationKind.WRITE_DATA,
            target,
            "0x${target.requestId.toString(16).uppercase()}",
            "Unguarded state-changing request, service 0x${sid.toString(16).uppercase()}",
        )
        safeAudit(AuditEvent(clock(), request, "denied at gate"))
    }

    companion object {
        val NO_EVIDENCE: String = CoreMessages.NO_EVIDENCE.text()
    }

    private suspend fun safeAudit(event: AuditEvent) {
        try {
            audit.record(event)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // An audit failure must never turn a successful operation into a reported failure (or vice versa).
        }
    }
}

/**
 * Decorator over the adapter driver: the only [DiagnosticLink] the rest of the app receives.
 * Implemented explicitly (no delegation) so any new port method must be gated consciously.
 */
class GatedLink(private val inner: DiagnosticLink, private val guard: WriteGuard) : GatedDiagnosticLink {
    private val sessionPermits = HashMap<EcuAddress, String>()
    private val sessionLock = Mutex()

    /**
     * Lets one request for a non-default read session (`10 03`) through to [target]. A session change writes
     * nothing, but it changes the unit's state, so the gate passes it only where a stated [reason] exists: the
     * table row being read declares that it needs the session, or the unit itself answered that the service is
     * not available in the active session. Each permit is used once and recorded in the audit log.
     */
    suspend fun permitExtendedSession(target: EcuAddress, reason: String) {
        sessionLock.withLock { sessionPermits[target] = reason }
    }

    private suspend fun takeSessionPermit(target: EcuAddress): String? = sessionLock.withLock { sessionPermits.remove(target) }

    override suspend fun initialize() = inner.initialize()
    override val busProtocol get() = inner.busProtocol
    override val adapterInfo get() = inner.adapterInfo
    override suspend fun readBatteryVoltage() = inner.readBatteryVoltage()
    override suspend fun close() = inner.close()
    /** Listening transmits nothing, so it needs no permit. */
    override suspend fun listen(bus: CanBus, durationMs: Long): BusActivity? = inner.listen(bus, durationMs)
    override val secondBusActivity: BusActivity? get() = inner.secondBusActivity

    override suspend fun request(target: EcuAddress, payload: ByteArray, options: RequestOptions): List<EcuResponse> {
        require(payload.isNotEmpty()) { "Empty diagnostic request" }
        if (ReadOnlyServices.opensReadSession(payload)) {
            val reason = takeSessionPermit(target)
            if (reason == null) {
                guard.recordGateDenial(target, 0x10)
                throw GuardDenied(
                    null,
                    listOf("Diagnostic session change to 0x${target.requestId.toString(16).uppercase()} without a stated reason"),
                )
            }
            guard.recordSessionChange(target, reason)
        } else if (!ReadOnlyServices.isReadOnly(payload)) {
            val sid = payload[0].toInt() and 0xFF
            val permit = currentCoroutineContext()[MutationPermit]
            if (permit == null || permit.guard !== guard || !permit.covers(target, sid)) {
                guard.recordGateDenial(target, sid)
                throw GuardDenied(
                    permit?.request,
                    listOf("Service 0x${sid.toString(16).uppercase()} to 0x${target.requestId.toString(16).uppercase()} is not covered by an approved operation"),
                )
            }
        }
        return inner.request(target, payload, options)
    }
}

/** Marker: a link whose state-changing requests are gated. Protocol clients should require this type. */
interface GatedDiagnosticLink : DiagnosticLink

/**
 * Allow-list of requests that cannot change ECU state. Everything else needs a [MutationPermit].
 * Allow-list rather than deny-list: an unknown or manufacturer service is treated as mutating.
 */
object ReadOnlyServices {
    private val readServices = setOf(
        0x01, 0x02, 0x03, 0x05, 0x06, 0x07, 0x09, 0x0A, // SAE J1979 read services
        0x19, // UDS ReadDTCInformation
        0x22, // UDS ReadDataByIdentifier
        0x3E, // TesterPresent
        0x17, 0x18, // KWP2000 ReadStatusOfDTC / ReadDTCByStatus
        0x1A, // KWP2000 ReadEcuIdentification
        0x21, // KWP2000 ReadDataByLocalIdentifier
    )

    /** DiagnosticSessionControl sub-functions that go back to the default session: what a unit does by itself after a few seconds. */
    private val defaultSessions = setOf(
        0x01, // UDS default
        0x81, // KWP2000 default diagnostic mode [VERIFY against ISO 14230-3 before KWP support]
    )

    /** Sub-functions that open a session in which more can be read (and nothing else is asked for). */
    private val extendedReadSessions = setOf(
        0x03, // UDS extended
        0x89, // KWP2000 VAG extended diagnostic mode [VERIFY]
    )

    /**
     * Requests that pass the gate with no permit at all: reads, and the return to the default session. Opening a
     * non-default session is not in this list ([opensReadSession]).
     */
    fun isReadOnly(payload: ByteArray): Boolean {
        val sid = payload[0].toInt() and 0xFF
        if (sid in readServices) return true
        if (sid == 0x10 && payload.size >= 2) {
            val sub = payload[1].toInt() and 0xFF
            // UDS sub-functions use bit 7 as suppressPosRspMsgIndicationBit; KWP modes use the whole byte.
            return sub in defaultSessions || (sub and 0x7F) == 0x01
        }
        return false
    }

    /** `10 03` and its equivalents: allowed only with a session permit ([GatedLink.permitExtendedSession]). */
    fun opensReadSession(payload: ByteArray): Boolean {
        if (payload.size < 2 || (payload[0].toInt() and 0xFF) != 0x10) return false
        val sub = payload[1].toInt() and 0xFF
        return sub in extendedReadSessions || (sub and 0x7F) == 0x03
    }
}

package io.carreader.core.coding

import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.guard.GuardRefusal
import io.carreader.core.uds.UdsClient
import io.carreader.core.util.toHex

/**
 * What a control unit says it is, read before its coding is shown or changed: a coding layout belongs to one
 * family of units, so a profile of named settings applies only to a unit that identifies as that family.
 */
data class UnitIdentity(
    /** Spare part number (UDS F187). */
    val partNumber: String = "",
    /** Software version (UDS F189). */
    val softwareVersion: String = "",
    /** The name of the unit's data description in the manufacturer's tools (VW: ASAM/ODX file id, F19E). */
    val dataSet: String = "",
)

/** How much a named coding setting can be trusted on a unit its profile matches. */
enum class SettingStatus {
    /** Written on a car with this profile and seen to work. */
    TESTED,

    /** Reported by owners or guides for this family of units, not tried on a car here. */
    REPORTED,

    /** Sources disagree on where the setting is: shown, never written as a named setting. */
    CONFLICT,

    /** Known to change something unwanted: shown, never written as a named setting. */
    LOCKED,
    ;

    /** Whether the app offers to write the setting by its name. The raw editor is not affected. */
    val writable: Boolean get() = this == TESTED || this == REPORTED
}

/** One value a [CodingSetting] can take: the bits of its field ([CodingSetting.mask]) set to [value]. */
data class CodingOption(val label: String, val value: Int)

/**
 * A named field of a long coding: the bits [mask] of byte [byteIndex]. A single bit is a field with two options
 * (value 0 and value [mask]); a field of several bits (a seat-belt reminder with "Version 1 / Version 2 / Off")
 * has one option per value. [value] and [apply] read and change only the bits of [mask].
 */
data class CodingSetting(
    val key: String,
    val name: String,
    val byteIndex: Int,
    val mask: Int,
    val options: List<CodingOption>,
    val status: SettingStatus,
    /** Where the position comes from, for the screen and the record. */
    val source: String,
    val note: String = "",
) {
    init {
        require(byteIndex >= 0) { "Negative byte index" }
        require(mask in 1..0xFF) { "Mask must cover 1 to 8 bits of one byte" }
        require(options.isNotEmpty()) { "A setting needs its options" }
        require(options.all { it.value and mask.inv() and 0xFF == 0 }) { "Option values must stay within the mask" }
    }

    /** The raw value of the field in [coding], or null when the coding is too short to hold it. */
    fun value(coding: ByteArray): Int? = coding.getOrNull(byteIndex)?.let { it.toInt() and mask }

    /** The option [coding] holds, or null when the field holds a value no option names. */
    fun current(coding: ByteArray): CodingOption? = value(coding)?.let { v -> options.firstOrNull { it.value == v } }

    /** [coding] with the field set to [option]; every other bit as it was. */
    fun apply(coding: ByteArray, option: CodingOption): ByteArray {
        require(option in options) { "Option ${option.label} is not one of ${options.map { it.label }}" }
        require(byteIndex < coding.size) { "The coding has ${coding.size} bytes, the setting is in byte $byteIndex" }
        val out = coding.copyOf()
        out[byteIndex] = ((coding[byteIndex].toInt() and mask.inv()) or option.value).toByte()
        return out
    }

    companion object {
        /** A single bit: "Off" with the bit clear, "On" with it set. */
        fun bit(key: String, name: String, byteIndex: Int, bit: Int, status: SettingStatus, source: String, note: String = "", off: String = "Off", on: String = "On"): CodingSetting {
            require(bit in 0..7) { "Bit must be 0..7" }
            val mask = 1 shl bit
            return CodingSetting(key, name, byteIndex, mask, listOf(CodingOption(off, 0), CodingOption(on, mask)), status, source, note)
        }
    }
}

/**
 * Named settings for one family of units. [matches] decides from the unit's identity alone: a profile never applies
 * to a unit that did not identify as its family.
 */
data class CodingProfile(
    val key: String,
    val name: String,
    /** The car and unit the settings were tried on, or "none" when no [SettingStatus.TESTED] setting exists. */
    val reference: String,
    /** Prefixes of [UnitIdentity.dataSet]; empty means any. */
    val dataSets: List<String> = emptyList(),
    /** Prefixes of [UnitIdentity.partNumber]; empty means any. */
    val partNumbers: List<String> = emptyList(),
    val settings: List<CodingSetting>,
) {
    init {
        require(dataSets.isNotEmpty() || partNumbers.isNotEmpty()) { "A profile must name the units it applies to" }
    }

    fun matches(identity: UnitIdentity): Boolean {
        val dataSetOk = dataSets.isEmpty() || dataSets.any { identity.dataSet.isNotEmpty() && identity.dataSet.startsWith(it) }
        val partOk = partNumbers.isEmpty() || partNumbers.any { identity.partNumber.isNotEmpty() && identity.partNumber.startsWith(it) }
        return dataSetOk && partOk
    }
}

/** The profiles a brand knows, most specific first. */
class CodingCatalog(val profiles: List<CodingProfile>) {
    fun profileFor(identity: UnitIdentity): CodingProfile? = profiles.firstOrNull { it.matches(identity) }

    companion object {
        val EMPTY = CodingCatalog(emptyList())
    }
}

/**
 * Port: how one brand reads and writes the long coding of its units. One adapter per brand (VW group: DID 0600 with
 * the workshop "login" F198/F199). The adapter only talks to the unit; the backup, the check that nothing changed in
 * between, the guard and the verification are the session's ([io.carreader.core.session.VehicleSession.writeCoding]),
 * so every brand gets them the same way.
 */
interface LongCodingProtocol {
    /** Units whose coding this adapter can read. */
    fun supports(ecu: EcuDescriptor): Boolean

    /**
     * Why the coding of [ecu] must not be changed by this app, or null when it may be. Emission-relevant units are
     * refused in the core already ([CodingRules]); a brand adds its own here.
     */
    fun refusal(ecu: EcuDescriptor): String? = null

    /** Every data identifier [write] sends to the unit: the guard's permit covers these and no other. */
    val writeIdentifiers: Set<Int>

    val catalog: CodingCatalog get() = CodingCatalog.EMPTY

    suspend fun identity(ecu: EcuDescriptor, uds: UdsClient): UnitIdentity

    suspend fun read(ecu: EcuDescriptor, uds: UdsClient): ByteArray

    /** Sends [coding] to the unit. Runs only inside the guard; throws when the unit refuses any step. */
    suspend fun write(ecu: EcuDescriptor, uds: UdsClient, coding: ByteArray, nowMs: Long)
}

/**
 * Units whose coding is never changed, whatever the brand: those that decide what the car emits. A coding there can
 * switch exhaust aftertreatment or emission monitoring on and off, which is tampering (Regulation (EU) 2024/1257
 * art. 3(45); the feasibility study rules it out).
 */
object CodingRules {
    /** ISO 15765-4 emission-related units: engine, transmission and the other legislated OBD addresses. */
    val EMISSION_UNITS = 0x7E0..0x7E7

    fun refusal(ecu: EcuDescriptor, protocol: LongCodingProtocol): String? = when {
        !ecu.address.extendedId && ecu.address.requestId in EMISSION_UNITS -> CodingMessages.REFUSED_EMISSION.text()
        ecu.obdResponseId != null -> CodingMessages.REFUSED_EMISSION.text()
        else -> protocol.refusal(ecu)
    }
}

/** A coding as read from the car, with what is known about the unit. */
data class CodingSnapshot(
    val ecu: EcuDescriptor,
    val identity: UnitIdentity,
    val coding: ByteArray,
    val profile: CodingProfile?,
    /** Why this unit's coding cannot be changed here; null when it can. */
    val refusal: String?,
) {
    override fun equals(other: Any?): Boolean =
        other is CodingSnapshot && ecu == other.ecu && identity == other.identity && coding.contentEquals(other.coding) &&
            profile == other.profile && refusal == other.refusal

    override fun hashCode(): Int = ((ecu.hashCode() * 31 + identity.hashCode()) * 31 + coding.contentHashCode()) * 31 + refusal.hashCode()
}

/**
 * A coding saved before it was overwritten: what [io.carreader.core.session.VehicleSession.restoreCoding] puts back.
 * Saved for every write, so each earlier state can be restored, the first one being the coding the car came with.
 */
data class CodingBackup(
    val timestampMs: Long,
    val vin: String?,
    val ecuCode: String,
    val requestId: Int,
    val identity: UnitIdentity,
    val coding: ByteArray,
    /** What was about to be written when this was saved. */
    val planned: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is CodingBackup && timestampMs == other.timestampMs && vin == other.vin && ecuCode == other.ecuCode &&
            requestId == other.requestId && identity == other.identity && coding.contentEquals(other.coding) && planned.contentEquals(other.planned)

    override fun hashCode(): Int = (timestampMs.hashCode() * 31 + requestId) * 31 + coding.contentHashCode()

    /** One line for the audit log. */
    fun describe(): String =
        "coding ${coding.toHex("")} part ${identity.partNumber.ifEmpty { "?" }} sw ${identity.softwareVersion.ifEmpty { "?" }}" +
            " data set ${identity.dataSet.ifEmpty { "?" }} -> planned ${planned.toHex("")}"

    /** Whether this backup was taken from the same kind of unit as [identity]: a coding fits one part number only. */
    fun fits(identity: UnitIdentity): Boolean = this.identity.partNumber == identity.partNumber
}

/**
 * Port: durable storage of [CodingBackup]s. [save] returns only once the backup is on the storage device and throws
 * when it could not be stored: the guard then refuses the write.
 */
interface CodingBackupStore {
    suspend fun save(backup: CodingBackup)

    /** The backups of one unit of one car, oldest first. A null [vin] lists the ones saved without a VIN. */
    suspend fun list(vin: String?, requestId: Int): List<CodingBackup>

    /** Keeps backups in memory only: for tests and previews, never for a build that writes to a car. */
    class InMemory : CodingBackupStore {
        private val saved = ArrayList<CodingBackup>()
        override suspend fun save(backup: CodingBackup) { saved += backup }
        override suspend fun list(vin: String?, requestId: Int): List<CodingBackup> =
            saved.filter { it.vin == vin && it.requestId == requestId }.sortedBy { it.timestampMs }
    }
}

/** Byte-level differences between two codings, for the confirmation and the record. */
object CodingDiff {
    /** Indexes of the bytes that differ; a length difference counts every byte past the shorter one. */
    fun changedBytes(before: ByteArray, after: ByteArray): List<Int> =
        (0 until maxOf(before.size, after.size)).filter { before.getOrNull(it) != after.getOrNull(it) }

    /** "byte 3: 0A -> 0E (bit 2 on)" per changed byte. */
    fun describe(before: ByteArray, after: ByteArray): List<String> = changedBytes(before, after).map { i ->
        val b = before.getOrNull(i)?.toInt()?.and(0xFF)
        val a = after.getOrNull(i)?.toInt()?.and(0xFF)
        val bits = if (a != null && b != null) {
            (0..7).filter { ((a xor b) shr it) and 1 == 1 }.joinToString(", ") { bit -> "bit $bit ${if ((a shr bit) and 1 == 1) "on" else "off"}" }
        } else ""
        "byte $i: ${b?.hex() ?: "--"} -> ${a?.hex() ?: "--"}" + if (bits.isEmpty()) "" else " ($bits)"
    }

    private fun Int.hex() = toString(16).uppercase().padStart(2, '0')
}

/** The coding read back after a write is not the one that was written. */
class CodingVerifyException(val written: ByteArray, val readBack: ByteArray) :
    Exception(CodingMessages.VERIFY_FAILED.text(written.toHex(""), readBack.toHex("")))

/** The coding on the car is no longer the one the change was planned on: nothing was written. */
class CodingChangedException(val expected: ByteArray, val found: ByteArray) :
    GuardRefusal(CodingMessages.CHANGED_SINCE_READ.text(expected.toHex(""), found.toHex("")))

/** The coding about to be replaced could not be stored: nothing was written. */
class CodingBackupFailedException(cause: Throwable) :
    GuardRefusal(CodingMessages.BACKUP_NOT_SAVED.text(cause.message ?: cause::class.simpleName), cause)

/** The unit answering is not the one the coding was read from (another part number): nothing was written. */
class CodingUnitChangedException(expected: String, found: String) :
    GuardRefusal(CodingMessages.UNIT_CHANGED.text(expected, found))

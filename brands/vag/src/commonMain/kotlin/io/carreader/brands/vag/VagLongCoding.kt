package io.carreader.brands.vag

import io.carreader.core.brand.EcuDescriptor
import io.carreader.core.brand.EcuProtocol
import io.carreader.core.coding.CodingCatalog
import io.carreader.core.coding.CodingMessages
import io.carreader.core.coding.LongCodingProtocol
import io.carreader.core.coding.UnitIdentity
import io.carreader.core.link.LinkException
import io.carreader.core.uds.NegativeResponseException
import io.carreader.core.uds.SessionReason
import io.carreader.core.uds.UdsClient
import io.carreader.core.util.CivilDate
import kotlinx.coroutines.CancellationException

/**
 * Long coding of VW group units on UDS (MQB, MLB-evo, MEB): the coding is data identifier 0600.
 *
 * Writing follows what VW's own tools send, as documented by clusterleg (coding.py, BSD-2-Clause):
 * ```
 * 10 03                      extended session
 * 2E F1 98 <workshop code>   coding "login": without these two the unit refuses the coding
 * 2E F1 99 <YY MM DD, BCD>   with requestSequenceError (0x24)
 * 2E 06 00 <coding>          the coding
 * ```
 * The workshop code is the one the unit already holds (its coding fingerprint, F1A5), so the fingerprint does not
 * change; the date is today's (UTC). No SecurityAccess is sent: a unit that wants one refuses with 0x33 and nothing
 * is written. Adaptation channels (also 2E, often behind a login) are not part of this.
 */
class VagLongCoding(override val catalog: CodingCatalog = VagCodingCatalog.catalog) : LongCodingProtocol {

    override fun supports(ecu: EcuDescriptor): Boolean = ecu.protocol == EcuProtocol.UDS

    override val writeIdentifiers: Set<Int> = setOf(CODING, WORKSHOP_CODE, CODING_DATE)

    override suspend fun identity(ecu: EcuDescriptor, uds: UdsClient): UnitIdentity = UnitIdentity(
        partNumber = text(uds, ecu, PART_NUMBER),
        softwareVersion = text(uds, ecu, SOFTWARE_VERSION),
        dataSet = text(uds, ecu, ODX_FILE),
    )

    /** 22 0600 in the session the unit is in; in the extended session when the unit says it needs that. */
    override suspend fun read(ecu: EcuDescriptor, uds: UdsClient): ByteArray = try {
        uds.readDataByIdentifier(ecu.address, CODING)
    } catch (e: NegativeResponseException) {
        if (e.nrc !in SESSION_NRCS) throw e
        uds.enterExtendedSession(ecu.address, SessionReason.CODING)
        uds.readDataByIdentifier(ecu.address, CODING)
    }

    override suspend fun write(ecu: EcuDescriptor, uds: UdsClient, coding: ByteArray, nowMs: Long) {
        val address = ecu.address
        uds.enterExtendedSession(address, SessionReason.CODING)
        val workshop = try {
            uds.readDataByIdentifier(address, FINGERPRINT)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw LinkException(CodingMessages.NO_FINGERPRINT.text(e.message ?: e::class.simpleName), e)
        }
        if (workshop.isEmpty()) throw LinkException(CodingMessages.NO_FINGERPRINT.text("empty"))
        try {
            uds.writeDataByIdentifier(address, WORKSHOP_CODE, workshop)
            uds.writeDataByIdentifier(address, CODING_DATE, bcdDate(nowMs))
            uds.writeDataByIdentifier(address, CODING, coding)
        } catch (e: NegativeResponseException) {
            // 0x33 to a coding write: the unit is locked. On 2020+ MQB-evo and MEB cars that is VW's SFD protection,
            // which only an online unlock through VW's servers lifts; this app does not do that.
            if (e.nrc == 0x33) throw LinkException(LOCKED_TEMPLATE.text(e.message), e)
            throw e
        }
    }

    private suspend fun text(uds: UdsClient, ecu: EcuDescriptor, did: Int): String = try {
        uds.readDataByIdentifier(ecu.address, did).decodeToString().filter { it.code in 0x20..0x7E }.trim()
    } catch (e: CancellationException) {
        throw e
    } catch (e: NegativeResponseException) {
        ""
    }

    companion object {
        const val CODING = 0x0600
        const val WORKSHOP_CODE = 0xF198
        const val CODING_DATE = 0xF199
        const val FINGERPRINT = 0xF1A5
        const val PART_NUMBER = 0xF187
        const val SOFTWARE_VERSION = 0xF189
        const val ODX_FILE = 0xF19E

        val LOCKED_TEMPLATE = VagMessages.CODING_LOCKED

        /** Answers after which 0600 is asked again in the extended session. */
        private val SESSION_NRCS = setOf(0x31, 0x7E, 0x7F)

        /** YY MM DD, two BCD digits each. */
        fun bcdDate(nowMs: Long): ByteArray {
            val date = CivilDate.fromEpochMs(nowMs)
            fun bcd(n: Int) = (((n / 10) shl 4) or (n % 10)).toByte()
            return byteArrayOf(bcd(date.year % 100), bcd(date.month), bcd(date.day))
        }
    }
}

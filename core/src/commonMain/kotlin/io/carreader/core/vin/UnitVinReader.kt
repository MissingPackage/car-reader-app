package io.carreader.core.vin

import io.carreader.core.link.DiagnosticLink
import io.carreader.core.link.EcuAddress
import io.carreader.core.link.LinkException
import io.carreader.core.link.RequestOptions
import io.carreader.core.obd2.VinSource
import kotlinx.coroutines.CancellationException

/**
 * Reads the VIN from the units that answered OBD-II, one physical request at a time, for cars whose units do not
 * give it with service 09 PID 02 (the 2008 Fiat 500 of the field log of 2026-12-21 lists PID 04 only). Read
 * services only, both on the WriteGuard allow-list:
 * - UDS ReadDataByIdentifier `22 F190` (ISO 14229-1, data identifier vehicleIdentificationNumber);
 * - KWP2000 ReadEcuIdentification `1A 90` (ISO 14230-3, identification option 0x90, VIN), the service units of
 *   the KWP2000-on-CAN generation use. [VERIFY on a real car: the log does not show which one the Fiat answers]
 *
 * Only responders whose request id follows from the response id are asked: ISO 15765-4 11-bit (request = response
 * - 8, 7E8..7EF) and normal fixed 29-bit addressing (18DAF1xx answers 18DAxxF1). Both are in the identifier ranges
 * ISO 15765 reserves for diagnostics.
 */
class UnitVinReader(private val link: DiagnosticLink) {

    /** The first plausible VIN, with where it came from; null when no unit gave one. */
    suspend fun read(responders: List<Int>): Pair<String, VinSource>? {
        for (responseId in responders) {
            val address = requestAddress(responseId) ?: continue
            for (query in QUERIES) {
                val vin = ask(address, responseId, query) ?: continue
                return vin to VinSource(responseId, query.label)
            }
        }
        return null
    }

    private suspend fun ask(address: EcuAddress, responseId: Int, query: Query): String? {
        val answers = try {
            link.request(address, query.request, RequestOptions(singleResponse = true))
        } catch (e: CancellationException) {
            throw e
        } catch (e: LinkException) {
            return null
        }
        val answer = answers.firstOrNull { (it.sourceId == null || it.sourceId == responseId) && !it.isNegative } ?: return null
        val payload = answer.payload
        if (payload.size < query.echo.size || !query.echo.indices.all { payload[it] == query.echo[it] }) return null
        return plausibleVin(payload.copyOfRange(query.echo.size, payload.size))
    }

    private class Query(val label: String, val request: ByteArray, val echo: ByteArray)

    companion object {
        private val QUERIES = listOf(
            Query("22 F190", bytes(0x22, 0xF1, 0x90), bytes(0x62, 0xF1, 0x90)),
            Query("1A 90", bytes(0x1A, 0x90), bytes(0x5A, 0x90)),
        )

        private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

        /** The physical request address of a unit that answered OBD-II from [responseId], when it follows from it. */
        fun requestAddress(responseId: Int): EcuAddress? = when {
            responseId in 0x7E8..0x7EF -> EcuAddress(responseId - 8, responseId)
            responseId and 0x1FFFFF00 == 0x18DAF100 -> {
                val unit = responseId and 0xFF
                EcuAddress(0x18DA00F1 or (unit shl 8), responseId, extendedId = true)
            }
            else -> null
        }

        /**
         * A VIN from the bytes of an answer: 17 letters and digits, padding (spaces, zeros, 0xFF) dropped. An
         * uncoded unit's filler (one character repeated) is not a VIN.
         */
        fun plausibleVin(data: ByteArray): String? {
            val text = data.map { (it.toInt() and 0xFF).toChar() }
                .filter { it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' }
                .joinToString("").uppercase()
            if (text.length != 17 || !Vin.isWellFormed(text) || text.toSet().size < 2) return null
            return text
        }
    }
}

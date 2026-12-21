package io.carreader.sim

/**
 * KWP2000 ReadEcuIdentification (service 0x1A, ISO 14230-3): `1A <option>` → `5A <option> <data>`, or
 * `7F 1A 12` for an option the unit does not have. Option 0x90 is the VIN.
 */
class KwpIdentificationEcu(private val options: Map<Int, ByteArray>) : EcuBehavior {
    override fun accepts(request: ByteArray): Boolean = request.u8(0) == SID

    override fun respond(request: ByteArray): List<ByteArray> {
        if (request.size != 2) return listOf(negative(SID, Nrcs.SUB_FUNCTION_NOT_SUPPORTED))
        val data = options[request.u8(1)] ?: return listOf(negative(SID, Nrcs.SUB_FUNCTION_NOT_SUPPORTED))
        return listOf(bytesOf(0x5A, request.u8(1)) + data)
    }

    companion object {
        const val SID = 0x1A
        const val VIN = 0x90
    }
}

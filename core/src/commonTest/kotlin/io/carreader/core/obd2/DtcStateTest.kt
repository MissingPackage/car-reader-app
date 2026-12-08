package io.carreader.core.obd2

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DtcStateTest {
    @Test
    fun oneStatePerCodeTheStrongestThatApplies() {
        assertEquals(DtcState.ACTIVE, DtcState.of(0x2F)) // failing now, confirmed, pending: active says it
        assertEquals(DtcState.ACTIVE, DtcState.of(0x01))
        assertEquals(DtcState.CONFIRMED, DtcState.of(0x28)) // stored, not failing now
        assertEquals(DtcState.CONFIRMED, DtcState.of(0x0C))
        assertEquals(DtcState.PENDING, DtcState.of(0x24))
        assertEquals(DtcState.PENDING, DtcState.of(0x02))
        assertEquals(DtcState.HISTORIC, DtcState.of(0x20))
        assertEquals(DtcState.NOT_FAILED, DtcState.of(0x50)) // not tested since clear / this cycle
        assertEquals(DtcState.NOT_FAILED, DtcState.of(0x80)) // warning indicator alone is not a fault state
    }

    @Test
    fun codesWithoutAStatusByteHaveNoState() {
        assertNull(Dtc(code = "P0301", source = DtcSource.STORED).state)
        assertEquals(DtcState.CONFIRMED, Dtc(code = "P0301", source = DtcSource.ECU, statusByte = 0x08).state)
    }
}

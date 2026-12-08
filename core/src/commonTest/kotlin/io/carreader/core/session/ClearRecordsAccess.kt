package io.carreader.core.session

import io.carreader.core.brand.EcuReport

/** Test access to the text saved before a clear. */
object ClearRecordsAccess {
    fun ecu(report: EcuReport): String = ClearRecords.ecu(report)
}

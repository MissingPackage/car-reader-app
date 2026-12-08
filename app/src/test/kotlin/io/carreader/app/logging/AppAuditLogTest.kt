package io.carreader.app.logging

import io.carreader.core.guard.AuditEvent
import io.carreader.core.guard.ClearOnlyPolicy
import io.carreader.core.guard.GuardContext
import io.carreader.core.guard.GuardDenied
import io.carreader.core.guard.MutationKind
import io.carreader.core.guard.MutationRequest
import io.carreader.core.guard.StandardChecks
import io.carreader.core.guard.WriteGuard
import io.carreader.core.link.AdapterChip
import io.carreader.core.link.AdapterInfo
import io.carreader.core.link.BusProtocol
import io.carreader.core.link.EcuAddress
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class AppAuditLogTest {
    @get:Rule val folder = TemporaryFolder()

    private val request = MutationRequest(MutationKind.CLEAR_ECU_DTC, EcuAddress(0x713, 0x77D), "03 Brakes", "Clear")

    private val context = object : GuardContext {
        override val adapter = AdapterInfo("STN2255", "5.10", AdapterChip.STN, true, true, true, certified = true)
        override val busProtocol = BusProtocol.CAN_11_500
        override suspend fun vehicleSpeedKmh() = 0
        override suspend fun engineRpm() = 0
        override suspend fun batteryVoltage() = 12.6
    }

    @Test
    fun anEventIsOnStorageWhenRecordReturns() = runTest {
        val file = folder.newFile("audit.log")
        val log = AppAuditLog(file)
        log.record(AuditEvent(0L, request, "saved before clearing", details = "P0301"))
        assertTrue(file.readText().contains("saved before clearing") && file.readText().contains("P0301"))
        assertEquals(1, log.persistedLines().size)
    }

    @Test
    fun aRecordThatCannotBeWrittenIsAnError() {
        // A directory where the file should be: nothing can be appended.
        val log = AppAuditLog(folder.newFolder("audit.log"))
        assertThrows(IOException::class.java) { runTest { log.record(AuditEvent(0L, request, "saved before clearing", details = "P0301")) } }
    }

    @Test
    fun nothingIsClearedWhenTheRecordsCannotBeWrittenToStorage() = runTest {
        val log = AppAuditLog(folder.newFolder("audit.log"))
        val guard = WriteGuard(ClearOnlyPolicy { true }, StandardChecks.all(), { _, _ -> true }, log, { 0L })
        var ran = false
        val denied = runCatching { guard.execute(request, context, evidence = { "P0301" }) { ran = true } }.exceptionOrNull()
        assertTrue(denied is GuardDenied)
        assertTrue((denied as GuardDenied).reasons.single().startsWith("The records this operation erases could not be saved"))
        assertFalse(ran)
    }
}

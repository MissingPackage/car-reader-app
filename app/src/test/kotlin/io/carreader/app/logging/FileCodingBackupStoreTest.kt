package io.carreader.app.logging

import io.carreader.core.coding.CodingBackup
import io.carreader.core.coding.UnitIdentity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class FileCodingBackupStoreTest {
    private fun backup(ts: Long, vin: String?, id: Int, coding: String) = CodingBackup(
        ts, vin, "17", id, UnitIdentity("80A920790A", "0352", "EV_Dash|BoardFPK"),
        coding.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), byteArrayOf(0x01),
    )

    @Test
    fun backupsSurviveARestartAndStayPerCarAndUnit() = runTest {
        val file = File(createTempDirectory().toFile(), "coding-backups.txt")
        val store = FileCodingBackupStore(file)
        store.save(backup(2, "WAUZZZFYZJ2045678", 0x714, "1E0F"))
        store.save(backup(1, "WAUZZZFYZJ2045678", 0x714, "1E07"))
        store.save(backup(3, "WVWZZZ3CZGE512345", 0x714, "AAAA"))
        store.save(backup(4, null, 0x70E, "BBBB"))
        file.appendText("not a backup line\n")

        val again = FileCodingBackupStore(file).list("WAUZZZFYZJ2045678", 0x714)
        assertEquals(listOf(1L, 2L), again.map { it.timestampMs })
        assertTrue(again[0].coding.contentEquals(byteArrayOf(0x1E, 0x07)))
        assertEquals("EV_Dash/BoardFPK", again[0].identity.dataSet)
        assertEquals(1, FileCodingBackupStore(file).list(null, 0x70E).size)
    }
}

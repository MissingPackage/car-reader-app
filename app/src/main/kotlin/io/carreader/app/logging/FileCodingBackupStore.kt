package io.carreader.app.logging

import io.carreader.core.coding.CodingBackup
import io.carreader.core.coding.CodingBackupStore
import io.carreader.core.coding.UnitIdentity
import io.carreader.core.util.hexToBytes
import io.carreader.core.util.toHex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Coding backups in one text file of the app's storage, one line each, appended and never rewritten:
 * `time|vin|unit code|request id|part number|software|data set|coding|planned`. [save] returns only after the line
 * reached the storage device ([java.io.FileDescriptor.sync]) and throws when it could not be written, so the guard
 * refuses a write whose backup is not on disk. A line that cannot be read back is skipped, never guessed at.
 */
class FileCodingBackupStore(private val file: File) : CodingBackupStore {
    private val lock = Mutex()

    override suspend fun save(backup: CodingBackup) = lock.withLock {
        withContext(Dispatchers.IO) {
            file.parentFile?.mkdirs()
            FileOutputStream(file, true).use { out ->
                out.write((format(backup) + "\n").toByteArray())
                out.flush()
                out.fd.sync()
            }
        }
    }

    override suspend fun list(vin: String?, requestId: Int): List<CodingBackup> = lock.withLock {
        withContext(Dispatchers.IO) {
            if (!file.exists()) return@withContext emptyList()
            file.readLines().mapNotNull(::parse).filter { it.vin == vin && it.requestId == requestId }.sortedBy { it.timestampMs }
        }
    }

    companion object {
        private fun clean(text: String) = text.replace('|', '/').replace('\n', ' ')

        fun format(b: CodingBackup): String = listOf(
            b.timestampMs.toString(), clean(b.vin ?: ""), clean(b.ecuCode), b.requestId.toString(16).uppercase(),
            clean(b.identity.partNumber), clean(b.identity.softwareVersion), clean(b.identity.dataSet),
            b.coding.toHex(""), b.planned.toHex(""),
        ).joinToString("|")

        fun parse(line: String): CodingBackup? = runCatching {
            val f = line.split('|')
            if (f.size != 9) return null
            CodingBackup(
                timestampMs = f[0].toLong(),
                vin = f[1].ifEmpty { null },
                ecuCode = f[2],
                requestId = f[3].toInt(16),
                identity = UnitIdentity(partNumber = f[4], softwareVersion = f[5], dataSet = f[6]),
                coding = f[7].hexToBytes(),
                planned = f[8].hexToBytes(),
            )
        }.getOrNull()
    }
}

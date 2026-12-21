package io.carreader.app.logging

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The app's own debug log, for the diagnostics screen and the shared or saved report: the stack trace of the last
 * crash (kept in [dir] across restarts) and the newest lines Android logged for this process (`logcat` of the
 * app's own pid, which an app may read without any permission). Nothing here leaves the phone unless the person
 * shares or saves the report.
 */
class AppDebugLog(dir: File, private val pid: () -> Int = { android.os.Process.myPid() }) {
    private val crashFile = File(dir, "last-crash.txt")

    /** Records an uncaught exception before the process dies, then lets the previous handler run. */
    fun install() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())
                crashFile.writeText("Crash at $stamp in thread ${thread.name}\n${error.stackTraceToString()}")
            } catch (_: Throwable) {
                // Nothing more can be done for a crash that cannot be written down.
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** The last crash (if any) and the newest [maxLines] lines of this process's system log. Blocking: call off the main thread. */
    fun lines(maxLines: Int = MAX_LINES): List<String> {
        val crash = crashFile.takeIf { it.exists() }?.readLines()?.let { listOf("-- Last crash --") + it + "-- System log of this app --" }
        return (crash ?: emptyList()) + logcat(maxLines)
    }

    private fun logcat(maxLines: Int): List<String> = try {
        val process = ProcessBuilder("logcat", "-d", "-v", "time", "-t", maxLines.toString(), "--pid", pid().toString())
            .redirectErrorStream(true)
            .start()
        process.inputStream.bufferedReader().use { it.readLines() }.also { process.waitFor() }
    } catch (e: Exception) {
        listOf("(system log not readable: ${e.message ?: e.javaClass.simpleName})")
    }

    companion object {
        const val MAX_LINES = 1_000
    }
}

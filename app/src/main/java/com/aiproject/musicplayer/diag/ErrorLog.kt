package com.aiproject.musicplayer.diag

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.aiproject.musicplayer.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * A local error log for diagnosis: crashes, the reasons Android gives for
 * earlier process deaths (native crashes and ANRs with their traces), failed
 * tracks and output problems. Nothing leaves the phone unless the user shares
 * it (Settings → Share error log). Files live in
 * Android/data/<package>/files/logs, readable with `adb pull`.
 */
object ErrorLog {
    private const val TAG = "HiFiErrors"
    private const val LOG = "errors.log"
    private const val LOG_OLD = "errors.1.log"
    private const val MAX_LOG_BYTES = 256L * 1024L          // then rotated: at most two files
    private const val MAX_TRACE_BYTES = 2L * 1024L * 1024L
    private const val MAX_TRACES = 6
    private const val PREFS = "error_log"
    private const val KEY_EXIT_SEEN = "exit_seen_ms"

    @Volatile private var dir: File? = null
    private var header = ""
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "error-log").apply { isDaemon = true } }

    /** Once per process, from Application.onCreate(). */
    fun init(context: Context) {
        val app = context.applicationContext
        dir = File(app.getExternalFilesDir(null) ?: app.filesDir, "logs").apply { mkdirs() }
        header = "HiFi Player ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · " +
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}"
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            // Synchronously: the process ends right after.
            safely { write(entry("CRASH", "thread ${thread.name}", stack(e))) }
            previous?.uncaughtException(thread, e)
        }
        writer.execute { safely { recordPreviousExits(app) } }
    }

    fun error(where: String, message: String, e: Throwable? = null) = log(Log.ERROR, "ERROR", where, message, e)

    fun warn(where: String, message: String, e: Throwable? = null) = log(Log.WARN, "WARN", where, message, e)

    /** The log and trace files, newest log first; empty before init(). */
    fun files(): List<File> {
        val d = dir ?: return emptyList()
        val logs = listOf(LOG, LOG_OLD).map { File(d, it) }.filter { it.isFile }
        val traces = d.listFiles { f -> f.isFile && f.name.startsWith("exit-") }?.sortedByDescending { it.name }.orEmpty()
        return logs + traces
    }

    private fun log(priority: Int, level: String, where: String, message: String, e: Throwable?) {
        // runCatching: plain JVM unit tests have no android.util.Log.
        safely { Log.println(priority, TAG, "$where: $message" + (e?.let { "\n" + stack(it) } ?: "")) }
        val text = entry(level, where, if (e == null) message else "$message\n${stack(e)}")
        if (dir != null) writer.execute { safely { write(text) } }
    }

    private fun entry(level: String, where: String, body: String) = "${now()} $level [$where] $body\n"

    @Synchronized
    private fun write(text: String) {
        val d = dir ?: return
        val file = File(d, LOG)
        if (file.length() > MAX_LOG_BYTES) {
            File(d, LOG_OLD).delete()
            file.renameTo(File(d, LOG_OLD))
        }
        if (!file.exists()) file.writeText("$header\n")
        file.appendText(text)
    }

    /**
     * Android keeps why the app's earlier processes ended. Crashes in native
     * code and ANRs cannot be caught in the app, so they are logged from here
     * on the next start, with the system's trace (an ANR's thread dump, a
     * native crash's tombstone in protobuf form).
     */
    private fun recordPreviousExits(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seen = prefs.getLong(KEY_EXIT_SEEN, 0L)
        val am = context.getSystemService(ActivityManager::class.java) ?: return
        val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 16)
            .filter { it.timestamp > seen }
            .sortedBy { it.timestamp }
        if (exits.isEmpty()) return
        for (info in exits) {
            if (!worthLogging(info.reason)) continue
            val tracePath = saveTrace(info)
            write(
                entry(
                    "EXIT", reasonName(info.reason),
                    "process ${info.processName} pid ${info.pid} at ${format(info.timestamp)}, status ${info.status}, " +
                        "importance ${info.importance}, pss ${info.pss} kB, rss ${info.rss} kB" +
                        (info.description?.let { ": $it" } ?: "") +
                        (tracePath?.let { "\ntrace: $it" } ?: ""),
                ),
            )
        }
        prefs.edit().putLong(KEY_EXIT_SEEN, exits.last().timestamp).apply()
    }

    private fun worthLogging(reason: Int) = when (reason) {
        ApplicationExitInfo.REASON_CRASH,
        ApplicationExitInfo.REASON_CRASH_NATIVE,
        ApplicationExitInfo.REASON_ANR,
        ApplicationExitInfo.REASON_LOW_MEMORY,
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
        ApplicationExitInfo.REASON_DEPENDENCY_DIED,
        ApplicationExitInfo.REASON_SIGNALED -> true
        else -> false   // the user or the app itself ended it
    }

    private fun reasonName(reason: Int) = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "java crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive resource use"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialisation failure"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency died"
        ApplicationExitInfo.REASON_SIGNALED -> "killed by signal"
        else -> "reason $reason"
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun saveTrace(info: ApplicationExitInfo): String? {
        if (info.reason != ApplicationExitInfo.REASON_ANR && info.reason != ApplicationExitInfo.REASON_CRASH_NATIVE) return null
        val d = dir ?: return null
        val input = runCatching { info.traceInputStream }.getOrNull() ?: return null
        val ext = if (info.reason == ApplicationExitInfo.REASON_ANR) "anr.txt" else "tombstone.pb"
        val file = File(d, "exit-${stamp(info.timestamp)}-$ext")
        input.use { src ->
            file.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (total < MAX_TRACE_BYTES) {
                    val n = src.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    total += n
                }
            }
        }
        d.listFiles { f -> f.name.startsWith("exit-") }?.sortedByDescending { it.name }?.drop(MAX_TRACES)?.forEach { it.delete() }
        return file.name
    }

    /** The log must never be the reason the app fails (full storage, no android.util.Log in JVM tests). */
    @Suppress("TooGenericExceptionCaught")
    private inline fun safely(block: () -> Unit) {
        try { block() } catch (_: Throwable) {}
    }

    private fun stack(e: Throwable): String = StringWriter().also { e.printStackTrace(PrintWriter(it)) }.toString().trimEnd()

    private fun now() = format(System.currentTimeMillis())

    private fun format(ms: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(ms))

    private fun stamp(ms: Long) = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(ms))
}

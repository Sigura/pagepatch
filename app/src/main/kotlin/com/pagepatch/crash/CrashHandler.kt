package com.pagepatch.crash

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process
import android.util.Log
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlin.system.exitProcess

/**
 * Last resort for uncaught exceptions, as Media Viewer does it. The report is written to a file first, then the crash
 * screen opens in its own `:crash` process and this one ends. If Android doesn't let the screen open (the app was in
 * the background), the next launch shows it. A native crash (PdfRenderer) can't be caught; the next start finds it
 * in the exit reasons (Android 11+) and shows the same screen. Open documents need nothing here: each workspace is
 * written after every edit, and the launcher offers its unsaved changes again.
 */
object CrashHandler {
    private const val PENDING = "crash_pending.txt"
    private const val LAST = "last_crash.txt"
    /** Time of the last native crash already reported, so each one is shown once. */
    private const val SEEN = "crash_seen.txt"
    private const val TAG = "PagePatch"

    /** `exit` ends the process; tests replace it. */
    fun install(context: Context, exit: () -> Unit = { Process.killProcess(Process.myPid()); exitProcess(10) }) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                PdfGuard.clearMarkers()
                Log.e(TAG, "Uncaught exception in ${thread.name}", e)
                File(app.filesDir, PENDING).writeText(report(app, "Thread: ${thread.name}", e.stackTraceToString()))
                app.startActivity(Intent(app, CrashActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            } catch (t: Throwable) {
                // Couldn't show our screen: the system handles it as usual.
                previous?.uncaughtException(thread, e)
                return@setDefaultUncaughtExceptionHandler
            }
            exit()
        }
    }

    /** True for the separate process the crash screen runs in; it gets no handler of its own. */
    fun isCrashProcess(): Boolean {
        val name = if (Build.VERSION.SDK_INT >= 28) {
            android.app.Application.getProcessName()
        } else {
            try {
                File("/proc/self/cmdline").readText().trimEnd('\u0000')
            } catch (e: java.io.IOException) {
                ""
            }
        }
        return name.endsWith(":crash")
    }

    /** How the main process last ended, where Android says (API 30+). */
    private fun lastExit(context: Context): ApplicationExitInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val am = context.getSystemService(ActivityManager::class.java) ?: return null
        return am.getHistoricalProcessExitReasons(context.packageName, 0, 5).firstOrNull { it.processName == context.packageName }
    }

    /** Whether the main process last ended in a native crash; null where Android doesn't say (below API 30). */
    fun lastExitWasNativeCrash(context: Context): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return lastExit(context)?.reason == ApplicationExitInfo.REASON_CRASH_NATIVE
    }

    /** Turns the main process's last exit into a pending report when it was a native crash not reported yet. */
    fun checkNativeCrash(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val last = lastExit(context) ?: return
        if (last.reason != ApplicationExitInfo.REASON_CRASH_NATIVE) return
        val seen = File(context.filesDir, SEEN)
        if (seen.exists() && seen.readText().trim().toLongOrNull() == last.timestamp) return
        seen.writeText(last.timestamp.toString())
        val at = DateFormat.getDateTimeInstance().format(Date(last.timestamp))
        File(context.filesDir, PENDING).writeText(report(context, "Native crash at $at (the PDF renderer or another native library)", last.description ?: "No description"))
    }

    /** A crash whose screen hasn't been seen yet. */
    fun hasPending(context: Context): Boolean = File(context.filesDir, PENDING).exists()

    /** The report to show; marks it as seen, so a normal launch doesn't open the crash screen again. */
    fun takeReport(context: Context): String? {
        val pending = File(context.filesDir, PENDING)
        val last = File(context.filesDir, LAST)
        if (pending.exists()) {
            last.delete()
            if (!pending.renameTo(last)) pending.copyTo(last, overwrite = true).also { pending.delete() }
        }
        return if (last.exists()) last.readText() else null
    }

    /**
     * What can be rebuilt: the font index, the recent-file thumbnails and the cache folder. Workspaces (unsaved
     * edits), recent files and fonts the user added stay.
     */
    fun clearCaches(context: Context) {
        File(context.filesDir, "font-index.json").delete()
        File(context.filesDir, "thumbnails").deleteRecursively()
        context.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
    }

    private fun report(context: Context, where: String, details: String): String = buildString {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val debug = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        appendLine("PagePatch ${info.versionName} (${if (debug) "debug" else "release"})")
        appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("Time: ${DateFormat.getDateTimeInstance().format(Date())}")
        appendLine(where)
        appendLine()
        append(details)
    }
}

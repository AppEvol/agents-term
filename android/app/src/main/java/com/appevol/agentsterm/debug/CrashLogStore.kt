package com.appevol.agentsterm.debug

import android.content.Context
import com.appevol.agentsterm.data.debug.formatIsoUtc
import com.appevol.agentsterm.data.debug.sanitizeDebugText
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Persists uncaught Java/Kotlin exceptions into internal app storage so the next launch can attach
 * the crash stack trace to a VM debug dump.
 */
object CrashLogStore {
    private val installed = AtomicBoolean(false)

    private fun crashFile(context: Context): File =
        File(File(context.filesDir, "debug"), "last_crash.txt")

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val content = buildString {
                    appendLine("Timestamp: ${formatIsoUtc(System.currentTimeMillis())}")
                    appendLine("Thread: ${thread.name} (id=${thread.id})")
                    appendLine()
                    append(sanitizeDebugText(sw.toString()))
                }
                val file = crashFile(appContext)
                file.parentFile?.let { dir -> if (!dir.exists()) dir.mkdirs() }
                file.writeText(content, Charsets.UTF_8)
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun readLastCrash(context: Context): String? {
        val f = crashFile(context)
        if (!f.exists()) return null
        return runCatching { f.readText(Charsets.UTF_8).takeIf { it.isNotBlank() } }.getOrNull()
    }

    fun hasLastCrash(context: Context): Boolean {
        val f = crashFile(context)
        return f.exists() && f.length() > 0L
    }

    fun clearLastCrash(context: Context) {
        runCatching {
            val f = crashFile(context)
            if (f.exists()) f.delete()
        }
    }
}

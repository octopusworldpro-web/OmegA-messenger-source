package com.omega.messenger

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import android.util.AtomicFile
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Bounded app diagnostics plus durable, separately exported crash reports. */
object AppDebugLog {
    private const val FILE_NAME = "omega-debug.log"
    private const val CRASH_DIRECTORY = "crash-logs"
    private const val RUN_MARKER = "runtime-active.marker"
    private const val MAX_BYTES = 512 * 1024
    private const val MAX_LINES = 500
    private val lock = Any()
    @Volatile private var appContext: Context? = null
    @Volatile private var handlerInstalled = false

    fun initialize(context: Context) {
        val app = context.applicationContext
        appContext = app
        synchronized(lock) {
            try {
                if (AppStorage.migrate(app, File(app.filesDir, FILE_NAME), FILE_NAME)) {
                    File(app.filesDir, FILE_NAME).delete()
                }
            } catch (_: Exception) { }

            // A marker left by the previous process means Android closed it without
            // the app reaching its normal Activity finish path (e.g. force-stop/OOM).
            try {
                val marker = AppStorage.file(app, RUN_MARKER)
                if (marker.isFile) {
                    val previousStart = runCatching { marker.readText(Charsets.UTF_8).trim() }.getOrDefault("unknown")
                    writeCrashReport(
                        app,
                        "unexpected-close",
                        "OmegA Messenger process ended without a clean shutdown.\nPrevious process start: $previousStart\nDetected on: ${timestamp()}\nCause: Android does not expose a reliable reason for process death."
                    )
                    record(app, "WARN", "CRASH", "Previous app process ended unexpectedly; separate report saved.")
                }
                AppStorage.write(app, RUN_MARKER, timestamp().toByteArray(Charsets.UTF_8))
            } catch (error: Exception) {
                record(app, "ERROR", "CRASH", "Could not update process marker: ${error.javaClass.simpleName}")
            }
        }
        installUncaughtExceptionHandler(app)
    }

    private fun installUncaughtExceptionHandler(context: Context) {
        synchronized(this) {
            if (handlerInstalled) return
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                try {
                    val trace = StringWriter()
                    error.printStackTrace(PrintWriter(trace))
                    val report = buildString {
                        appendLine("OmegA Messenger fatal crash")
                        appendLine("Timestamp: ${timestamp()}")
                        appendLine("Thread: ${thread.name} (id=${thread.id})")
                        appendLine("Android: ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})")
                        appendLine("Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
                        appendLine()
                        append(redact(trace.toString()))
                    }
                    writeCrashReport(context, "crash", report)
                    try { AppStorage.file(context, RUN_MARKER).delete() } catch (_: Exception) { }
                } catch (writeError: Exception) {
                    writeEmergencyCrash(context, thread, error, writeError)
                }
                try {
                    if (previous != null) previous.uncaughtException(thread, error)
                    else android.os.Process.killProcess(android.os.Process.myPid())
                } catch (_: Exception) {
                    android.os.Process.killProcess(android.os.Process.myPid())
                }
            }
            handlerInstalled = true
        }
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyy-MM-dd_HH-mm-ss_SSS", Locale.US).format(Date())

    private fun writeCrashReport(context: Context, kind: String, body: String) {
        val safeBody = redact(body).ifBlank {
            "OmegA Messenger crash report could not capture a stack trace.\\nTimestamp: ${timestamp()}\\nReport kind: $kind\\n"
        }
        val fileName = "omega-$kind-${timestamp()}.txt"
        val bytes = safeBody.toByteArray(Charsets.UTF_8)
        var appStorageSaved = false
        var privateStorageSaved = false
        try {
            try {
                AppStorage.write(context, "$CRASH_DIRECTORY/$fileName", bytes)
                appStorageSaved = true
            } catch (_: Exception) { }
            privateStorageSaved = writeInternalCrash(context, fileName, bytes)
            exportCrashToDownloads(context, fileName, bytes)
            if (!appStorageSaved && !privateStorageSaved) writeEmergencyText(context, fileName, bytes)
        } finally { bytes.fill(0) }
    }

    /** Internal app storage is independent of Android/data app-specific storage. */
    private fun writeInternalCrash(context: Context, fileName: String, bytes: ByteArray): Boolean {
        return try {
            val directory = File(context.filesDir, CRASH_DIRECTORY)
            if (!directory.exists() && !directory.mkdirs()) {
                false
            } else {
                val atomic = AtomicFile(File(directory, fileName))
                val stream = atomic.startWrite()
                try {
                    stream.write(bytes)
                    stream.fd.sync()
                    atomic.finishWrite(stream)
                } catch (error: Exception) {
                    atomic.failWrite(stream)
                    throw error
                }
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun writeEmergencyText(context: Context, fileName: String, bytes: ByteArray) {
        try {
            val target = File(context.filesDir, "omega-emergency-$fileName")
            target.outputStream().use { it.write(bytes); it.fd.sync() }
        } catch (_: Exception) { }
    }

    private fun writeEmergencyCrash(context: Context, thread: Thread, error: Throwable, writeError: Throwable) {
        val trace = StringWriter()
        error.printStackTrace(PrintWriter(trace))
        val report = buildString {
            appendLine("OmegA Messenger fatal crash (emergency fallback)")
            appendLine("Timestamp: ${timestamp()}")
            appendLine("Thread: ${thread.name} (id=${thread.id})")
            appendLine("Crash: ${error.javaClass.name}: ${error.message ?: "no details"}")
            appendLine("Crash report writer error: ${writeError.javaClass.name}: ${writeError.message ?: "no details"}")
            appendLine()
            append(redact(trace.toString()))
        }.toByteArray(Charsets.UTF_8)
        try {
            writeEmergencyText(context, "fatal-${timestamp()}.txt", report)
            exportCrashToDownloads(context, "omega-fatal-emergency-${timestamp()}.txt", report)
        } finally { report.fill(0) }
    }

    /** MediaStore can create a Downloads file without broad all-files access. */
    private fun exportCrashToDownloads(context: Context, fileName: String, bytes: ByteArray) {
        var uri: android.net.Uri? = null
        try {
            if (bytes.isEmpty()) throw IllegalStateException("Crash report content is empty")
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/OmegA Crash Logs")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Downloads file could not be created")
            context.contentResolver.openOutputStream(uri, "w")?.use { it.write(bytes); it.flush() }
                ?: throw IllegalStateException("Downloads output stream unavailable")
            val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (context.contentResolver.update(uri, ready, null, null) <= 0) {
                throw IllegalStateException("Downloads report could not be finalized")
            }
        } catch (error: Exception) {
            if (uri != null) try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) { }
            record(context, "WARN", "CRASH", "Crash report Downloads export failed: ${error.javaClass.simpleName}")
        }
    }

    fun markCleanShutdown(context: Context) {
        try { AppStorage.file(context.applicationContext, RUN_MARKER).delete() }
        catch (_: Exception) { }
    }

    fun record(level: String, tag: String, message: String) {
        appContext?.let { record(it, level, tag, message) }
    }

    private fun logFile(context: Context) = AppStorage.file(context, FILE_NAME)

    fun record(context: Context, level: String, tag: String, message: String) {
        val safe = redact(message).replace(Regex("[\\r\\n]+"), " ").take(700)
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        synchronized(lock) {
            try {
                val file = logFile(context)
                file.appendText("$stamp [$level] [$tag] $safe\n", Charsets.UTF_8)
                trim(file)
            } catch (_: Exception) { }
        }
    }

    fun recordException(level: String, tag: String, operation: String, error: Throwable) {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val trace = StringWriter()
        error.printStackTrace(PrintWriter(trace))
        val header = stamp + " [" + level + "] [" + tag + "] " + operation + ": " + error.javaClass.simpleName + ": " + (error.message ?: "no details")
        val details = redact(trace.toString()).take(12000)
        synchronized(lock) {
            try {
                val file = appContext?.let { logFile(it) } ?: return
                file.appendText(header + "\n" + details.trimEnd() + "\n", Charsets.UTF_8)
                trim(file)
            } catch (_: Exception) { }
        }
    }

    fun read(context: Context): String = synchronized(lock) {
        try { logFile(context).takeIf { it.isFile }?.readText(Charsets.UTF_8).orEmpty().replace(Regex("(?i)FCA"), "Messaging") }
        catch (_: Exception) { "Unable to read diagnostic log." }
    }

    fun clear(context: Context) = synchronized(lock) {
        try { logFile(context).writeText("", Charsets.UTF_8) } catch (_: Exception) { }
    }

    private fun trim(file: File) {
        if (!file.exists() || file.length() <= MAX_BYTES) return
        val lines = file.readLines(Charsets.UTF_8).takeLast(MAX_LINES)
        file.writeText(lines.joinToString("\n", postfix = if (lines.isNotEmpty()) "\n" else ""), Charsets.UTF_8)
    }

    private fun redact(input: String): String {
        var value = input
        val patterns = listOf(
            Regex("(?i)(password|passwd|cookie|cookies|appstate|access[_ -]?token|refresh[_ -]?token|fb_dtsg|authorization|bridgeToken|session|pin|recovery[_ -]?(code|key)|passphrase)\\s*[:=]\\s*[^\\s,;]+") to "$1=[REDACTED]",
            Regex("(?i)([?&](?:access_token|token|session|fb_dtsg|cookie|pin|code)=)[^&\\s]+") to "$1[REDACTED]",
            Regex("(?i)(c_user|xs|fr|datr|sb|wd)=[^;\\s]+") to "$1=[REDACTED]",
            Regex("(?i)Bearer\\s+[^\\s,;]+") to "Bearer [REDACTED]"
        )
        patterns.forEach { (pattern, replacement) -> value = pattern.replace(value, replacement) }
        return value
    }
}

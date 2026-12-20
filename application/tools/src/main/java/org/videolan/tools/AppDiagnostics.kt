package org.videolan.tools

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-app crash, native ExitInfo, memory-leak, heap telemetry, and playback/FrostSoulX event logger.
 * Runs in both debug and release builds so issues can be inspected and exported from the companion
 * Diagnostics launcher icon without requiring ADB or root permissions.
 */
object AppDiagnostics {

    private const val TAG = "VLC/AppDiagnostics"
    private const val PREF_DIAG_ENABLED = "diag_capture_enabled"
    private const val PREF_LEAK_WATCH = "diag_leak_watch_enabled"
    private const val PREF_AUTO_LOGCAT = "diag_auto_logcat_enabled"

    private const val MAX_EVENTS = 400
    private const val MAX_CRASH_FILES = 25
    private const val MAX_EVENT_LOG_BYTES = 512 * 1024L
    private const val LEAK_CHECK_DELAY_MS = 10_000L

    enum class Level { INFO, WARN, ERROR, CRASH, LEAK }

    data class DiagnosticEvent(
        val timestampMs: Long,
        val timeText: String,
        val level: Level,
        val category: String,
        val title: String,
        val detail: String = ""
    )

    data class CrashReport(
        val fileName: String,
        val timestampMs: Long,
        val summary: String,
        val content: String
    )

    data class WatchedObject(
        val id: String,
        val className: String,
        val label: String,
        val destroyedAtMs: Long,
        val ref: WeakReference<Any>,
        @Volatile var reportedLeak: Boolean = false
    )

    data class MemorySnapshot(
        val javaUsedMb: Double,
        val javaMaxMb: Double,
        val nativeAllocatedMb: Double,
        val totalPssMb: Double,
        val activeActivities: Int,
        val retainedDestroyedCount: Int,
        val suspectedLeakCount: Int
    )

    data class ExitReasonSummary(
        val timestampMs: Long,
        val reason: String,
        val importance: String,
        val pssMb: Double,
        val description: String,
        val traceSnippet: String
    )

    data class StorageBreakdown(
        val diagnosticsAndHeapBytes: Long,
        val externalCrashLogsBytes: Long,
        val thumbnailsAndDbBytes: Long,
        val appCacheBytes: Long
    ) {
        val totalBytes: Long
            get() = diagnosticsAndHeapBytes + externalCrashLogsBytes + thumbnailsAndDbBytes + appCacheBytes
    }

    private val installed = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val fileTimeFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    private val events = CopyOnWriteArrayList<DiagnosticEvent>()
    private val leaks = CopyOnWriteArrayList<DiagnosticEvent>()
    private val watchedDestroyed = ConcurrentHashMap<String, WatchedObject>()
    private val liveActivities = ConcurrentHashMap.newKeySet<Int>()

    private val fileLock = Any()
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var previousUeh: Thread.UncaughtExceptionHandler? = null
    @Volatile
    private var lastHandledThrowableRef: WeakReference<Throwable>? = null

    private val _updates = MutableSharedFlow<Unit>(extraBufferCapacity = 2)
    val updates = _updates.asSharedFlow()

    var isEnabled: Boolean = true
        private set
    var isLeakWatchEnabled: Boolean = true
        private set
    var isAutoLogcatEnabled: Boolean = true
        private set

    fun install(application: Application) {
        appContext = application.applicationContext
        val prefs = PreferenceManager.getDefaultSharedPreferences(application)
        isEnabled = prefs.getBoolean(PREF_DIAG_ENABLED, true)
        isLeakWatchEnabled = prefs.getBoolean(PREF_LEAK_WATCH, true)
        isAutoLogcatEnabled = prefs.getBoolean(PREF_AUTO_LOGCAT, true)

        if (!installed.compareAndSet(false, true)) return

        installUncaughtExceptionHandler()
        registerLifecycleWatcher(application)
        loadPersistedEvents(application)

        logEvent(
            category = "APP",
            title = "Diagnostics initialized",
            detail = "SDK ${Build.VERSION.SDK_INT} (${Build.MODEL}), ABI=${Build.SUPPORTED_ABIS.firstOrNull().orEmpty()}, pid=${Process.myPid()}"
        )
    }

    fun setCaptureEnabled(context: Context, enabled: Boolean) {
        isEnabled = enabled
        PreferenceManager.getDefaultSharedPreferences(context).edit { putBoolean(PREF_DIAG_ENABLED, enabled) }
        logEvent("SYSTEM", "Event capture ${if (enabled) "enabled" else "paused"}", level = Level.INFO, force = true)
    }

    fun setLeakWatchEnabled(context: Context, enabled: Boolean) {
        isLeakWatchEnabled = enabled
        PreferenceManager.getDefaultSharedPreferences(context).edit { putBoolean(PREF_LEAK_WATCH, enabled) }
        logEvent("MEMORY", "Leak watcher ${if (enabled) "enabled" else "paused"}", force = true)
    }

    fun setAutoLogcatEnabled(context: Context, enabled: Boolean) {
        isAutoLogcatEnabled = enabled
        PreferenceManager.getDefaultSharedPreferences(context).edit { putBoolean(PREF_AUTO_LOGCAT, enabled) }
        logEvent("SYSTEM", "Auto logcat snapshot ${if (enabled) "enabled" else "disabled"}", force = true)
    }

    fun ensureGlobalCrashHandler() {
        val current = Thread.getDefaultUncaughtExceptionHandler()
        if (current !is DiagnosticsExceptionHandler) {
            previousUeh = current
            Thread.setDefaultUncaughtExceptionHandler(DiagnosticsExceptionHandler())
        }
    }

    private fun installUncaughtExceptionHandler() {
        previousUeh = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler(DiagnosticsExceptionHandler())
    }

    private class DiagnosticsExceptionHandler : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, ex: Throwable) {
            recordCrash(thread, ex)
            val prev = previousUeh
            if (prev != null && prev !== this) {
                prev.uncaughtException(thread, ex)
            }
        }
    }

    /**
     * Records an uncaught crash synchronously to internal app files so the report survives
     * process death and is immediately readable from the companion Diagnostics launcher.
     */
    fun recordCrash(thread: Thread, ex: Throwable, extraNote: String = "") {
        synchronized(this) {
            if (lastHandledThrowableRef?.get() === ex) return
            lastHandledThrowableRef = WeakReference(ex)
        }
        val ctx = appContext ?: return
        val now = System.currentTimeMillis()
        val trace = StringWriter().also { sw ->
            PrintWriter(sw).use { pw -> ex.printStackTrace(pw) }
        }.toString()

        val summary = "${ex::class.java.simpleName}: ${ex.message ?: "(no message)"} @ ${thread.name}"
        logEvent("CRASH", summary, detail = trace.lines().take(8).joinToString(" | "), level = Level.CRASH, force = true)

        runCatching {
            val dir = crashesDir(ctx)
            val stamp = synchronized(fileTimeFormat) { fileTimeFormat.format(Date(now)) }
            val file = File(dir, "crash_$stamp.txt")
            val snap = getMemorySnapshot(ctx)
            val recentEvents = events.takeLast(80)
            val logcatTail = if (isAutoLogcatEnabled) readOwnLogcat(220) else emptyList()

            val report = buildString {
                appendLine("=== VLC REDEFINED CRASH REPORT ===")
                appendLine("Timestamp: ${formatTime(now)}")
                appendLine("Summary: $summary")
                appendLine("Thread: ${thread.name} (id=${thread.id})")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                appendLine("App Package: ${ctx.packageName}")
                appendLine("Version: ${getAppVersion(ctx)}")
                appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString()}")
                appendLine(
                    String.format(
                        Locale.US,
                        "Memory: Java %.1f/%.1f MB | Native %.1f MB | PSS %.1f MB | ActiveActivities=%d | RetainedDestroyed=%d",
                        snap.javaUsedMb, snap.javaMaxMb, snap.nativeAllocatedMb, snap.totalPssMb,
                        snap.activeActivities, snap.retainedDestroyedCount
                    )
                )
                if (extraNote.isNotBlank()) appendLine("Note: $extraNote")
                appendLine()
                appendLine("--- STACK TRACE ---")
                appendLine(trace.trimEnd())
                appendLine()
                appendLine("--- RECENT APP EVENTS (${recentEvents.size}) ---")
                recentEvents.forEach { ev ->
                    appendLine("[${ev.timeText}] [${ev.level}] [${ev.category}] ${ev.title}${if (ev.detail.isNotBlank()) " — ${ev.detail}" else ""}")
                }
                if (logcatTail.isNotEmpty()) {
                    appendLine()
                    appendLine("--- PID LOGCAT SNAPSHOT (${logcatTail.size} lines) ---")
                    logcatTail.forEach { appendLine(it) }
                }
            }
            file.writeText(report)
            pruneOldCrashFiles(dir)
        }.onFailure { err ->
            Log.e(TAG, "Failed writing crash report", err)
        }
    }

    fun logEvent(
        category: String,
        title: String,
        detail: String = "",
        level: Level = Level.INFO,
        force: Boolean = false
    ) {
        if (!force && !isEnabled && level != Level.CRASH && level != Level.ERROR) return
        val now = System.currentTimeMillis()
        val entry = DiagnosticEvent(
            timestampMs = now,
            timeText = formatTime(now),
            level = level,
            category = category,
            title = title,
            detail = detail
        )
        events.add(entry)
        while (events.size > MAX_EVENTS) {
            events.removeAt(0)
        }
        if (level == Level.LEAK) {
            leaks.add(entry)
            while (leaks.size > 100) leaks.removeAt(0)
        }

        val ctx = appContext
        if (ctx != null) {
            val line = "[${entry.timeText}] [${entry.level}] [${entry.category}] ${entry.title}${if (entry.detail.isNotBlank()) " — ${entry.detail}" else ""}"
            if (level == Level.CRASH) {
                persistLineSync(ctx, line)
            } else {
                AppScope.launch(Dispatchers.IO) {
                    persistLineSync(ctx, line)
                    if (level == Level.LEAK) {
                        persistLeakLineSync(ctx, line)
                    }
                }
            }
        }
        _updates.tryEmit(Unit)
    }

    fun recordTrimMemory(level: Int) {
        val levelName = when (level) {
            Application.TRIM_MEMORY_RUNNING_MODERATE -> "RUNNING_MODERATE"
            Application.TRIM_MEMORY_RUNNING_LOW -> "RUNNING_LOW"
            Application.TRIM_MEMORY_RUNNING_CRITICAL -> "RUNNING_CRITICAL"
            Application.TRIM_MEMORY_UI_HIDDEN -> "UI_HIDDEN"
            Application.TRIM_MEMORY_BACKGROUND -> "BACKGROUND"
            Application.TRIM_MEMORY_MODERATE -> "MODERATE"
            Application.TRIM_MEMORY_COMPLETE -> "COMPLETE"
            else -> "LEVEL_$level"
        }
        val severity = if (level == Application.TRIM_MEMORY_RUNNING_CRITICAL || level == Application.TRIM_MEMORY_COMPLETE) Level.WARN else Level.INFO
        val snap = appContext?.let { getMemorySnapshot(it) }
        val memInfo = if (snap != null) {
            String.format(Locale.US, "Java %.1f/%.1f MB, Native %.1f MB, PSS %.1f MB", snap.javaUsedMb, snap.javaMaxMb, snap.nativeAllocatedMb, snap.totalPssMb)
        } else ""
        logEvent("MEMORY", "onTrimMemory($levelName)", memInfo, level = severity)
    }

    fun watchForLeak(target: Any, label: String = target::class.java.simpleName) {
        if (!isLeakWatchEnabled) return
        val id = UUID.randomUUID().toString()
        val watched = WatchedObject(
            id = id,
            className = target::class.java.name,
            label = label,
            destroyedAtMs = System.currentTimeMillis(),
            ref = WeakReference(target)
        )
        watchedDestroyed[id] = watched
        mainHandler.postDelayed({ verifyWatchedObject(id) }, LEAK_CHECK_DELAY_MS)
    }

    private fun verifyWatchedObject(id: String) {
        val item = watchedDestroyed[id] ?: return
        if (item.ref.get() == null) {
            watchedDestroyed.remove(id)
            return
        }
        AppScope.launch(Dispatchers.IO) {
            runCatching {
                Runtime.getRuntime().gc()
                Thread.sleep(180)
                System.runFinalization()
            }
            val retained = item.ref.get()
            if (retained == null) {
                watchedDestroyed.remove(id)
            } else if (!item.reportedLeak) {
                item.reportedLeak = true
                val ageSec = (System.currentTimeMillis() - item.destroyedAtMs) / 1000.0
                val snap = appContext?.let { getMemorySnapshot(it) }
                val memStr = if (snap != null) {
                    String.format(Locale.US, " | Java=%.1fMB Native=%.1fMB", snap.javaUsedMb, snap.nativeAllocatedMb)
                } else ""
                logEvent(
                    category = "LEAK",
                    title = "Retained after destroy: ${item.label}",
                    detail = "${item.className} alive ${String.format(Locale.US, "%.1fs", ageSec)} post-GC$memStr",
                    level = Level.LEAK,
                    force = true
                )
            }
        }
    }

    /**
     * Triggers an explicit GC pass and checks all destroyed Activity references.
     * Returns number of objects still retained after GC.
     */
    fun forceGcAndScanLeaks(): Int {
        runCatching {
            Runtime.getRuntime().gc()
            System.runFinalization()
            Thread.sleep(120)
            Runtime.getRuntime().gc()
        }
        var retained = 0
        val iterator = watchedDestroyed.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (entry.ref.get() == null) {
                iterator.remove()
            } else {
                retained++
                if (!entry.reportedLeak) {
                    entry.reportedLeak = true
                    val ageSec = (System.currentTimeMillis() - entry.destroyedAtMs) / 1000.0
                    logEvent(
                        category = "LEAK",
                        title = "Retained on manual GC scan: ${entry.label}",
                        detail = "${entry.className} (${String.format(Locale.US, "%.1fs", ageSec)})",
                        level = Level.LEAK,
                        force = true
                    )
                }
            }
        }
        val snap = appContext?.let { getMemorySnapshot(it) }
        val detail = if (snap != null) {
            String.format(Locale.US, "Retained=%d | Java %.1f/%.1f MB | Native %.1f MB", retained, snap.javaUsedMb, snap.javaMaxMb, snap.nativeAllocatedMb)
        } else "Retained=$retained"
        logEvent("MEMORY", "Manual GC & Leak Scan", detail, level = if (retained > 0) Level.WARN else Level.INFO, force = true)
        return retained
    }

    fun getMemorySnapshot(context: Context): MemorySnapshot {
        val rt = Runtime.getRuntime()
        val javaUsed = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)
        val javaMax = rt.maxMemory() / (1024.0 * 1024.0)
        val nativeAllocated = Debug.getNativeHeapAllocatedSize() / (1024.0 * 1024.0)
        var pssMb = 0.0
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfos = am?.getProcessMemoryInfo(intArrayOf(Process.myPid()))
            if (memInfos != null && memInfos.isNotEmpty()) {
                pssMb = memInfos[0].totalPss / 1024.0
            }
        }
        var retainedDestroyed = 0
        var leakCount = 0
        val it = watchedDestroyed.values.iterator()
        while (it.hasNext()) {
            val item = it.next()
            if (item.ref.get() == null) {
                it.remove()
            } else {
                retainedDestroyed++
                if (item.reportedLeak) leakCount++
            }
        }
        return MemorySnapshot(
            javaUsedMb = javaUsed,
            javaMaxMb = javaMax,
            nativeAllocatedMb = nativeAllocated,
            totalPssMb = pssMb,
            activeActivities = liveActivities.size,
            retainedDestroyedCount = retainedDestroyed,
            suspectedLeakCount = leakCount
        )
    }

    fun dumpHeapHprof(context: Context): File? {
        return runCatching {
            val dir = exportsDir(context)
            // Keep at most 1 .hprof dump on disk by clearing previous dumps first
            dir.listFiles { _, name -> name.endsWith(".hprof") }?.forEach { it.delete() }
            val stamp = synchronized(fileTimeFormat) { fileTimeFormat.format(Date()) }
            val file = File(dir, "vlc_heap_$stamp.hprof")
            Debug.dumpHprofData(file.absolutePath)
            logEvent("MEMORY", "Heap dumped (.hprof)", "${file.name} (${file.length() / (1024 * 1024)} MB)", force = true)
            file
        }.onFailure { err ->
            logEvent("MEMORY", "Heap dump failed", err.message ?: err.javaClass.simpleName, level = Level.ERROR, force = true)
        }.getOrNull()
    }

    fun getCrashReports(context: Context): List<CrashReport> {
        val dir = crashesDir(context)
        val files = dir.listFiles { _, name -> name.endsWith(".txt") } ?: return emptyList()
        return files.sortedByDescending { it.lastModified() }.map { file ->
            val content = runCatching { file.readText() }.getOrDefault("")
            val summary = content.lineSequence()
                .firstOrNull { it.startsWith("Summary:") }
                ?.removePrefix("Summary:")
                ?.trim()
                ?: file.name
            CrashReport(
                fileName = file.name,
                timestampMs = file.lastModified(),
                summary = summary,
                content = content
            )
        }
    }

    fun getEvents(limit: Int = 300): List<DiagnosticEvent> = events.takeLast(limit).asReversed()

    fun getLeaks(context: Context): List<String> {
        val persisted = runCatching {
            val f = File(baseDir(context), "leaks.log")
            if (f.exists()) f.readLines().filter { it.isNotBlank() }.takeLast(100).asReversed() else emptyList()
        }.getOrDefault(emptyList())
        if (persisted.isNotEmpty()) return persisted
        return leaks.asReversed().map { "[${it.timeText}] ${it.title} — ${it.detail}" }
    }

    fun getActiveWatchedSummary(): List<String> {
        val now = System.currentTimeMillis()
        val out = ArrayList<String>()
        watchedDestroyed.values.forEach { item ->
            if (item.ref.get() != null) {
                val age = (now - item.destroyedAtMs) / 1000.0
                val tag = if (item.reportedLeak) "LEAK" else "PENDING_GC"
                out.add("[$tag] ${item.label} (${String.format(Locale.US, "%.1fs", age)}) — ${item.className}")
            }
        }
        return out
    }

    fun getSystemExitReasons(context: Context): List<ExitReasonSummary> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return emptyList()
            am.getHistoricalProcessExitReasons(context.packageName, 0, 12).map { info ->
                val reasonStr = when (info.reason) {
                    ApplicationExitInfo.REASON_CRASH -> "JAVA_CRASH"
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "NATIVE_CRASH"
                    ApplicationExitInfo.REASON_ANR -> "ANR"
                    ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY_KILL"
                    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCES"
                    ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_CLOSED"
                    ApplicationExitInfo.REASON_USER_STOPPED -> "USER_FORCE_STOP"
                    ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
                    ApplicationExitInfo.REASON_SIGNALED -> "SIGNAL_${info.status}"
                    else -> "REASON_${info.reason}"
                }
                val importanceStr = when (info.importance) {
                    ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "FOREGROUND"
                    ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> "FG_SERVICE"
                    ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> "VISIBLE"
                    ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED -> "CACHED"
                    else -> "IMP_${info.importance}"
                }
                val snippet = runCatching {
                    info.traceInputStream?.bufferedReader()?.use { reader ->
                        val buf = CharArray(8192)
                        val read = reader.read(buf)
                        if (read > 0) String(buf, 0, read) else ""
                    }.orEmpty()
                }.getOrDefault("")
                ExitReasonSummary(
                    timestampMs = info.timestamp,
                    reason = reasonStr,
                    importance = importanceStr,
                    pssMb = info.pss / 1024.0,
                    description = info.description.orEmpty(),
                    traceSnippet = snippet
                )
            }
        }.getOrDefault(emptyList())
    }

    fun readOwnLogcat(maxLines: Int = 400): List<String> {
        val pid = Process.myPid().toString()
        val lines = execLogcat(arrayOf("logcat", "-d", "-v", "threadtime", "--pid=$pid", "-t", maxLines.toString()))
        if (lines.isNotEmpty()) return lines
        return execLogcat(arrayOf("logcat", "-d", "-v", "threadtime", "-t", maxLines.toString()))
    }

    private fun execLogcat(cmd: Array<String>): List<String> {
        return runCatching {
            val process = ProcessBuilder(*cmd).redirectErrorStream(true).start()
            val out = ArrayList<String>()
            val readerThread = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(process.inputStream)).useLines { seq ->
                        seq.forEach { out.add(it) }
                    }
                }
            }
            readerThread.start()
            val finished = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                process.waitFor(1800, TimeUnit.MILLISECONDS)
            } else {
                readerThread.join(1800)
                true
            }
            if (!finished) {
                process.destroy()
            } else {
                readerThread.join(500)
            }
            out
        }.getOrDefault(emptyList())
    }

    fun clearAllLogs(context: Context) {
        events.clear()
        leaks.clear()
        watchedDestroyed.clear()
        synchronized(fileLock) {
            runCatching { File(baseDir(context), "events.log").delete() }
            runCatching { File(baseDir(context), "leaks.log").delete() }
            runCatching { crashesDir(context).listFiles()?.forEach { it.delete() } }
            runCatching {
                exportsDir(context).listFiles { _, name ->
                    name.endsWith(".hprof") ||
                        (name.startsWith("vlc_redefined_diagnostics_") && name.endsWith(".txt"))
                }?.forEach { it.delete() }
            }
            runCatching { deleteExternalCrashLogs(context) }
        }
        runCatching { Runtime.getRuntime().exec(arrayOf("logcat", "-c")) }
        logEvent("SYSTEM", "All diagnostic logs cleared", force = true)
    }

    /**
     * Clears all internal/external diagnostic logs, heap dumps, exports, and app cache directories.
     */
    fun clearLogsAndCache(context: Context) {
        clearAllLogs(context)
        runCatching { clearDirectoryContents(context.cacheDir) }
        runCatching { clearDirectoryContents(context.externalCacheDir) }
    }

    /**
     * Enforces per-prefix file count and total byte caps for matching files in [dir].
     */
    fun pruneMatchingFiles(
        dir: File?,
        prefix: String,
        suffix: String = ".log",
        maxCount: Int,
        maxTotalBytes: Long = Long.MAX_VALUE,
        maxAgeMs: Long = Long.MAX_VALUE
    ) {
        if (dir == null || !dir.exists() || !dir.isDirectory) return
        runCatching {
            val now = System.currentTimeMillis()
            val matching = dir.listFiles { file ->
                file.isFile && file.name.startsWith(prefix) && file.name.endsWith(suffix)
            }?.sortedByDescending { it.lastModified() } ?: return
            var keptCount = 0
            var totalBytes = 0L
            for (file in matching) {
                val expired = maxAgeMs < Long.MAX_VALUE && (now - file.lastModified() > maxAgeMs)
                val size = file.length()
                if (expired || keptCount >= maxCount || totalBytes + size > maxTotalBytes) {
                    file.delete()
                } else {
                    keptCount++
                    totalBytes += size
                }
            }
        }
    }

    /**
     * Caps external crash and logcat logs inside getExternalFilesDir(null).
     */
    fun pruneExternalCrashLogs(
        context: Context,
        keepPerPrefix: Int = 10,
        maxTotalBytes: Long = 10L * 1024L * 1024L,
        maxAgeMs: Long = 7L * 24L * 60L * 60L * 1000L
    ) {
        val extDir = context.getExternalFilesDir(null) ?: return
        pruneMatchingFiles(extDir, "vlc_crash_", ".log", keepPerPrefix, maxTotalBytes, maxAgeMs)
        pruneMatchingFiles(extDir, "vlc_logcat_", ".log", keepPerPrefix, maxTotalBytes, maxAgeMs)
        runCatching {
            val combined = extDir.listFiles { file ->
                file.isFile && isExternalCrashOrLogcatFile(file.name)
            }?.sortedByDescending { it.lastModified() } ?: return
            var total = 0L
            for (file in combined) {
                val len = file.length()
                if (total + len > maxTotalBytes) {
                    file.delete()
                } else {
                    total += len
                }
            }
        }
    }

    /**
     * Runs startup storage guardrails on a background IO thread so stale dumps, crash logs,
     * or runaway cache never exhaust internal storage.
     */
    fun runStartupStorageSweep(context: Context) {
        pruneExternalCrashLogs(context, keepPerPrefix = 10, maxTotalBytes = 10L * 1024L * 1024L)
        runCatching {
            val cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
            exportsDir(context).listFiles { _, name -> name.endsWith(".hprof") }?.forEach { file ->
                if (file.lastModified() < cutoff) file.delete()
            }
        }
        runCatching {
            val cacheLimit = 100L * 1024L * 1024L
            val cacheBytes = dirSizeBytes(context.cacheDir)
            if (cacheBytes > cacheLimit) {
                clearDirectoryContents(context.cacheDir)
                logEvent(
                    "SYSTEM",
                    "Startup cache sweep triggered",
                    "Cleared cacheDir (${cacheBytes / (1024 * 1024)} MB > 100 MB cap)",
                    level = Level.WARN,
                    force = true
                )
            }
        }
    }

    fun getStorageBreakdown(context: Context): StorageBreakdown {
        val diagDir = File(context.filesDir, "diagnostics")
        val diagBytes = dirSizeBytes(diagDir)

        val extDir = context.getExternalFilesDir(null)
        val extCrashBytes = runCatching {
            extDir?.listFiles { file ->
                file.isFile && isExternalCrashOrLogcatFile(file.name)
            }?.sumOf { it.length() } ?: 0L
        }.getOrDefault(0L)

        val medialibDir = extDir?.let { File(it, "medialib") }
        val dbDir = File(context.applicationInfo.dataDir, "databases")
        val thumbAndDbBytes = dirSizeBytes(medialibDir) + dirSizeBytes(dbDir)

        val cacheBytes = dirSizeBytes(context.cacheDir)

        return StorageBreakdown(
            diagnosticsAndHeapBytes = diagBytes,
            externalCrashLogsBytes = extCrashBytes,
            thumbnailsAndDbBytes = thumbAndDbBytes,
            appCacheBytes = cacheBytes
        )
    }

    private fun deleteExternalCrashLogs(context: Context) {
        val extDir = context.getExternalFilesDir(null) ?: return
        extDir.listFiles { file ->
            file.isFile && isExternalCrashOrLogcatFile(file.name)
        }?.forEach { it.delete() }
    }

    private fun isExternalCrashOrLogcatFile(name: String): Boolean =
        (name.startsWith("vlc_crash_") || name.startsWith("vlc_logcat_")) && name.endsWith(".log")

    private fun dirSizeBytes(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        return runCatching {
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
    }

    private fun clearDirectoryContents(dir: File?) {
        if (dir == null || !dir.exists() || !dir.isDirectory) return
        dir.listFiles()?.forEach { child ->
            runCatching { child.deleteRecursively() }
        }
    }

    fun buildCombinedReportText(context: Context): String {
        val now = System.currentTimeMillis()
        val snap = getMemorySnapshot(context)
        val crashes = getCrashReports(context)
        val exits = getSystemExitReasons(context)
        val leakList = getLeaks(context)
        val retainedList = getActiveWatchedSummary()
        val eventList = events.toList()
        val logcatLines = readOwnLogcat(450)

        return buildString {
            appendLine("====================================================")
            appendLine("        VLC REDEFINED — DIAGNOSTICS REPORT          ")
            appendLine("====================================================")
            appendLine("Generated: ${formatTime(now)}")
            appendLine("App Package: ${context.packageName}")
            appendLine("App Version: ${getAppVersion(context)}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
            appendLine("Android OS: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("Process PID: ${Process.myPid()}")
            appendLine(
                String.format(
                    Locale.US,
                    "Memory Now: Java %.1f/%.1f MB | Native %.1f MB | PSS %.1f MB | ActiveActivities=%d | Retained=%d | SuspectedLeaks=%d",
                    snap.javaUsedMb, snap.javaMaxMb, snap.nativeAllocatedMb, snap.totalPssMb,
                    snap.activeActivities, snap.retainedDestroyedCount, snap.suspectedLeakCount
                )
            )
            appendLine()

            appendLine("----------------------------------------------------")
            appendLine("1. SYSTEM PROCESS EXIT REASONS (Android 11+)")
            appendLine("----------------------------------------------------")
            if (exits.isEmpty()) {
                appendLine("(None available on this device / session)")
            } else {
                exits.forEachIndexed { idx, ex ->
                    appendLine("#${idx + 1} [${formatTime(ex.timestampMs)}] reason=${ex.reason} importance=${ex.importance} pss=${String.format(Locale.US, "%.1fMB", ex.pssMb)}")
                    if (ex.description.isNotBlank()) appendLine("    desc: ${ex.description}")
                    if (ex.traceSnippet.isNotBlank()) {
                        appendLine("    --- trace snippet ---")
                        appendLine(ex.traceSnippet.trimEnd())
                    }
                }
            }
            appendLine()

            appendLine("----------------------------------------------------")
            appendLine("2. SAVED CRASH REPORTS (${crashes.size})")
            appendLine("----------------------------------------------------")
            if (crashes.isEmpty()) {
                appendLine("(No uncaught crash files recorded)")
            } else {
                crashes.forEach { crash ->
                    appendLine(">>> FILE: ${crash.fileName}")
                    appendLine(crash.content.trimEnd())
                    appendLine()
                }
            }

            appendLine("----------------------------------------------------")
            appendLine("3. MEMORY LEAK WATCHER (${leakList.size} logged, ${retainedList.size} currently retained)")
            appendLine("----------------------------------------------------")
            if (retainedList.isNotEmpty()) {
                appendLine("Currently Retained After Destroy:")
                retainedList.forEach { appendLine("  * $it") }
            }
            if (leakList.isEmpty()) {
                appendLine("(No suspected leaks recorded)")
            } else {
                leakList.forEach { appendLine("  - $it") }
            }
            appendLine()

            appendLine("----------------------------------------------------")
            appendLine("4. APP EVENT LOG (${eventList.size} recent entries)")
            appendLine("----------------------------------------------------")
            if (eventList.isEmpty()) {
                appendLine("(No app events recorded)")
            } else {
                eventList.forEach { ev ->
                    appendLine("[${ev.timeText}] [${ev.level}] [${ev.category}] ${ev.title}${if (ev.detail.isNotBlank()) " — ${ev.detail}" else ""}")
                }
            }
            appendLine()

            appendLine("----------------------------------------------------")
            appendLine("5. PID LOGCAT (${logcatLines.size} lines)")
            appendLine("----------------------------------------------------")
            if (logcatLines.isEmpty()) {
                appendLine("(No logcat lines returned)")
            } else {
                logcatLines.forEach { appendLine(it) }
            }
        }
    }

    fun exportReportToFile(context: Context): File {
        val dir = exportsDir(context)
        // Clean old temporary export files (> keep latest 8)
        dir.listFiles { _, name -> name.startsWith("vlc_redefined_diagnostics_") && name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(7)
            ?.forEach { it.delete() }

        val stamp = synchronized(fileTimeFormat) { fileTimeFormat.format(Date()) }
        val file = File(dir, "vlc_redefined_diagnostics_$stamp.txt")
        file.writeText(buildCombinedReportText(context))
        logEvent("SYSTEM", "Diagnostic report generated", "${file.name} (${file.length() / 1024} KB)", force = true)
        return file
    }

    private fun registerLifecycleWatcher(application: Application) {
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                liveActivities.add(System.identityHashCode(activity))
                val name = activity::class.java.simpleName
                if (name != "DiagnosticsActivity") {
                    logEvent("UI", "Activity created: $name")
                }
            }

            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

            override fun onActivityDestroyed(activity: Activity) {
                liveActivities.remove(System.identityHashCode(activity))
                val name = activity::class.java.simpleName
                if (name != "DiagnosticsActivity") {
                    logEvent("UI", "Activity destroyed: $name")
                    watchForLeak(activity, name)
                }
            }
        })
    }

    private fun loadPersistedEvents(context: Context) {
        AppScope.launch(Dispatchers.IO) {
            runCatching {
                val file = File(baseDir(context), "events.log")
                if (!file.exists()) return@launch
                val lines = file.readLines().takeLast(180)
                val restored = lines.mapNotNull { parsePersistedLine(it) }
                if (restored.isNotEmpty()) {
                    events.addAll(0, restored)
                    while (events.size > MAX_EVENTS) events.removeAt(0)
                    _updates.tryEmit(Unit)
                }
            }
        }
    }

    private fun parsePersistedLine(line: String): DiagnosticEvent? {
        // Format: [yyyy-MM-dd HH:mm:ss.SSS] [LEVEL] [CATEGORY] Title — Detail
        if (!line.startsWith("[")) return null
        return runCatching {
            val idx1 = line.indexOf(']')
            val timeStr = line.substring(1, idx1)
            val rest1 = line.substring(idx1 + 2).trimStart()
            val idx2 = rest1.indexOf(']')
            val levelStr = rest1.substring(1, idx2)
            val rest2 = rest1.substring(idx2 + 2).trimStart()
            val idx3 = rest2.indexOf(']')
            val catStr = rest2.substring(1, idx3)
            val body = rest2.substring(idx3 + 2).trim()
            val parts = body.split(" — ", limit = 2)
            DiagnosticEvent(
                timestampMs = 0L,
                timeText = timeStr,
                level = runCatching { Level.valueOf(levelStr) }.getOrDefault(Level.INFO),
                category = catStr,
                title = parts.firstOrNull().orEmpty(),
                detail = parts.getOrNull(1).orEmpty()
            )
        }.getOrNull()
    }

    private fun persistLineSync(context: Context, line: String) {
        synchronized(fileLock) {
            runCatching {
                val file = File(baseDir(context), "events.log")
                if (file.exists() && file.length() > MAX_EVENT_LOG_BYTES) {
                    val kept = file.readLines().takeLast(800)
                    file.writeText(kept.joinToString("\n") + "\n")
                }
                file.appendText(line + "\n")
            }
        }
    }

    private fun persistLeakLineSync(context: Context, line: String) {
        synchronized(fileLock) {
            runCatching {
                val file = File(baseDir(context), "leaks.log")
                if (file.exists() && file.length() > 256 * 1024L) {
                    val kept = file.readLines().takeLast(200)
                    file.writeText(kept.joinToString("\n") + "\n")
                }
                file.appendText(line + "\n")
            }
        }
    }

    private fun pruneOldCrashFiles(dir: File) {
        val files = dir.listFiles { _, name -> name.endsWith(".txt") } ?: return
        if (files.size <= MAX_CRASH_FILES) return
        files.sortedByDescending { it.lastModified() }.drop(MAX_CRASH_FILES).forEach { it.delete() }
    }

    private fun baseDir(context: Context): File = File(context.filesDir, "diagnostics").apply { mkdirs() }
    private fun crashesDir(context: Context): File = File(baseDir(context), "crashes").apply { mkdirs() }
    private fun exportsDir(context: Context): File = File(baseDir(context), "exports").apply { mkdirs() }

    private fun formatTime(ms: Long): String = synchronized(timeFormat) { timeFormat.format(Date(ms)) }

    private fun getAppVersion(context: Context): String {
        return runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
            "${info.versionName} ($code)"
        }.getOrDefault("unknown")
    }
}

package org.videolan.vlc.gui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.FileProvider
import androidx.core.content.getSystemService
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.tools.AppDiagnostics
import org.videolan.vlc.R
import org.videolan.vlc.StartActivity
import org.videolan.vlc.gui.helpers.SpringTouchHelper
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Companion launcher activity ("VLC Diagnostics") providing offline crash reports,
 * Android 11+ historical exit reasons (native crashes / ANR / OOM), suspected memory-leak
 * alerts, live heap telemetry, PID logcat viewer, and one-tap file export/sharing.
 */
class DiagnosticsActivity : AppCompatActivity() {

    private enum class Tab { CRASHES, EVENTS, LEAKS, LOGCAT }

    private data class RowItem(
        val badge: String,
        val badgeColor: Int,
        val timeText: String,
        val title: String,
        val detail: String,
        val fullContent: String
    )

    private var activeTab = Tab.CRASHES
    private lateinit var telemetryView: TextView
    private lateinit var storageSummaryView: TextView
    private lateinit var recycler: RecyclerView
    private lateinit var emptyView: TextView
    private lateinit var tabCrashes: TextView
    private lateinit var tabEvents: TextView
    private lateinit var tabLeaks: TextView
    private lateinit var tabLogcat: TextView

    private val adapter = DiagnosticsAdapter { item -> showDetailDialog(item) }
    private var pendingExportFile: File? = null

    private val saveFileLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            val content = AppDiagnostics.buildCombinedReportText(this@DiagnosticsActivity)
            val saved = runCatching {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                } ?: error("Cannot open output stream")
            }
            withContext(Dispatchers.Main) {
                if (saved.isSuccess) {
                    Toast.makeText(this@DiagnosticsActivity, "Diagnostics exported to file", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(
                        this@DiagnosticsActivity,
                        "Export failed: ${saved.exceptionOrNull()?.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_diagnostics)

        val root = findViewById<View>(R.id.diag_root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.updatePadding(left = v.paddingLeft.coerceAtLeast(bars.left), top = bars.top, right = v.paddingRight.coerceAtLeast(bars.right), bottom = bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        telemetryView = findViewById(R.id.diag_telemetry_summary)
        storageSummaryView = findViewById(R.id.diag_storage_summary)
        recycler = findViewById(R.id.diag_recycler)
        emptyView = findViewById(R.id.diag_empty)
        tabCrashes = findViewById(R.id.diag_tab_crashes)
        tabEvents = findViewById(R.id.diag_tab_events)
        tabLeaks = findViewById(R.id.diag_tab_leaks)
        tabLogcat = findViewById(R.id.diag_tab_logcat)

        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter
        SpringTouchHelper.attachRecyclerView(recycler, pressedScale = 0.97f, pressedOffsetDp = 1f)

        setupControls()
        setupTabs()
        observeUpdates()
        refreshAll()
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
    }

    private fun setupControls() {
        val openAppBtn = findViewById<View>(R.id.diag_btn_open_app)
        val exportBtn = findViewById<View>(R.id.diag_btn_export_file)
        val shareBtn = findViewById<View>(R.id.diag_btn_share)
        val gcBtn = findViewById<View>(R.id.diag_btn_gc_scan)
        val hprofBtn = findViewById<View>(R.id.diag_btn_dump_hprof)
        val refreshBtn = findViewById<View>(R.id.diag_btn_refresh)
        val clearBtn = findViewById<View>(R.id.diag_btn_clear)

        listOf(openAppBtn, exportBtn, shareBtn, gcBtn, hprofBtn, refreshBtn, clearBtn, tabCrashes, tabEvents, tabLeaks, tabLogcat)
            .forEach { SpringTouchHelper.attach(it, pressedScale = 0.94f) }

        openAppBtn.setOnClickListener {
            startActivity(Intent(this, StartActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            })
        }

        exportBtn.setOnClickListener {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            saveFileLauncher.launch("vlc_redefined_diagnostics_$stamp.txt")
        }

        shareBtn.setOnClickListener {
            shareCombinedReport()
        }

        gcBtn.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                val retained = AppDiagnostics.forceGcAndScanLeaks()
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@DiagnosticsActivity,
                        if (retained == 0) "GC clean — 0 retained destroyed activities"
                        else "$retained destroyed object(s) still retained!",
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshAll()
                }
            }
        }

        hprofBtn.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                val file = AppDiagnostics.dumpHeapHprof(this@DiagnosticsActivity)
                withContext(Dispatchers.Main) {
                    if (file == null) {
                        Toast.makeText(this@DiagnosticsActivity, "Heap dump failed", Toast.LENGTH_SHORT).show()
                    } else {
                        shareSpecificFile(file, "application/octet-stream", "Share Heap Dump (.hprof)")
                    }
                    refreshAll()
                }
            }
        }

        refreshBtn.setOnClickListener { refreshAll() }

        clearBtn.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                AppDiagnostics.clearLogsAndCache(this@DiagnosticsActivity)
                withContext(Dispatchers.Main) {
                    refreshAll()
                    Toast.makeText(this@DiagnosticsActivity, "Logs & cache cleared", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val switchCapture = findViewById<SwitchCompat>(R.id.diag_switch_capture)
        val switchLeaks = findViewById<SwitchCompat>(R.id.diag_switch_leaks)
        val switchLogcat = findViewById<SwitchCompat>(R.id.diag_switch_logcat)

        switchCapture.isChecked = AppDiagnostics.isEnabled
        switchLeaks.isChecked = AppDiagnostics.isLeakWatchEnabled
        switchLogcat.isChecked = AppDiagnostics.isAutoLogcatEnabled

        switchCapture.setOnCheckedChangeListener { _, checked ->
            AppDiagnostics.setCaptureEnabled(this, checked)
        }
        switchLeaks.setOnCheckedChangeListener { _, checked ->
            AppDiagnostics.setLeakWatchEnabled(this, checked)
        }
        switchLogcat.setOnCheckedChangeListener { _, checked ->
            AppDiagnostics.setAutoLogcatEnabled(this, checked)
        }
    }

    private fun setupTabs() {
        tabCrashes.setOnClickListener { selectTab(Tab.CRASHES) }
        tabEvents.setOnClickListener { selectTab(Tab.EVENTS) }
        tabLeaks.setOnClickListener { selectTab(Tab.LEAKS) }
        tabLogcat.setOnClickListener { selectTab(Tab.LOGCAT) }
        updateTabStyles()
    }

    private fun selectTab(tab: Tab) {
        if (activeTab == tab) return
        activeTab = tab
        updateTabStyles()
        refreshList()
    }

    private fun updateTabStyles() {
        val pairs = listOf(
            tabCrashes to Tab.CRASHES,
            tabEvents to Tab.EVENTS,
            tabLeaks to Tab.LEAKS,
            tabLogcat to Tab.LOGCAT
        )
        pairs.forEach { (view, tab) ->
            val selected = tab == activeTab
            view.setBackgroundResource(if (selected) R.drawable.modern_hero_badge_bg else R.drawable.modern_hud_glass_pill)
            view.setTextColor(Color.parseColor(if (selected) "#0D0E12" else "#D0D5E2"))
        }
    }

    private fun observeUpdates() {
        lifecycleScope.launch {
            AppDiagnostics.updates.collect {
                refreshTelemetry()
                if (activeTab == Tab.EVENTS || activeTab == Tab.LEAKS) {
                    refreshList()
                }
            }
        }
        lifecycleScope.launch {
            while (isActive) {
                refreshTelemetry()
                delay(2500L)
            }
        }
    }

    private fun refreshAll() {
        refreshTelemetry()
        refreshList()
    }

    private fun refreshTelemetry() {
        val snap = AppDiagnostics.getMemorySnapshot(this)
        val crashes = AppDiagnostics.getCrashReports(this).size
        telemetryView.text = String.format(
            Locale.US,
            "Java %.1f/%.1f MB | Native %.1f MB | PSS %.1f MB\nCrashes: %d | Retained: %d | Leaks: %d | Activities: %d",
            snap.javaUsedMb, snap.javaMaxMb, snap.nativeAllocatedMb, snap.totalPssMb,
            crashes, snap.retainedDestroyedCount, snap.suspectedLeakCount, snap.activeActivities
        )
        lifecycleScope.launch(Dispatchers.IO) {
            val breakdown = AppDiagnostics.getStorageBreakdown(this@DiagnosticsActivity)
            val mb = 1024.0 * 1024.0
            val text = String.format(
                Locale.US,
                "Storage %.1f MB | Diag & Heap: %.2f MB | Crash Logs: %.2f MB\nThumbs & DB: %.2f MB | App Cache: %.2f MB",
                breakdown.totalBytes / mb,
                breakdown.diagnosticsAndHeapBytes / mb,
                breakdown.externalCrashLogsBytes / mb,
                breakdown.thumbnailsAndDbBytes / mb,
                breakdown.appCacheBytes / mb
            )
            withContext(Dispatchers.Main) {
                storageSummaryView.text = text
            }
        }
    }

    private fun refreshList() {
        val tab = activeTab
        lifecycleScope.launch(Dispatchers.IO) {
            val items = when (tab) {
                Tab.CRASHES -> buildCrashItems()
                Tab.EVENTS -> buildEventItems()
                Tab.LEAKS -> buildLeakItems()
                Tab.LOGCAT -> buildLogcatItems()
            }
            withContext(Dispatchers.Main) {
                adapter.submit(items)
                emptyView.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun buildCrashItems(): List<RowItem> {
        val out = ArrayList<RowItem>()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

        AppDiagnostics.getCrashReports(this).forEach { crash ->
            out.add(
                RowItem(
                    badge = "CRASH",
                    badgeColor = Color.parseColor("#FF5252"),
                    timeText = fmt.format(Date(crash.timestampMs)),
                    title = crash.summary,
                    detail = crash.content.lineSequence().dropWhile { !it.startsWith("--- STACK") }.take(5).joinToString("\n"),
                    fullContent = crash.content
                )
            )
        }

        AppDiagnostics.getSystemExitReasons(this).forEach { exit ->
            val isBad = exit.reason.contains("CRASH") || exit.reason == "ANR" || exit.reason == "LOW_MEMORY_KILL"
            val color = if (isBad) Color.parseColor("#FF8800") else Color.parseColor("#7E879A")
            val full = buildString {
                appendLine("Exit Reason: ${exit.reason}")
                appendLine("Time: ${fmt.format(Date(exit.timestampMs))}")
                appendLine("Importance: ${exit.importance} | PSS: ${String.format(Locale.US, "%.1f MB", exit.pssMb)}")
                if (exit.description.isNotBlank()) appendLine("Description: ${exit.description}")
                if (exit.traceSnippet.isNotBlank()) {
                    appendLine()
                    appendLine("--- SYSTEM TRACE ---")
                    appendLine(exit.traceSnippet)
                }
            }
            out.add(
                RowItem(
                    badge = exit.reason,
                    badgeColor = color,
                    timeText = fmt.format(Date(exit.timestampMs)),
                    title = if (exit.description.isNotBlank()) exit.description else "Process exit (${exit.importance})",
                    detail = "PSS ${String.format(Locale.US, "%.1f MB", exit.pssMb)}${if (exit.traceSnippet.isNotBlank()) " · Tap to inspect system trace" else ""}",
                    fullContent = full
                )
            )
        }
        return out
    }

    private fun buildEventItems(): List<RowItem> {
        return AppDiagnostics.getEvents(300).map { ev ->
            val color = when (ev.level) {
                AppDiagnostics.Level.CRASH -> Color.parseColor("#FF5252")
                AppDiagnostics.Level.ERROR -> Color.parseColor("#FF6B6B")
                AppDiagnostics.Level.LEAK -> Color.parseColor("#FFB74D")
                AppDiagnostics.Level.WARN -> Color.parseColor("#FF8800")
                AppDiagnostics.Level.INFO -> Color.parseColor("#4CAF50")
            }
            RowItem(
                badge = "${ev.category}/${ev.level}",
                badgeColor = color,
                timeText = ev.timeText,
                title = ev.title,
                detail = ev.detail,
                fullContent = "[${ev.timeText}] [${ev.level}] [${ev.category}]\n${ev.title}\n\n${ev.detail}"
            )
        }
    }

    private fun buildLeakItems(): List<RowItem> {
        val out = ArrayList<RowItem>()
        AppDiagnostics.getActiveWatchedSummary().forEach { line ->
            out.add(
                RowItem(
                    badge = if (line.startsWith("[LEAK]")) "LEAK" else "WATCHING",
                    badgeColor = if (line.startsWith("[LEAK]")) Color.parseColor("#FF5252") else Color.parseColor("#FFB74D"),
                    timeText = "Live reference",
                    title = line,
                    detail = "Tap 'GC & Scan' above to verify whether object clears after GC",
                    fullContent = line
                )
            )
        }
        AppDiagnostics.getLeaks(this).forEach { line ->
            out.add(
                RowItem(
                    badge = "LOGGED LEAK",
                    badgeColor = Color.parseColor("#FF5252"),
                    timeText = "Recorded",
                    title = line,
                    detail = "Captured after destroy + post-GC verification",
                    fullContent = line
                )
            )
        }
        return out
    }

    private fun buildLogcatItems(): List<RowItem> {
        return AppDiagnostics.readOwnLogcat(350).asReversed().map { line ->
            val badge = when {
                line.contains(" E ") || line.contains(" F ") -> "ERR"
                line.contains(" W ") -> "WARN"
                line.contains("frostsoulx", ignoreCase = true) -> "ATMOS"
                else -> "LOG"
            }
            val color = when (badge) {
                "ERR" -> Color.parseColor("#FF5252")
                "WARN" -> Color.parseColor("#FF8800")
                "ATMOS" -> Color.parseColor("#4FC3F7")
                else -> Color.parseColor("#9AA3B5")
            }
            RowItem(
                badge = badge,
                badgeColor = color,
                timeText = line.take(18),
                title = line.drop(19).trim().take(120),
                detail = line,
                fullContent = line
            )
        }
    }

    private fun shareCombinedReport() {
        lifecycleScope.launch(Dispatchers.IO) {
            val file = AppDiagnostics.exportReportToFile(this@DiagnosticsActivity)
            pendingExportFile = file
            withContext(Dispatchers.Main) {
                shareSpecificFile(file, "text/plain", "Share VLC Diagnostics Report")
            }
        }
    }

    private fun shareSpecificFile(file: File, mime: String, chooserTitle: String) {
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.provider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, chooserTitle))
        }.onFailure { err ->
            Toast.makeText(this, "Share failed: ${err.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showDetailDialog(item: RowItem) {
        val textView = TextView(this).apply {
            text = item.fullContent
            textSize = 11.5f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(Color.parseColor("#DDE3EF"))
            setTextIsSelectable(true)
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val scroll = ScrollView(this).apply { addView(textView) }
        AlertDialog.Builder(this, R.style.ThemeOverlay_VLC_AlertDialog_Dark)
            .setTitle(item.title.take(64))
            .setView(scroll)
            .setPositiveButton("Copy") { _, _ ->
                getSystemService<ClipboardManager>()?.setPrimaryClip(ClipData.newPlainText("VLC Diagnostics", item.fullContent))
                Toast.makeText(this, R.string.copied_to_clipboard, Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Export All") { _, _ ->
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                saveFileLauncher.launch("vlc_redefined_diagnostics_$stamp.txt")
            }
            .setNegativeButton(android.R.string.ok, null)
            .show()
    }

    private class DiagnosticsAdapter(
        private val onClick: (RowItem) -> Unit
    ) : RecyclerView.Adapter<DiagnosticsAdapter.VH>() {

        private val items = ArrayList<RowItem>()

        fun submit(newItems: List<RowItem>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.diag_list_item, parent, false)
            return VH(view, onClick)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.bind(items[position])
        }

        override fun getItemCount(): Int = items.size

        class VH(itemView: View, private val onClick: (RowItem) -> Unit) : RecyclerView.ViewHolder(itemView) {
            private val badge: TextView = itemView.findViewById(R.id.diag_badge)
            private val time: TextView = itemView.findViewById(R.id.diag_time)
            private val title: TextView = itemView.findViewById(R.id.diag_title)
            private val detail: TextView = itemView.findViewById(R.id.diag_detail)
            private var current: RowItem? = null

            init {
                itemView.setOnClickListener { current?.let(onClick) }
            }

            fun bind(item: RowItem) {
                current = item
                badge.text = item.badge
                badge.backgroundTintList = android.content.res.ColorStateList.valueOf(item.badgeColor)
                time.text = item.timeText
                title.text = item.title
                detail.text = item.detail
                detail.visibility = if (item.detail.isBlank()) View.GONE else View.VISIBLE
            }
        }
    }
}

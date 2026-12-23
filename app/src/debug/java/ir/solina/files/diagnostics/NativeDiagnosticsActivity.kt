package ir.solina.files.diagnostics

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Process
import android.os.PowerManager
import android.os.SystemClock
import android.content.IntentFilter
import android.provider.DocumentsContract
import android.system.Os
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import ir.solina.files.BuildConfig
import ir.solina.files.R
import ir.solina.files.core.fs.LocalReadBenchmark
import ir.solina.files.core.nativebridge.NativeBridge
import ir.solina.files.core.nativebridge.NativeSoak
import ir.solina.files.core.nativebridge.PhysicalStatsFixture
import ir.solina.files.ui.i18n.AppLocales
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

/** Explicitly launched debug-only utility. Intents never start an operation. */
class NativeDiagnosticsActivity : Activity() {
    private data class Volume(val id: String, val label: String, val directory: File)
    private data class Mode(val label: Int, val profile: NativeSoak.Profile?, val physical: Boolean = false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private lateinit var volumes: List<Volume>
    private lateinit var volumeSelector: Spinner
    private lateinit var modeSelector: Spinner
    private lateinit var logical: CheckBox
    private lateinit var start: Button
    private lateinit var saf: Button
    private lateinit var stop: Button
    private lateinit var share: Button
    private lateinit var copy: Button
    private lateinit var status: TextView
    private lateinit var output: TextView
    private lateinit var reportFile: File
    private var reportText = ""
    private val modes = listOf(
        Mode(R.string.diagnostics_baseline, null),
        Mode(R.string.diagnostics_smoke, NativeSoak.Profile.named("smoke")),
        Mode(R.string.diagnostics_stress, NativeSoak.Profile.named("stress")),
        Mode(R.string.diagnostics_soak, NativeSoak.Profile.named("stress").copy(rounds = 100, largeMiB = 1024)),
        Mode(R.string.diagnostics_full, NativeSoak.Profile.named("full")),
        Mode(R.string.diagnostics_physical, null, physical = true),
    )

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocales.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        setTheme(if (night) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
        super.onCreate(savedInstanceState)
        reportFile = File(noBackupFilesDir, "solina-native-diagnostics.txt")
        // A killed process leaves an explicitly incomplete report. Never infer PASS.
        reportText = runCatching { if (reportFile.length() <= MAX_REPORT_BYTES) reportFile.readText() else "" }.getOrDefault("")
        volumes = availableVolumes()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LOCALE
        }
        val scroll = ScrollView(this).apply { isFillViewport = true; addView(root) }
        setContentView(scroll)
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            val margin = dp(16)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(margin + bars.left, margin + bars.top, margin + bars.right, margin + bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(margin + insets.systemWindowInsetLeft, margin + insets.systemWindowInsetTop,
                    margin + insets.systemWindowInsetRight, margin + insets.systemWindowInsetBottom)
            }
            insets
        }
        scroll.requestApplyInsets()
        root.addView(TextView(this).apply { text = getString(R.string.diagnostics_title); textSize = 23f })
        root.addView(TextView(this).apply { text = getString(R.string.diagnostics_description); setPadding(0, dp(8), 0, dp(8)) })
        root.addView(TextView(this).apply { text = getString(R.string.diagnostics_volume) })
        volumeSelector = selector(volumes.map { it.label }).also(root::addView)
        root.addView(TextView(this).apply { text = getString(R.string.diagnostics_mode) })
        modeSelector = selector(modes.map { getString(it.label) }).also(root::addView)
        logical = CheckBox(this).apply { text = getString(R.string.diagnostics_sparse); isChecked = false }.also(root::addView)
        start = button(root, R.string.diagnostics_start) { confirmLocal() }
        saf = button(root, R.string.diagnostics_saf) { chooseSaf() }
        stop = button(root, R.string.diagnostics_stop) {
            status.text = getString(R.string.diagnostics_stopping)
            stop.isEnabled = false
            job?.cancel()
        }
        status = TextView(this).apply {
            text = getString(when {
                reportText.isBlank() -> R.string.diagnostics_ready
                reportText.lineSequence().any { it == "RESULT=PASS_WITH_SKIPS" } -> R.string.diagnostics_pass_with_skips
                reportText.lineSequence().any { it == "RESULT=PASS" } -> R.string.diagnostics_pass
                reportText.lineSequence().any { it.startsWith("RESULT=FAILED") } -> R.string.diagnostics_failed
                reportText.lineSequence().any { it.startsWith("RESULT=CANCELLED") } -> R.string.diagnostics_cancelled
                else -> R.string.diagnostics_interrupted
            })
        }.also(root::addView)
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        share = Button(this).apply { text = getString(R.string.diagnostics_share); setOnClickListener { shareReport() } }
        copy = Button(this).apply { text = getString(R.string.diagnostics_copy); setOnClickListener { copyReport() } }
        actions.addView(share, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(actions)
        output = TextView(this).apply {
            textSize = 12f
            textDirection = View.TEXT_DIRECTION_LTR
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
            text = reportText
            setPadding(0, dp(8), 0, dp(16))
        }.also(root::addView)
        running(false)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun availableVolumes(): List<Volume> = buildList {
        add(Volume("internal", getString(R.string.diagnostics_internal), cacheDir))
        getExternalFilesDirs(null).forEachIndexed { index, dir ->
            if (dir != null) {
                // A removable volume can vanish while building the selector.
                runCatching {
                    if (Environment.getExternalStorageState(dir) == Environment.MEDIA_MOUNTED && dir.canWrite()) {
                        val label = getString(if (Environment.isExternalStorageRemovable(dir)) R.string.diagnostics_removable
                            else R.string.diagnostics_external, index)
                        add(Volume("external:$index", label, dir))
                    }
                }
            }
        }
    }

    private fun selector(labels: List<String>) = Spinner(this).apply {
        adapter = ArrayAdapter(this@NativeDiagnosticsActivity, android.R.layout.simple_spinner_item, labels).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
    }

    private fun button(parent: LinearLayout, textId: Int, action: () -> Unit): Button =
        Button(this).apply {
            text = getString(textId)
            setOnClickListener { action() }
            parent.addView(this)
        }

    private fun running(value: Boolean) {
        volumeSelector.isEnabled = !value
        modeSelector.isEnabled = !value
        logical.isEnabled = !value
        start.isEnabled = !value
        saf.isEnabled = !value
        stop.isEnabled = value
        share.isEnabled = !value && reportText.isNotEmpty()
        copy.isEnabled = !value && reportText.isNotEmpty()
        if (value) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun confirmLocal() {
        val volume = volumes[volumeSelector.selectedItemPosition]
        val mode = modes[modeSelector.selectedItemPosition]
        val sparse = logical.isChecked
        val profile = mode.profile
        val needed = when {
            mode.physical -> PhysicalStatsFixture.FULL_MIB + PhysicalStatsFixture.RESERVE_MIB
            profile == null -> 128L
            else -> 2L * profile.largeMiB + 768L
        }
        AlertDialog.Builder(this)
            .setTitle(getString(mode.label))
            .setMessage(getString(R.string.diagnostics_confirm, volume.label, needed))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.diagnostics_start) { _, _ ->
                runTest(volume.id) { report ->
                    check(volume.directory.usableSpace >= needed * 1024 * 1024) { "Insufficient free space" }
                    report("volume=${volume.id} freeBytes=${volume.directory.usableSpace} mode=${if (mode.physical) "physical50GiB" else profile ?: "baseline"}")
                    if (mode.physical) PhysicalStatsFixture.run(volume.directory, allocatedBytes =
                        { file -> runCatching { Os.stat(file.path).st_blocks * 512L }.getOrNull() }, report = report)
                    else if (profile == null) LocalReadBenchmark.run(volume.directory, report)
                    else NativeSoak.run(volume.directory, profile, sparse,
                        { file -> runCatching { Os.stat(file.path).st_blocks * 512L }.getOrNull() }, report)
                }
            }.show()
    }

    private fun chooseSaf() {
        AlertDialog.Builder(this)
            .setTitle(R.string.diagnostics_saf)
            .setMessage(R.string.diagnostics_saf_confirm)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.diagnostics_choose_folder) { _, _ ->
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION), SAF_REQUEST)
                } catch (_: android.content.ActivityNotFoundException) {
                    status.text = getString(R.string.diagnostics_no_picker)
                }
            }.show()
    }

    @Deprecated("The debug-only Activity uses the platform picker to keep dependencies small.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != SAF_REQUEST || resultCode != RESULT_OK || job?.isActive == true) return
        val tree: Uri = data?.data ?: return
        val wanted = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (!DocumentsContract.isTreeUri(tree) || (data.flags and wanted) != wanted) {
            status.text = getString(R.string.diagnostics_saf_grant_missing)
            return
        }
        // Use the temporary result grant only, never take/release persisted
        // access belonging to the file manager.
        runTest("SAF") { report -> SafDiagnostic.run(applicationContext, tree, report) }
    }

    private fun runTest(name: String, block: suspend ((String) -> Unit) -> Unit) {
        if (job?.isActive == true || !PROCESS_RUNNING.compareAndSet(false, true)) {
            status.text = getString(R.string.diagnostics_already_running)
            return
        }
        running(true)
        reportText = ""
        output.text = ""
        status.text = getString(R.string.diagnostics_running)
        // Install finally before yielding, even if the Activity is immediately stopped.
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var outcome = R.string.diagnostics_failed
            try {
                withContext(Dispatchers.IO) {
                    reportFile.writeText("")
                    val text = StringBuilder()
                    var skipped = false
                    var truncated = false
                    var lastUi = 0L
                    fun report(line: String) {
                        val clean = line.replace('\r', ' ').take(2000)
                        if (clean.contains(" SKIPPED:")) skipped = true
                        val terminal = clean.startsWith("RESULT=") || clean.startsWith("cpuMs=")
                        // Reserve space for the result and final metrics, even in a long run.
                        if (terminal || text.length + clean.length + 1 <= MAX_REPORT_BYTES / 3 - 5000) {
                            text.appendLine(clean)
                            reportFile.appendText("$clean\n")
                        } else if (!truncated) {
                            truncated = true
                            val marker = "REPORT_TRUNCATED (final result and metrics retained)"
                            text.appendLine(marker)
                            reportFile.appendText("$marker\n")
                        }
                        val now = SystemClock.elapsedRealtime()
                        if (terminal || now - lastUi >= 500) {
                            lastUi = now
                            val current = text.toString()
                            runOnUiThread {
                                if (!isDestroyed) {
                                    reportText = current
                                    output.text = current
                                }
                            }
                        }
                    }
                    val manager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                    val memory = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
                    val battery = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
                    fun charge(): Int? = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
                    fun thermal(): String {
                        val temperature = runCatching {
                            registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                                ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                                ?.takeIf { it != Int.MIN_VALUE }
                        }.getOrNull()
                        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                            getSystemService(PowerManager::class.java)?.currentThermalStatus else null
                        return "batteryTempTenthsC=$temperature thermalStatus=$thermal"
                    }
                    val before = Process.getElapsedCpuTime()
                    report("START task=$name device=${Build.MODEL} sdk=${Build.VERSION.SDK_INT} " +
                        "abi=${Build.SUPPORTED_ABIS.joinToString()} build=${BuildConfig.BUILD_TYPE} " +
                        "version=${BuildConfig.VERSION_NAME} revision=${BuildConfig.DIAGNOSTICS_REVISION} native=${NativeBridge.nativeVersion()} " +
                        "lowRam=${manager.isLowRamDevice} ramBytes=${memory.totalMem} chargeCounterBefore=${charge()} ${thermal()}")
                    try {
                        block(::report)
                        currentCoroutineContext().ensureActive()
                        report(if (skipped) "RESULT=PASS_WITH_SKIPS" else "RESULT=PASS")
                        outcome = if (skipped) R.string.diagnostics_pass_with_skips else R.string.diagnostics_pass
                    } catch (e: CancellationException) {
                        report("RESULT=CANCELLED (not a completed test)")
                        outcome = R.string.diagnostics_cancelled
                        throw e
                    } catch (e: Exception) {
                        // Do not disclose selected tree URI or personal provider paths.
                        val detail = if (name == "SAF") e.javaClass.simpleName else
                            "${e.javaClass.simpleName}: ${e.message.orEmpty().replace(cacheDir.path, "<private-cache>")}"
                        report("RESULT=FAILED $detail")
                        outcome = R.string.diagnostics_failed
                    } finally {
                        report("cpuMs=${Process.getElapsedCpuTime() - before} chargeCounterAfter=${charge()} " +
                            "(microAh; unsupported may be null or Int.MIN_VALUE) ${thermal()}")
                    }
                }
            } catch (_: CancellationException) {
                outcome = R.string.diagnostics_cancelled
            } catch (_: Exception) {
                outcome = R.string.diagnostics_failed
            } finally {
                PROCESS_RUNNING.set(false)
                if (!isDestroyed) {
                    status.text = getString(outcome)
                    running(false)
                }
            }
        }
    }

    private fun shareReport() {
        if (job?.isActive == true || reportText.isBlank()) return
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, reportText), getString(R.string.diagnostics_share)))
    }

    private fun copyReport() {
        if (job?.isActive == true || reportText.isBlank()) return
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText(getString(R.string.diagnostics_title), reportText))
        status.text = getString(R.string.diagnostics_copied)
    }

    override fun onStop() {
        super.onStop()
        if (job?.isActive == true && !isChangingConfigurations) {
            status.text = getString(R.string.diagnostics_stopping)
            stop.isEnabled = false
            job?.cancel() // Never keep a storage stress test running invisibly.
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val SAF_REQUEST = 9401
        private const val MAX_REPORT_BYTES = 192_000
        private val PROCESS_RUNNING = AtomicBoolean(false)
    }
}

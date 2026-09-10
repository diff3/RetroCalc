package com.retrocalc.app

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.widget.Button
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.PreferenceManager
import com.retrocalc.app.jni.TilemJniBridge
import com.retrocalc.app.util.LcdPalette
import com.retrocalc.app.util.LcdUtils
import com.retrocalc.app.util.RomUtils
import java.io.File


const val PREFS_KEY_PALETTE = "lcd_palette"

class MainActivity : AppCompatActivity() {

    companion object {
        init {
            System.loadLibrary("retrocalc")
        }

        var instance: MainActivity? = null
    }

    private val TAG = "RetroCalc MainActivity.kt"
    private val emulatorLock = Any()

    private lateinit var lcdView: ImageView
    private var lcdTouch: LcdTouchController? = null
    private var isEmulatorRunning = false
    private lateinit var prefs: SharedPreferences
    private var currentPalette = LcdPalette.TI_MONO
    private var allowLcdRendering = false 
    // Written by the startIfRomValid() worker (false at entry, true only once the
    // whole async startup - startEmulatorWithModel + state restore + wake - has
    // finished). Read from the import worker thread to keep a program transfer
    // from overlapping (and being cancelled by) startup/state-restore.
    @Volatile private var emulatorIsReady = false

    
    private var frameCounter = 0

    private val keepAwakeHandler = Handler(Looper.getMainLooper())
    private val keepAwakeRunnable = object : Runnable {
        override fun run() {
            TilemJniBridge.keepCalculatorAwake()
            keepAwakeHandler.postDelayed(this, 30000) // var 30:e sekund
        }
    }

    // --- Periodic autosave --------------------------------------------------
    // Runs off the UI thread. Every tick asks the native layer to persist the
    // emulator state, but only if it actually changed since the last save
    // (native dirty flag). The transactional write itself is done natively.
    private val autosaveIntervalMs = 60_000L
    private var autosaveThread: HandlerThread? = null
    private var autosaveHandler: Handler? = null
    private val autosaveRunnable = object : Runnable {
        override fun run() {
            try {
                if (isEmulatorRunning && emulatorIsReady && SettingsHelper.autoSaveState) {
                    val ok = RomUtils.autosaveEmulatorStateIfDirty(this@MainActivity)
                    Log.d(TAG, "autosaveRunnable: ok=$ok")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "autosaveRunnable: autosave failed", t)
            } finally {
                autosaveHandler?.postDelayed(this, autosaveIntervalMs)
            }
        }
    }

    private fun startAutosaveLoop() {
        if (autosaveThread != null) return
        autosaveThread = HandlerThread("retrocalc-autosave").apply { start() }
        autosaveHandler = Handler(autosaveThread!!.looper)
        autosaveHandler?.postDelayed(autosaveRunnable, autosaveIntervalMs)
        Log.d(TAG, "startAutosaveLoop: every ${autosaveIntervalMs}ms")
    }

    private fun stopAutosaveLoop() {
        autosaveHandler?.removeCallbacks(autosaveRunnable)
        autosaveThread?.quitSafely()
        autosaveThread = null
        autosaveHandler = null
    }


    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == PREFS_KEY_PALETTE) {
            val idx = prefs.getInt(PREFS_KEY_PALETTE, LcdPalette.TI_MONO.ordinal)
            currentPalette = LcdPalette.fromOrdinal(idx)

            Log.d(TAG, "prefListener: Palette changed to ${currentPalette.name}")
            // LcdUtils.drawTextOnLcd(this, lcdView, "Loading Rom", 18f, Color.CYAN)
            Handler(Looper.getMainLooper()).postDelayed({}, 400)
        }
    }

// external fun sendProgramToCalc(path: String): Boolean

override fun onCreate(savedInstanceState: Bundle?) {
    Log.d(TAG, "onCreate: Starting MainActivity")
    Log.i("RetroCalcTransfer", "LIFECYCLE onCreate savedState=${savedInstanceState != null} thread=${Thread.currentThread().name}")

    // setTheme(R.style.ClassicTheme)
    super.onCreate(savedInstanceState)

    SettingsHelper.init(this)
    instance = this

    Log.i("RetroCalcTransfer", "LIFECYCLE onCreate -> stopEmulator()")
    TilemJniBridge.stopEmulator()
    initLayout()

    Log.d(TAG, "onCreate: Completed setup")
}

override fun onResume() {
    super.onResume()
    Log.i("RetroCalcTransfer", "LIFECYCLE onResume isEmulatorRunning=$isEmulatorRunning emulatorIsReady=$emulatorIsReady")
}

override fun onPause() {
    Log.i("RetroCalcTransfer", "LIFECYCLE onPause isEmulatorRunning=$isEmulatorRunning emulatorIsReady=$emulatorIsReady")
    super.onPause()
}

override fun onDestroy() {
    Log.i("RetroCalcTransfer", "LIFECYCLE onDestroy isFinishing=$isFinishing isChangingConfigurations=$isChangingConfigurations")
    super.onDestroy()
}

override fun onStart() {
    val currentPalette = SettingsHelper.getCurrentPalette(this)
    keepAwakeHandler.post(keepAwakeRunnable)
    startAutosaveLoop()

    super.onStart()
    Log.d(TAG, "onStart: Invoked")
    Log.i("RetroCalcTransfer", "LIFECYCLE onStart isEmulatorRunning=$isEmulatorRunning nativeRunning=${runCatching { TilemJniBridge.isEmulatorRunning() }.getOrNull()}")

    if (isEmulatorRunning) {
        Log.i(TAG, "onStart: Emulator already running")
        return
    }

    val prefs = getSharedPreferences("tilem_prefs", MODE_PRIVATE)
    val romPath = prefs.getString("current_rom", null) ?: run {
        Log.w(TAG, "onStart No ROM path in prefs")
        runOnUiThread {
           LcdUtils.drawTextOnLcd(
            lcdView = lcdView,
            text = "No ROM found\npress 2nd+on\nfor settings",
            textSize = 8f,
            textColor = currentPalette.on,
            backgroundColor = currentPalette.off
        )
        }
        return
    }

    val romFile = File(romPath)
    if (!romFile.exists() || !TilemJniBridge.validateRom(romFile.absolutePath)) {
        Log.e(TAG, "onStart: ROM invalid or missing: $romPath")
        return
    }

    // Låt startIfRomValid() ta hand om allt
    startIfRomValid()
}

fun trySaveStateIfReady() {
    if (!isEmulatorRunning || !emulatorIsReady) {
        Log.w(TAG, "trySaveStateIfReady: Emulator not ready, skipping save")
        return
    }
    if (!SettingsHelper.autoSaveState) return

    // Native save does fsync + verification; keep it off the UI thread.
    Thread {
        try {
            RomUtils.saveEmulatorState(this)
            Log.d(TAG, "trySaveStateIfReady: state saved")
        } catch (t: Throwable) {
            Log.e(TAG, "trySaveStateIfReady: save failed", t)
        }
    }.start()
}


    override fun onStop() {
        Log.d(TAG, "onStop: persisting state and stopping emulator")
        Log.i("RetroCalcTransfer", "LIFECYCLE onStop begin isEmulatorRunning=$isEmulatorRunning emulatorIsReady=$emulatorIsReady isChangingConfigurations=$isChangingConfigurations")
        keepAwakeHandler.removeCallbacks(keepAwakeRunnable)
        stopAutosaveLoop()

        // Persist now, before Android is free to kill the process. Do the disk
        // work off the UI thread but wait (bounded) so it actually completes.
        // The native save is transactional, so even a killed process mid-write
        // cannot corrupt the last good state.
        if (SettingsHelper.autoSaveState && isEmulatorRunning && emulatorIsReady) {
            val saver = Thread {
                try {
                    RomUtils.saveEmulatorState(this)
                } catch (t: Throwable) {
                    Log.e(TAG, "onStop: save failed", t)
                }
            }
            saver.start()
            saver.join(1500)
            if (saver.isAlive) Log.w(TAG, "onStop: save still running after 1500ms, letting it finish in background")
        }

        Log.i("RetroCalcTransfer", "LIFECYCLE onStop -> stopEmulator()")
        TilemJniBridge.stopEmulator()
        isEmulatorRunning = false
        super.onStop()
        Log.i("RetroCalcTransfer", "LIFECYCLE onStop end")
    }

private fun initLayout() {
    setContentView(R.layout.activity_main)

    lcdView = findViewById(R.id.lcdView)

    lcdTouch?.release()
    lcdTouch = LcdTouchController(this, lcdView).also { it.attach() }

    KeypadBinder.setup(this) { code ->
        Log.d(TAG, "Pressed key: $code")
        TilemJniBridge.sendKey(code)
    }

    TilemJniBridge.nativeSetCallback()

    prefs = PreferenceManager.getDefaultSharedPreferences(this)
    currentPalette = LcdPalette.fromOrdinal(
        prefs.getInt(PREFS_KEY_PALETTE, LcdPalette.TI_MONO.ordinal)
    )
    prefs.registerOnSharedPreferenceChangeListener(prefListener)

    LcdUtils.drawDummyLcd(lcdView, currentPalette.off)

    allowLcdRendering = false
    frameCounter = 0

    LcdUtils.lcdFrameReceiver = { data ->
        frameCounter++
        //if (!allowLcdRendering) return
        LcdUtils.renderLcdFrame(this, lcdView, data, currentPalette.on, currentPalette.off)

        // Once per frame re-read the TI-OS modifier flag (one cheap JNI int) so
        // OS-driven changes RetroCalc never initiated (CATALOG auto alpha-lock,
        // a 2nd consumed by a menu, error dialogs) show on the keyboard. Repaint
        // only when it actually changed.
        if (com.retrocalc.app.util.ModifierIndicator.refresh()) {
            runOnUiThread { KeypadBinder.forceUiRefresh() }
        }
    }

    KeypadBinder.resetDefaultButtonTexts(this)

    Log.d(TAG, "initLayout: Done")
}


fun startIfRomValid() {
    synchronized(emulatorLock) {
        if (isEmulatorRunning) return
        isEmulatorRunning = true
    }
    // A fresh startup/state-restore is about to run on the worker below; block
    // any program import (see importProgramFromUri) until it has fully finished.
    emulatorIsReady = false

    val prefs = getSharedPreferences("tilem_prefs", MODE_PRIVATE)
    val romPath = prefs.getString("current_rom", null) ?: run {
        Log.w(TAG, "startIfRomValid: No ROM path")
        synchronized(emulatorLock) { isEmulatorRunning = false }
        return
    }

    val romFile = File(romPath)
    if (!romFile.exists() || !TilemJniBridge.validateRom(romFile.absolutePath)) {
        Log.e(TAG, "startIfRomValid: ROM missing or invalid")
        synchronized(emulatorLock) { isEmulatorRunning = false }
        return
    }

    Thread {
        Log.d(TAG, "startIfRomValid: Starting emulator")
        val modelId = RomUtils.getEffectiveModelId(this, romFile.absolutePath)
        Log.i(TAG, "startIfRomValid: model='$modelId' (${RomUtils.modelName(modelId)})")
        Log.i("RetroCalcTransfer", "STARTUP startEmulatorWithModel begin model='$modelId' thread=${Thread.currentThread().name}")
        val started = TilemJniBridge.startEmulatorWithModel(romFile.absolutePath, modelId)
        Log.i("RetroCalcTransfer", "STARTUP startEmulatorWithModel end started=$started")

        // Arm the native transfer-capability backstop from the single source of
        // truth, REGARDLESS of `started`: startEmulatorWithModel() returns false
        // when the native emulator is already alive (Activity recreated / app
        // resumed while the process persisted), and in that case the emulator is
        // perfectly usable - it must not be left with transfer gated off.
        val transferAllowed = RomUtils.supportsProgramTransfer(romFile.absolutePath)
        TilemJniBridge.setProgramTransferAllowed(transferAllowed)
        Log.i("RetroCalcTransfer",
            "startIfRomValid: rom=${romFile.name} model='$modelId' started=$started " +
            "supportsProgramTransfer=$transferAllowed -> setProgramTransferAllowed($transferAllowed)")

        if (!started) {
            Log.e(TAG, "startIfRomValid: startEmulatorWithModel returned false " +
                "(already running or load failed) - not re-initialising")
            synchronized(emulatorLock) { isEmulatorRunning = false }
            // The native emulator is still alive and usable in the "already
            // running" case - don't leave an import blocked forever waiting for
            // a readiness flag that this bailed-out worker will never set.
            if (runCatching { TilemJniBridge.isEmulatorRunning() }.getOrDefault(false)) {
                emulatorIsReady = true
                Log.i("RetroCalcTransfer", "STARTUP not re-initialising; native emulator already running -> emulatorIsReady=true")
            }
            return@Thread
        }

        val speedPercent = SettingsHelper.getEmulationSpeedPercent(this)
        TilemJniBridge.setEmulationSpeed(speedPercent / 100f)
        Log.i(TAG, "startIfRomValid: emulationSpeed=$speedPercent%")

     
        Thread.sleep(200)

        // Start rendering direkt
        runOnUiThread {
            allowLcdRendering = true
            frameCounter = 0
            Log.d(TAG, "startIfRomValid: LCD rendering enabled")
        }

        val restored = if (SettingsHelper.autoSaveState) {
            Log.i("RetroCalcTransfer", "STATE_LOAD_BEGIN thread=${Thread.currentThread().name}")
            val r = RomUtils.loadEmulatorStateWithRecovery(this)
            Log.i("RetroCalcTransfer", "STATE_LOAD_END restored=$r")
            r
        } else {
            Log.i("RetroCalcTransfer", "STATE_LOAD_SKIPPED autoSaveState=false")
            false
        }
        Log.i(TAG, "startIfRomValid: state restored=$restored")

        // Tryck på ON-knapp efter state (boot-only pulse - see wakeCalculator() doc)
        Thread.sleep(100)
        TilemJniBridge.wakeCalculator()
        Log.d(TAG, "startIfRomValid: ON key pressed")

        emulatorIsReady = true
        Log.i("RetroCalcTransfer", "STARTUP emulatorIsReady=true (startup thread complete)")
        Log.i(TAG, "startIfRomValid: Emulator fully ready")
    }.start()

    
}


 

 
    
fun shutdownEmulator() {
    synchronized(emulatorLock) {
        if (!isEmulatorRunning) return

        Log.d(TAG, "shutdownEmulator: Stopping emulator")
        Log.i("RetroCalcTransfer", "LIFECYCLE shutdownEmulator -> stopEmulator() thread=${Thread.currentThread().name}")
        TilemJniBridge.stopEmulator()
        isEmulatorRunning = false
    }
}

fun activateRomAndRestart(romFile: File) {
    Log.i(TAG, "activateRomAndRestart: ROM=${romFile.name}")
    Log.i("RetroCalcTransfer", "LIFECYCLE activateRomAndRestart rom=${romFile.name}")

    getSharedPreferences("tilem_prefs", MODE_PRIVATE).edit()
        .putString("current_rom", romFile.absolutePath)
        .apply()

    shutdownEmulator()

    // Vänta tills isEmulatorRunning är falsk (max 1 sek)
    var waitCount = 0
    while (isEmulatorRunning && waitCount < 10) {
        Thread.sleep(100)
        waitCount++
    }

    Log.d(TAG, "activateRomAndRestart: isEmulatorRunning = $isEmulatorRunning")

    initLayout()         // ← Detta ersätter loadThemeLayout()
    startIfRomValid()
}


// --- Import a TI variable file into the emulated calculator over the link port ---
internal val programPickerLauncher =
    registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) {
            Log.w(TAG, "programPickerLauncher: no file selected")
            return@registerForActivityResult
        }
        importProgramFromUri(uri)
    }

// TI-83+/84+ variable-file container extensions accepted for import. This is
// only a light pre-filter for a nicer error message - the real validation is
// the file's magic + variable-entry structure, checked natively in
// parse_ti_program_file() regardless of what the name says. See TiVarTypes.
private val SUPPORTED_PROGRAM_EXTENSIONS = com.retrocalc.app.util.TiVarTypes.IMPORT_EXTENSIONS

private fun importProgramFromUri(uri: Uri) {
    // Resolve the transfer policy ONCE, from the single source of truth, and
    // re-assert it into native right here - at the point of use. startIfRomValid()
    // is the only other place that calls setProgramTransferAllowed(), and it does
    // so only when startEmulatorWithModel() returns true; an Activity recreation
    // / return-to-app where the native emulator is still alive skips that path,
    // which used to leave g_programTransferAllowed=false and every sendProgram()
    // returning rc=9 for the rest of the process. Re-arming here closes that gap
    // without touching the transport. (RetroCalcTransfer log tag.)
    val T = "RetroCalcTransfer"
    val romPath = getSharedPreferences("tilem_prefs", MODE_PRIVATE).getString("current_rom", null)
    val model = romPath?.let { RomUtils.getEffectiveModelId(this, it) } ?: '?'
    val allowed = RomUtils.supportsProgramTransfer(romPath)
    val shaHead = RomUtils.lastCheckedRomSha256?.take(16) ?: "n/a"
    Log.i(T, "IMPORT_BEGIN t=${System.currentTimeMillis()} isEmulatorRunning=$isEmulatorRunning " +
            "emulatorIsReady=$emulatorIsReady nativeRunning=${runCatching { TilemJniBridge.isEmulatorRunning() }.getOrNull()}")
    TilemJniBridge.setProgramTransferAllowed(allowed)
    Log.i(T, "import: rom=${romPath?.let { File(it).name }} model='$model' sha256=$shaHead… " +
            "supportsProgramTransfer=$allowed -> setProgramTransferAllowed($allowed)")

    if (!allowed) {
        Toast.makeText(this, RomUtils.PROGRAM_TRANSFER_UNSUPPORTED_MESSAGE, Toast.LENGTH_LONG).show()
        Log.w(T, "import: blocked, active ROM does not support program transfer (rom=$romPath)")
        return
    }
    val name = RomUtils.getFileNameFromUri(this, uri) ?: "variable.8xp"
    val lower = name.lowercase()
    if (SUPPORTED_PROGRAM_EXTENSIONS.none { lower.endsWith(it) }) {
        Toast.makeText(this, "Please pick a TI variable file (.8xp, .8xl, .8xm, .8xv, .8xg, …)", Toast.LENGTH_LONG).show()
        Log.w(T, "import: unsupported extension: $name")
        return
    }

    Toast.makeText(this, "Importing $name…", Toast.LENGTH_SHORT).show()

    Thread {
        // Wait until the async startup/resume (startEmulatorWithModel + state
        // restore + wake, kicked off by onStart()/startIfRomValid()) has fully
        // finished before starting the transfer. The file-picker round-trip
        // makes onStart() fire at almost the same moment as this callback, and
        // load_state_with_recovery() - part of that startup - would otherwise
        // invalidate the calc generation mid-transfer and the import comes back
        // rc=10 (cancelled). This is the readiness handshake, not a fixed sleep.
        run {
            val deadline = System.currentTimeMillis() + 8000L
            var waited = false
            while (!emulatorIsReady && System.currentTimeMillis() < deadline) {
                waited = true
                Thread.sleep(50)
            }
            if (waited) Log.i(T, "import: waited for emulatorIsReady=$emulatorIsReady " +
                "(startup/state-restore in progress); proceeding")
            if (!emulatorIsReady) Log.w(T, "import: emulatorIsReady still false after 8s - proceeding anyway, native will gate")
        }

        val bytes: ByteArray? = try {
            contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (e: Exception) {
            Log.e(T, "import: read failed", e)
            null
        }
        Log.i(T, "import: file=$name bytes=${bytes?.size ?: -1} emulatorRunning=${TilemJniBridge.isEmulatorRunning()} emulatorIsReady=$emulatorIsReady")

        val rc = if (bytes == null || bytes.isEmpty()) {
            2
        } else {
            try {
                Log.i(T, "import: calling native sendProgram(${bytes.size} bytes)")
                TilemJniBridge.sendProgram(bytes)
            } catch (t: Throwable) {
                Log.e(T, "import: sendProgram threw", t)
                5
            }
        }
        Log.i(T, "import: native sendProgram -> rc=$rc")

        val msg = when (rc) {
            0 -> "Sent \"$name\" to the calculator"
            1 -> "Emulator not running"
            2 -> "Could not read the file"
            3 -> "Not a valid TI variable file"
            4 -> "That file contains no transferable TI variable"
            5 -> "Link transfer failed — is the calculator on the home screen?"
            6 -> "The calculator rejected the variable"
            9 -> RomUtils.PROGRAM_TRANSFER_UNSUPPORTED_MESSAGE
            10 -> "Transfer cancelled"
            else -> "Import failed ($rc)"
        }
        Log.i(T, "import: $name -> rc=$rc userMessage=\"$msg\"")
        runOnUiThread {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }.start()
}

// --- Export a variable from the emulated calculator to a TI file on Android ---
//   nameHex  = 16 hex chars of the raw VAR-header name8 (what goes on the wire)
//   display  = readable name for the picker / filename (never sent to the calc)
private data class ExportTarget(
    val nameHex: String, val display: String, val type: Int, val archived: Boolean,
)
private var pendingExport: ExportTarget? = null

private fun hexToBytes(hex: String): ByteArray {
    val n = hex.length / 2
    return ByteArray(n) { ((hex[it * 2].digitToInt(16) shl 4) or hex[it * 2 + 1].digitToInt(16)).toByte() }
}

private fun linkErrMsg(code: Int, fallback: String) = when (code) {
    1 -> "Emulator not running"
    4 -> "That variable type can't be transferred"
    5 -> "Link timeout / bad packet — is the calculator on the home screen?"
    6 -> "Calculator rejected the request (variable gone?)"
    7 -> "Directory request failed"
    8 -> "Failed to build the TI file"
    9 -> RomUtils.PROGRAM_TRANSFER_UNSUPPORTED_MESSAGE
    else -> fallback
}

/** Settings → Export variable: ask the calc for its variable list, then let the user pick. */
fun startProgramExport() {
    // Same point-of-use re-arm as importProgramFromUri() - see the note there.
    val allowed = RomUtils.supportsProgramTransfer(this)
    TilemJniBridge.setProgramTransferAllowed(allowed)
    Log.i("RetroCalcTransfer", "export: supportsProgramTransfer=$allowed -> setProgramTransferAllowed($allowed)")
    if (!allowed) {
        Toast.makeText(this, RomUtils.PROGRAM_TRANSFER_UNSUPPORTED_MESSAGE, Toast.LENGTH_LONG).show()
        Log.w(TAG, "startProgramExport: blocked, active ROM does not support program transfer")
        return
    }
    Toast.makeText(this, "Reading variable list…", Toast.LENGTH_SHORT).show()
    Thread {
        val rows = try { TilemJniBridge.listPrograms() } catch (t: Throwable) {
            Log.e(TAG, "startProgramExport: listPrograms threw", t); emptyArray<String>()
        }
        val err = TilemJniBridge.linkLastError()
        Log.i(TAG, "startProgramExport: ${rows.size} rows, err=$err")
        runOnUiThread {
            if (rows.isEmpty()) {
                Toast.makeText(this, linkErrMsg(err, "No variables on the calculator"), Toast.LENGTH_LONG).show()
                return@runOnUiThread
            }
            val targets = rows.mapNotNull { row ->
                val p = row.split('\t')
                if (p.size < 4 || p[0].length != 16) return@mapNotNull null
                val type = p[1].toIntOrNull() ?: return@mapNotNull null
                val display = com.retrocalc.app.util.TiVarTypes.decodeVarName(hexToBytes(p[0]))
                ExportTarget(p[0], display, type, p[3] == "1")
            }
            val labels = targets.map { t ->
                buildString {
                    append(com.retrocalc.app.util.TiVarTypes.label(t.type))
                    append(": ")
                    append(t.display)
                    if (t.archived) append("  (archived)")
                }
            }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Export")
                .setItems(labels) { _, i ->
                    val t = targets[i]
                    pendingExport = t
                    createProgramDocLauncher.launch(
                        "${t.display}.${com.retrocalc.app.util.TiVarTypes.ext(t.type)}")
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }.start()
}

internal val createProgramDocLauncher =
    registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        val target = pendingExport
        pendingExport = null
        if (uri == null || target == null) {
            Log.w(TAG, "createProgramDocLauncher: cancelled (uri=$uri target=$target)")
            return@registerForActivityResult
        }
        val fname = "${target.display}.${com.retrocalc.app.util.TiVarTypes.ext(target.type)}"
        Thread {
            // The SAF CreateDocument picker sent this Activity through
            // onStop() -> stopEmulator(); onStart()/startIfRomValid() is
            // bringing the emulator back on its own worker thread. Re-assert the
            // transfer policy and wait for readiness at the point of use -
            // exactly the handshake importProgramFromUri() does - otherwise
            // exportProgram() races the restart and link_session_begin() fails
            // with LINK_ERR_NOT_READY, surfacing as "Emulator not running".
            TilemJniBridge.setProgramTransferAllowed(RomUtils.supportsProgramTransfer(this))
            run {
                val deadline = System.currentTimeMillis() + 8000L
                while (!emulatorIsReady && System.currentTimeMillis() < deadline) Thread.sleep(50)
                Log.i("RetroCalcTransfer", "export: emulatorIsReady=$emulatorIsReady " +
                        "nativeRunning=${runCatching { TilemJniBridge.isEmulatorRunning() }.getOrNull()} - proceeding")
            }
            val bytes = try {
                TilemJniBridge.exportProgram(target.nameHex, target.type, target.archived)
            } catch (t: Throwable) {
                Log.e(TAG, "exportProgram threw", t); ByteArray(0)
            }
            val err = TilemJniBridge.linkLastError()
            if (bytes.size < 60) {
                Log.e(TAG, "exportProgram: failed err=$err size=${bytes.size}")
                runOnUiThread { Toast.makeText(this, linkErrMsg(err, "Export failed"), Toast.LENGTH_LONG).show() }
                return@Thread
            }
            val wrote = try {
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                true
            } catch (e: Exception) {
                Log.e(TAG, "exportProgram: write failed", e); false
            }
            Log.i(TAG, "exportProgram: $fname -> wrote=$wrote (${bytes.size} bytes)")
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (wrote) "Saved $fname" else "Could not write the file",
                    Toast.LENGTH_LONG
                ).show()
            }
        }.start()
    }

internal val romPickerLauncher =
    registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) {
            Log.w(TAG, "romPickerLauncher: No file selected")
            return@registerForActivityResult
        }

        val fileName = RomUtils.getFileNameFromUri(this, uri) ?: "rom_${System.currentTimeMillis()}.rom"
        val lowerName = fileName.lowercase()

        if (!lowerName.endsWith(".rom") && !lowerName.endsWith(".bin")) {
            Toast.makeText(this, "Invalid file type.", Toast.LENGTH_SHORT).show()
            Log.w(TAG, "romPickerLauncher: Invalid file extension: $fileName")
            return@registerForActivityResult
        }

        // Steg 1: Läs ROM till tillfällig plats först
        val tmpRomFile = File.createTempFile("tmp_rom", ".rom", cacheDir)
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                tmpRomFile.outputStream().use { output -> input.copyTo(output) }
            }

            // Steg 2: Auto-detektera modell (tilem_guess_rom_type - en heuristik,
            // inte alltid korrekt, se t.ex. TI83Pv1_13.rom -> misdetected TI-73).
            val detectedModel = TilemJniBridge.getRomModelId(tmpRomFile.absolutePath)
            if (detectedModel == '\u0000' || !TilemJniBridge.validateRom(tmpRomFile.absolutePath)) {
                Log.w(TAG, "romPickerLauncher: ROM validation failed (detected='$detectedModel')")
                Toast.makeText(this, "ROM file is invalid or corrupt.", Toast.LENGTH_LONG).show()
                tmpRomFile.delete()
                return@registerForActivityResult
            }

            // Steg 3: Låt användaren bekräfta eller korrigera detekterad modell,
            // sedan slutför importen med det VALDA (inte bara det gissade) ID:t.
            showModelConfirmDialog(detectedModel) { chosenModel ->
                finishRomImport(tmpRomFile, fileName, chosenModel)
            }
        } catch (e: Exception) {
            Log.e(TAG, "romPickerLauncher: Error loading ROM: ${e.message}", e)
            tmpRomFile.delete()
            Toast.makeText(this, "Error loading ROM", Toast.LENGTH_SHORT).show()
        }
    }

/** "Detected calculator: X" with [Use detected model] / [Choose model manually].
 *  Manual choice is limited to the five officially supported target models -
 *  the detected model (even one outside that list, e.g. 'n' Nspire-84+-mode)
 *  can still be accepted as-is via the first button. */
private fun showModelConfirmDialog(detectedModel: Char, onResolved: (Char) -> Unit) {
    AlertDialog.Builder(this)
        .setTitle("Detected calculator")
        .setMessage(RomUtils.modelName(detectedModel))
        .setPositiveButton("Use detected model") { _, _ -> onResolved(detectedModel) }
        .setNegativeButton("Choose model manually") { _, _ ->
            val names = RomUtils.OFFICIAL_MODELS.map { it.second }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Select calculator model")
                .setItems(names) { _, which -> onResolved(RomUtils.OFFICIAL_MODELS[which].first) }
                .setNegativeButton("Cancel", null)
                .show()
        }
        .setCancelable(false)
        .show()
}

private fun finishRomImport(tmpRomFile: File, fileName: String, modelId: Char) {
    val finalRomFile = File(filesDir, fileName)
    tmpRomFile.copyTo(finalRomFile, overwrite = true)
    tmpRomFile.delete()

    // Once chosen (auto-accepted or manually corrected), this sticks for this
    // ROM path - startIfRomValid()/activateRomAndRestart() read it back via
    // RomUtils.getEffectiveModelId() and never re-run auto-detection for it.
    RomUtils.setModelIdForRom(this, finalRomFile.absolutePath, modelId)

    Log.i(TAG, "romPickerLauncher: ROM copied: ${finalRomFile.name}, model='$modelId' (${RomUtils.modelName(modelId)})")
    activateRomAndRestart(finalRomFile)

    Toast.makeText(this, "ROM uploaded: ${finalRomFile.name} (${RomUtils.modelName(modelId)})", Toast.LENGTH_LONG).show()
}

}
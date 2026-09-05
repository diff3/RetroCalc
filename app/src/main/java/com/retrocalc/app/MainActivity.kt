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
    private var isEmulatorRunning = false 
    private lateinit var prefs: SharedPreferences
    private var currentPalette = LcdPalette.TI_MONO
    private var allowLcdRendering = false 
    private var emulatorIsReady = false

    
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

    // setTheme(R.style.ClassicTheme)
    super.onCreate(savedInstanceState)

    SettingsHelper.init(this)
    instance = this

    TilemJniBridge.stopEmulator()
    initLayout()

    Log.d(TAG, "onCreate: Completed setup")
}


override fun onStart() {
    val currentPalette = SettingsHelper.getCurrentPalette(this)
    keepAwakeHandler.post(keepAwakeRunnable)
    startAutosaveLoop()

    super.onStart()
    Log.d(TAG, "onStart: Invoked")

    if (isEmulatorRunning) {
        Log.i(TAG, "onStart: Emulator already running")
        return
    }

    val prefs = getSharedPreferences("tilem_prefs", MODE_PRIVATE)
    val romPath = prefs.getString("current_rom", null) ?: run {
        Log.w(TAG, "onStart No ROM path in prefs")
        runOnUiThread {
           LcdUtils.drawTextOnLcd(
            context = this,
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

        TilemJniBridge.stopEmulator()
        isEmulatorRunning = false
        super.onStop()
    }

private fun initLayout() {
    setContentView(R.layout.activity_main)

    lcdView = findViewById(R.id.lcdView)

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
    }

    KeypadBinder.resetDefaultButtonTexts(this)

    Log.d(TAG, "initLayout: Done")
}


fun startIfRomValid() {
    synchronized(emulatorLock) {
        if (isEmulatorRunning) return
        isEmulatorRunning = true
    }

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
        val started = TilemJniBridge.startEmulatorWithModel(romFile.absolutePath, modelId)
        if (!started) {
            Log.e(TAG, "startIfRomValid: Failed to start emulator")
            synchronized(emulatorLock) { isEmulatorRunning = false }
            return@Thread
        }

        val transferAllowed = RomUtils.supportsProgramTransfer(romFile.absolutePath)
        TilemJniBridge.setProgramTransferAllowed(transferAllowed)
        Log.i(TAG, "startIfRomValid: programTransferAllowed=$transferAllowed")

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
            RomUtils.loadEmulatorStateWithRecovery(this)
        } else false
        Log.i(TAG, "startIfRomValid: state restored=$restored")

        // Tryck på ON-knapp efter state
        Thread.sleep(100)
        TilemJniBridge.pressKey(TilemKeycodes.TILEM_KEY_ON)
        Log.d(TAG, "startIfRomValid: ON key pressed")

        emulatorIsReady = true
        Log.i(TAG, "startIfRomValid: Emulator fully ready")
    }.start()

    
}


 

 
    
fun shutdownEmulator() {
    synchronized(emulatorLock) {
        if (!isEmulatorRunning) return

        Log.d(TAG, "shutdownEmulator: Stopping emulator")
        TilemJniBridge.stopEmulator()
        isEmulatorRunning = false
    }
}

fun activateRomAndRestart(romFile: File) {
    Log.i(TAG, "activateRomAndRestart: ROM=${romFile.name}")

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


// --- Import a .8xp program into the emulated calculator over the link port ---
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
// parse_ti_program_file() regardless of what the name says.
private val SUPPORTED_PROGRAM_EXTENSIONS = listOf(".8xp", ".83p", ".8xg", ".83g")

private fun importProgramFromUri(uri: Uri) {
    if (!RomUtils.supportsProgramTransfer(this)) {
        Toast.makeText(this, RomUtils.PROGRAM_TRANSFER_UNSUPPORTED_MESSAGE, Toast.LENGTH_LONG).show()
        Log.w(TAG, "importProgram: blocked, active ROM does not support program transfer")
        return
    }
    val name = RomUtils.getFileNameFromUri(this, uri) ?: "program.8xp"
    val lower = name.lowercase()
    if (SUPPORTED_PROGRAM_EXTENSIONS.none { lower.endsWith(it) }) {
        Toast.makeText(this, "Please pick a TI program file (.8xp, .83p, .8xg, .83g)", Toast.LENGTH_LONG).show()
        Log.w(TAG, "importProgram: unsupported extension: $name")
        return
    }

    Toast.makeText(this, "Importing $name…", Toast.LENGTH_SHORT).show()

    Thread {
        val bytes: ByteArray? = try {
            contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (e: Exception) {
            Log.e(TAG, "importProgram: read failed", e)
            null
        }

        val rc = if (bytes == null || bytes.isEmpty()) {
            2
        } else {
            try {
                TilemJniBridge.sendProgram(bytes)
            } catch (t: Throwable) {
                Log.e(TAG, "importProgram: sendProgram threw", t)
                5
            }
        }

        val msg = when (rc) {
            0 -> "Sent \"$name\" — open PRGM on the calculator"
            1 -> "Emulator not running"
            2 -> "Could not read the file"
            3 -> "Not a valid TI program file"
            4 -> "That file contains no TI program variable"
            5 -> "Link transfer failed — is the calculator on the home screen?"
            6 -> "The calculator rejected the program"
            9 -> RomUtils.PROGRAM_TRANSFER_UNSUPPORTED_MESSAGE
            else -> "Import failed ($rc)"
        }
        Log.i(TAG, "importProgram: $name -> rc=$rc ($msg)")
        runOnUiThread {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
    }.start()
}

// --- Export a program from the emulated calculator to a .8xp on Android ------
private data class ExportTarget(val name: String, val type: Int, val archived: Boolean)
private var pendingExport: ExportTarget? = null

private fun linkErrMsg(code: Int, fallback: String) = when (code) {
    1 -> "Emulator not running"
    5 -> "Link timeout / bad packet — is the calculator on the home screen?"
    6 -> "Calculator rejected the request (program gone?)"
    7 -> "Directory request failed"
    8 -> "Failed to build the .8xp file"
    9 -> RomUtils.PROGRAM_TRANSFER_UNSUPPORTED_MESSAGE
    else -> fallback
}

/** Settings → Export program: ask the calc for its program list, then let the user pick. */
fun startProgramExport() {
    if (!RomUtils.supportsProgramTransfer(this)) {
        Toast.makeText(this, RomUtils.PROGRAM_TRANSFER_UNSUPPORTED_MESSAGE, Toast.LENGTH_LONG).show()
        Log.w(TAG, "startProgramExport: blocked, active ROM does not support program transfer")
        return
    }
    Toast.makeText(this, "Reading program list…", Toast.LENGTH_SHORT).show()
    Thread {
        val rows = try { TilemJniBridge.listPrograms() } catch (t: Throwable) {
            Log.e(TAG, "startProgramExport: listPrograms threw", t); emptyArray<String>()
        }
        val err = TilemJniBridge.linkLastError()
        Log.i(TAG, "startProgramExport: ${rows.size} rows, err=$err")
        runOnUiThread {
            if (rows.isEmpty()) {
                Toast.makeText(this, linkErrMsg(err, "No programs on the calculator"), Toast.LENGTH_LONG).show()
                return@runOnUiThread
            }
            val targets = rows.mapNotNull { row ->
                val p = row.split('\t')
                if (p.size >= 4) ExportTarget(p[0], p[1].toIntOrNull() ?: 5, p[3] == "1") else null
            }
            val labels = targets.map { t ->
                buildString {
                    append(t.name)
                    if (t.type == 6) append("  (protected)")
                    if (t.archived) append("  (archived)")
                }
            }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Export program")
                .setItems(labels) { _, i ->
                    pendingExport = targets[i]
                    createProgramDocLauncher.launch("${targets[i].name}.8xp")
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
        Thread {
            val bytes = try {
                TilemJniBridge.exportProgram(target.name, target.type, target.archived)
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
            Log.i(TAG, "exportProgram: ${target.name}.8xp -> wrote=$wrote (${bytes.size} bytes)")
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (wrote) "Saved ${target.name}.8xp" else "Could not write the file",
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

            // Steg 2: Kolla modell-ID
            val modelId = TilemJniBridge.getRomModelId(tmpRomFile.absolutePath)
            val supportedModels = listOf('p', 's', '4', 'z', 'n')
            if (modelId !in supportedModels) {
                Log.w(TAG, "romPickerLauncher: Unsupported model ID: $modelId")
                Toast.makeText(this, "Only TI-83 and TI-84 models are supported.", Toast.LENGTH_LONG).show()
                tmpRomFile.delete()
                return@registerForActivityResult
            }

            // Steg 3: Validera ROM-formatet
            if (!TilemJniBridge.validateRom(tmpRomFile.absolutePath)) {
                Log.w(TAG, "romPickerLauncher: ROM validation failed")
                Toast.makeText(this, "ROM file is invalid or corrupt.", Toast.LENGTH_LONG).show()
                tmpRomFile.delete()
                return@registerForActivityResult
            }

            // Steg 4: Spara till riktig plats i appens storage
            val finalRomFile = File(filesDir, fileName)
            tmpRomFile.copyTo(finalRomFile, overwrite = true)
            tmpRomFile.delete()

            // Spara modell-ID
            getSharedPreferences("tilem_prefs", MODE_PRIVATE)
                .edit()
                .putString("rom_model_${finalRomFile.absolutePath}", modelId.toString())
                .apply()

            Log.i(TAG, "romPickerLauncher: ROM copied: ${finalRomFile.name}, model=$modelId")
            activateRomAndRestart(finalRomFile)

            Toast.makeText(this, "ROM uploaded: ${finalRomFile.name}", Toast.LENGTH_SHORT).show()

        } catch (e: Exception) {
            Log.e(TAG, "romPickerLauncher: Error loading ROM: ${e.message}", e)
            tmpRomFile.delete()
            Toast.makeText(this, "Error loading ROM", Toast.LENGTH_SHORT).show()
        }
    }

}
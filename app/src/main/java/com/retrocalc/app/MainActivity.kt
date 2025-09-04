package com.retrocalc.app

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.widget.Button
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.PreferenceManager
import com.retrocalc.app.jni.TilemJniBridge
import com.retrocalc.app.util.LcdPalette
import com.retrocalc.app.util.LcdUtils
import com.retrocalc.app.util.RomUtils
import java.io.File
import com.retrocalc.app.util.parse83p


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


    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == PREFS_KEY_PALETTE) {
            val idx = prefs.getInt(PREFS_KEY_PALETTE, LcdPalette.TI_MONO.ordinal)
            currentPalette = LcdPalette.fromOrdinal(idx)

            Log.d(TAG, "prefListener: Palette changed to ${currentPalette.name}")
            // LcdUtils.drawTextOnLcd(this, lcdView, "Loading Rom", 18f, Color.CYAN)
            Handler(Looper.getMainLooper()).postDelayed({}, 400)
        }
    }

    // external fun validateRom(romPath: String): Boolean
    // external fun pressKey(keyCode: Int)
    // external fun pressOnly(keyCode: Int)
    // external fun releaseOnly(keyCode: Int)
    // external fun getRomModelId(romPath: String): Char
    // external fun saveState(path: String): Boolean
    // external fun loadState(path: String): Boolean
    // external fun importVar(path: String): Boolean
    external fun sendProgramToCalc(path: String): Boolean

   override fun onCreate(savedInstanceState: Bundle?) {
    Log.d(TAG, "onCreate: Starting MainActivity")
    // RomUtils.copyAssetsToInternal(this)
    setTheme(ThemeManager.getStyleForTheme(this))
    super.onCreate(savedInstanceState)
    SettingsHelper.init(this)
    instance = this
    loadThemeLayout()

    // Visa en tydlig placeholder
    // LcdUtils.drawTextOnLcd(this, lcdView, "Loading...", 18f, Color.CYAN)
    LcdUtils.drawDummyLcd(lcdView, currentPalette.off)

    allowLcdRendering = false
    frameCounter = 0

LcdUtils.lcdFrameReceiver = { data ->
    frameCounter++

    if (!allowLcdRendering) {
        // Log.d(TAG, "lcdFrameReceiver Ignored frame (not ready)")
    } else if (frameCounter <= 40) {
        // Log.d(TAG, "lcdFrameReceiver Warm-up frame #$frameCounter")
        LcdUtils.renderLcdFrame(this, lcdView, data, currentPalette.on, currentPalette.off)
    } else {
        // Log.d(TAG, "lcdFrameReceiver Rendering frame #$frameCounter")
        LcdUtils.renderLcdFrame(this, lcdView, data, currentPalette.on, currentPalette.off)
    }
}




    KeypadBinder.resetDefaultButtonTexts(this)
    Log.d(TAG, "onCreate: Completed setup")
}

override fun onStart() {
    val currentPalette = SettingsHelper.getCurrentPalette(this)
    keepAwakeHandler.post(keepAwakeRunnable)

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

    if (SettingsHelper.autoSaveState) {
        RomUtils.saveEmulatorState(this)
        Log.d(TAG, "trySaveStateIfReady: State saved")
    }
}


    override fun onStop() {
        Log.d(TAG, "onStop: Saving state and stopping emulator")
        if (SettingsHelper.autoSaveState) {
            trySaveStateIfReady()
        }
        keepAwakeHandler.removeCallbacks(keepAwakeRunnable)
        TilemJniBridge.stopEmulator()
        isEmulatorRunning = false
        super.onStop()
    }

    private fun loadThemeLayout() {
        Log.d(TAG, "loadThemeLayout: Applying layout and theme")
        TilemJniBridge.stopEmulator()

        val currentTheme = ThemeManager.getCurrentTheme(this)
        Log.d(TAG, "loadThemeLayout: Theme=$currentTheme")

        setContentView(
            if (currentTheme == "simple") R.layout.simple_theme else R.layout.activity_main
        )

        lcdView = findViewById(R.id.lcdView)
        findViewById<Button>(R.id.btnSettings)?.setOnClickListener {
            Log.d(TAG, "loadThemeLayout btnSettings: clicked → showing settings dialog")
            SettingsDialog().show(supportFragmentManager, "settings")
        }

        KeypadBinder.setup(this) { code ->
            Log.d(TAG, "loadThemeLayout KeypadBinder: pressed key $code")
                TilemJniBridge.sendKey(code)
        }

        TilemJniBridge.nativeSetCallback()

        prefs = PreferenceManager.getDefaultSharedPreferences(this)
        currentPalette = LcdPalette.fromOrdinal(
            prefs.getInt(PREFS_KEY_PALETTE, LcdPalette.TI_MONO.ordinal)
        )
        prefs.registerOnSharedPreferenceChangeListener(prefListener)

        lcdView.postDelayed({
            Log.d(TAG, "loadThemeLayout: Showing ready message")
           // LcdUtils.drawTextOnLcd(this, lcdView, "TI-83 Ready", 18f, Color.CYAN)
        }, 500)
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
        val started = TilemJniBridge.startEmulator(romFile.absolutePath)
        if (!started) {
            Log.e(TAG, "startIfRomValid: Failed to start emulator")
            synchronized(emulatorLock) { isEmulatorRunning = false }
            return@Thread
        }

        Thread.sleep(200)

        // Start rendering direkt
        runOnUiThread {
            allowLcdRendering = true
            frameCounter = 0
            Log.d(TAG, "startIfRomValid: LCD rendering enabled")
        }

        val loaded = if (SettingsHelper.autoSaveState) {
            RomUtils.loadEmulatorState(this)
        } else false

        // Tryck på ON-knapp efter state
        Thread.sleep(100)
        TilemJniBridge.pressKey(TilemKeycodes.TILEM_KEY_ON)
        Log.d(TAG, "startIfRomValid: ON key pressed")

        emulatorIsReady = true
        Log.i(TAG, "startIfRomValid: Emulator fully ready")
    }.start()
}


    fun launchRomPicker() {
        Log.d(TAG, "launchRomPicker: Opening ROM file picker")
        romPickerLauncher.launch(arrayOf("*/*"))
    }

    fun launchProgramPicker() {
        Log.d(TAG, "launchProgramPicker: Opening program/var picker")
        programPickerLauncher.launch(arrayOf("*/*"))
    }

    fun applyTheme(themeName: String) {
        Log.d(TAG, "applyTheme: Applying theme: $themeName")
        ThemeManager.setCurrentTheme(this, themeName)
        recreate()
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
        .putString("current_rom", romFile.absolutePath).apply()

    shutdownEmulator()

    // Vänta tills isEmulatorRunning är falsk (max 1 sek)
    var waitCount = 0
    while (isEmulatorRunning && waitCount < 10) {
        Thread.sleep(100)
        waitCount++
    }

    Log.d(TAG, "activateRomAndRestart: isEmulatorRunning = $isEmulatorRunning")

    loadThemeLayout()
    startIfRomValid()
}


private val romPickerLauncher = 
    registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) {
            Log.w(TAG, "romPickerLauncher: No file selected")
            return@registerForActivityResult
        }

        val fileName = RomUtils.getFileNameFromUri(this, uri) ?: "rom_${System.currentTimeMillis()}.rom"
        val lowerName = fileName.lowercase()
        if (!lowerName.endsWith(".rom") && !lowerName.endsWith(".bin")) {
            Toast.makeText(this, "Invalid file type.", Toast.LENGTH_SHORT).show()
            Log.w(TAG, "romPickerLauncher: Invalid file: $fileName")
            return@registerForActivityResult
        }

        val romFile = File(filesDir, fileName)
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                romFile.outputStream().use { output -> input.copyTo(output) }
            }

            // 🔹 Spara modell-ID så vi får rätt layout och state-namn
            val modelId = TilemJniBridge.getRomModelId(romFile.absolutePath)
            getSharedPreferences("tilem_prefs", MODE_PRIVATE)
                .edit()
                .putString("rom_model_${romFile.absolutePath}", modelId.toString())
                .apply()

            Log.i(TAG, "romPickerLauncher ROM copied: ${romFile.name}")
            activateRomAndRestart(romFile)

            Toast.makeText(this, "ROM uploaded: ${romFile.name}", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Log.e(TAG, "romPickerLauncher Error loading ROM: ${e.message}", e)
            Toast.makeText(this, "Error loading ROM", Toast.LENGTH_SHORT).show()
        }
    }

private fun waitForVatReadyAndFinalize(fileName: String, retries: Int = 20) {
    if (TilemJniBridge.isVatReady()) {
        val ok = TilemJniBridge.finalizeProgramImport()
        Toast.makeText(
            this,
            if (ok) "Program imported: $fileName" else "Import failed (VAT entry)",
            Toast.LENGTH_LONG
        ).show()
    } else if (retries > 0) {
        Handler(Looper.getMainLooper()).postDelayed({
            Log.d(TAG, "waitForVatReadyAndFinalize: Retrying VAT check, ${retries - 1} left")
            waitForVatReadyAndFinalize(fileName, retries - 1)
        }, 500)
    } else {
        Toast.makeText(this, "Import failed (vatPtr never initialized)", Toast.LENGTH_LONG).show()
    }
}

private val programPickerLauncher =
    registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult

        val fileName = RomUtils.getFileNameFromUri(this, uri)
            ?: "prog_${System.currentTimeMillis()}.8xp"
        val dst = File(filesDir, fileName)

        try {
            contentResolver.openInputStream(uri)?.use { input ->
                dst.outputStream().use { output -> input.copyTo(output) }
            }
            Log.i(TAG, "programPickerLauncher: Program copied: ${dst.name}")
        } catch (e: Exception) {
            Log.e(TAG, "programPickerLauncher: Copy failed: ${e.message}", e)
            Toast.makeText(this, "Import failed (copy error)", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }

        if (!RomUtils.isLikelyTiVar(dst)) {
            Log.w(TAG, "programPickerLauncher: Invalid TI var: ${dst.name}")
            dst.delete()
            Toast.makeText(this, "Not a TI program/var file", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }

        val timeoutMs = 2000
        val startTime = System.currentTimeMillis()

        while (!TilemJniBridge.isEmulatorRunning()) {
            if (System.currentTimeMillis() - startTime > timeoutMs) {
                Toast.makeText(this, "Emulator not ready. Try again.", Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            Thread.sleep(50)
        }

        Log.d(TAG, "programPickerLauncher: Sending file to emulator: ${dst.absolutePath}")
        val ok = TilemJniBridge.sendFileToEmulator(dst.absolutePath)
        Log.d(TAG, "sendFileToEmulator returned: $ok")

        if (!ok) {
            Toast.makeText(this, "Import failed (send error)", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }

        Toast.makeText(this, "Program sent: ${dst.name}", Toast.LENGTH_LONG).show()
        Log.d(TAG, "Program sent successfully: ${dst.name}")
    }


private val programPickerLauncher_old =
    registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult

            

        val fileName = RomUtils.getFileNameFromUri(this, uri)
            ?: "prog_${System.currentTimeMillis()}.8xp"
        val dst = File(filesDir, fileName)

        try {
            contentResolver.openInputStream(uri)?.use { input ->
                dst.outputStream().use { output -> input.copyTo(output) }
            }
            Log.i(TAG, "programPickerLauncher: Program copied: ${dst.name}")
        } catch (e: Exception) {
            Log.e(TAG, "programPickerLauncher: Copy failed: ${e.message}", e)
            Toast.makeText(this, "Import failed (copy error)", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }

        if (!RomUtils.isLikelyTiVar(dst)) {
            Log.w(TAG, "programPickerLauncher: Invalid TI var: ${dst.name}")
            dst.delete()
            Toast.makeText(this, "Not a TI program/var file", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }

        // if (!TilemJniBridge.isVatReady()) {
        //      Toast.makeText(this, "Emulator not ready. Start a ROM first.", Toast.LENGTH_LONG).show()
        //      return@registerForActivityResult
        // }

        val program = parse83p(dst)
        if (program == null) {
            Toast.makeText(this, "Parsing failed (not valid 83P file)", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }

        val timeoutMs = 2000
        val startTime = System.currentTimeMillis()
        
        while (!TilemJniBridge.isEmulatorRunning()) {
            if (System.currentTimeMillis() - startTime > timeoutMs) {
                Toast.makeText(this, "Emulator not ready. Try again.", Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            Thread.sleep(50)
        }

        Log.d(TAG, "programPickerLauncher: Parsed program: ${program.name}, size=${program.data.size} bytes")

        Log.d(TAG, "programPickerLauncher: Calling importProgramData with: ${dst.absolutePath}")
        val ok = TilemJniBridge.importProgramData(dst.absolutePath)
        Log.d(TAG, "programPickerLauncher: importProgramData returned: $ok")
        
        if (!ok) {
            Toast.makeText(this, "Import failed (native write error)", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }

        Log.d(TAG, "programPickerLauncher: Program imported: ${program.name}")
        Toast.makeText(this, "Program imported: ${program.name}", Toast.LENGTH_LONG).show()

        val finalized = TilemJniBridge.finalizeProgramImport()
        Log.d(TAG, "finalizeProgramImport: $finalized")

        if (!finalized) {
           Toast.makeText(this, "Import failed (VAT error)", Toast.LENGTH_LONG).show()
            return@registerForActivityResult
        }
    }
}
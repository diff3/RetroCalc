/* package com.retrocalc.app

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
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
import java.util.concurrent.atomic.AtomicBoolean

const val PREFS_KEY_PALETTE = "lcd_palette"

class MainActivity : AppCompatActivity() {

    companion object {
        init {
            System.loadLibrary("retrocalc")
        }
        var instance: MainActivity? = null
    }

    private val TAG = "RetroCalc MainActivity"
    private val emulatorLock = Any()
    private var isEmulatorRunningAtomic = AtomicBoolean(false)

    private lateinit var lcdView: ImageView
    private lateinit var prefs: SharedPreferences
    private var currentPalette = LcdPalette.TI_MONO
    private var allowLcdRendering = false
    private var emulatorIsReady = false
    private var frameCounter = 0

    private var emulatorThread: Thread? = null

    private val keepAwakeHandler = Handler(Looper.getMainLooper())
    private val keepAwakeRunnable = object : Runnable {
        override fun run() {
            TilemJniBridge.keepCalculatorAwake()
            keepAwakeHandler.postDelayed(this, 30000)
        }
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == PREFS_KEY_PALETTE) {
            val idx = prefs.getInt(PREFS_KEY_PALETTE, LcdPalette.TI_MONO.ordinal)
            currentPalette = LcdPalette.fromOrdinal(idx)
            Handler(Looper.getMainLooper()).postDelayed({}, 400)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Log.d(TAG, "onCreate: Starting MainActivity")
        super.onCreate(savedInstanceState)
        SettingsHelper.init(this)
        instance = this
        TilemJniBridge.stopEmulator()
        initLayout()
        Log.d(TAG, "onCreate: Completed setup")
    }

    override fun onStart() {
        super.onStart()
        keepAwakeHandler.post(keepAwakeRunnable)
        Log.d(TAG, "onStart: Invoked")

        if (isEmulatorRunningAtomic.get()) {
            Log.i(TAG, "onStart: Emulator already running")
            return
        }

        val prefs = getSharedPreferences("tilem_prefs", MODE_PRIVATE)
        val romPath = prefs.getString("current_rom", null) ?: run {
            Log.w(TAG, "onStart: No ROM path")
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
            Log.e(TAG, "onStart: ROM invalid or missing")
            return
        }

        startIfRomValid()
    }

    override fun onStop() {
        Log.d(TAG, "onStop: Saving state and stopping emulator")
        if (SettingsHelper.autoSaveState) {
            trySaveStateIfReady()
        }
        keepAwakeHandler.removeCallbacks(keepAwakeRunnable)
        shutdownEmulator()
        super.onStop()
    }

    private fun initLayout() {
        setContentView(R.layout.activity_main)

        lcdView = findViewById(R.id.lcdView)
        prefs = PreferenceManager.getDefaultSharedPreferences(this)
        currentPalette = LcdPalette.fromOrdinal(
            prefs.getInt(PREFS_KEY_PALETTE, LcdPalette.TI_MONO.ordinal)
        )
        prefs.registerOnSharedPreferenceChangeListener(prefListener)

        KeypadBinder.setup(this) { code ->
            Log.d(TAG, "Pressed key: $code")
            TilemJniBridge.sendKey(code)
        }

        TilemJniBridge.nativeSetCallback()
        LcdUtils.drawDummyLcd(lcdView, currentPalette.off)
        allowLcdRendering = false
        frameCounter = 0

        LcdUtils.lcdFrameReceiver = { data ->
            frameCounter++
            if (allowLcdRendering) {
                LcdUtils.renderLcdFrame(this, lcdView, data, currentPalette.on, currentPalette.off)
            }
        }

        KeypadBinder.resetDefaultButtonTexts(this)
        Log.d(TAG, "initLayout: Done")
    }

    fun startIfRomValid() {
        synchronized(emulatorLock) {
            if (isEmulatorRunningAtomic.get()) return
            isEmulatorRunningAtomic.set(true)
        }

        val prefs = getSharedPreferences("tilem_prefs", MODE_PRIVATE)
        val romPath = prefs.getString("current_rom", null) ?: run {
            Log.w(TAG, "startIfRomValid: No ROM path")
            isEmulatorRunningAtomic.set(false)
            return
        }

        val romFile = File(romPath)
        if (!romFile.exists() || !TilemJniBridge.validateRom(romFile.absolutePath)) {
            Log.e(TAG, "startIfRomValid: ROM invalid")
            isEmulatorRunningAtomic.set(false)
            return
        }

        emulatorThread = Thread {
            Log.d(TAG, "startIfRomValid: Starting emulator")
            val started = TilemJniBridge.startEmulator(romFile.absolutePath)
            if (!started) {
                Log.e(TAG, "startIfRomValid: Emulator failed to start")
                isEmulatorRunningAtomic.set(false)
                return@Thread
            }

            Thread.sleep(200)
            runOnUiThread {
                allowLcdRendering = true
                frameCounter = 0
                Log.d(TAG, "startIfRomValid: LCD rendering enabled")
            }

            val loaded = if (SettingsHelper.autoSaveState) {
                RomUtils.loadEmulatorState(this)
            } else false

            Thread.sleep(100)
            TilemJniBridge.pressKey(TilemKeycodes.TILEM_KEY_ON)
            emulatorIsReady = true
            Log.i(TAG, "startIfRomValid: Emulator fully ready")
        }.also { it.start() }
    }

    fun trySaveStateIfReady() {
        if (!isEmulatorRunningAtomic.get() || !emulatorIsReady) {
            Log.w(TAG, "trySaveStateIfReady: Emulator not ready, skipping save")
            return
        }
        if (SettingsHelper.autoSaveState) {
            RomUtils.saveEmulatorState(this)
            Log.d(TAG, "trySaveStateIfReady: State saved")
        }
    }

    fun shutdownEmulator() {
        synchronized(emulatorLock) {
            if (!isEmulatorRunningAtomic.get()) return
            Log.d(TAG, "shutdownEmulator: Stopping emulator")
            TilemJniBridge.stopEmulator()
            emulatorThread?.join(1000)
            isEmulatorRunningAtomic.set(false)
        }
    }

    fun activateRomAndRestart(romFile: File) {
        Log.i(TAG, "activateRomAndRestart: ROM=${romFile.name}")
        getSharedPreferences("tilem_prefs", MODE_PRIVATE).edit()
            .putString("current_rom", romFile.absolutePath)
            .apply()
        shutdownEmulator()
        initLayout()
        startIfRomValid()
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

            val tmpRomFile = File.createTempFile("tmp_rom", ".rom", cacheDir)
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    tmpRomFile.outputStream().use { output -> input.copyTo(output) }
                }

                val modelId = TilemJniBridge.getRomModelId(tmpRomFile.absolutePath)
                val supportedModels = listOf('p', 's', '4', 'z', 'n')
                if (modelId !in supportedModels) {
                    Toast.makeText(this, "Only TI-83 and TI-84 models are supported.", Toast.LENGTH_LONG).show()
                    tmpRomFile.delete()
                    return@registerForActivityResult
                }

                if (!TilemJniBridge.validateRom(tmpRomFile.absolutePath)) {
                    Toast.makeText(this, "ROM file is invalid or corrupt.", Toast.LENGTH_LONG).show()
                    tmpRomFile.delete()
                    return@registerForActivityResult
                }

                val finalRomFile = File(filesDir, fileName)
                tmpRomFile.copyTo(finalRomFile, overwrite = true)
                tmpRomFile.delete()

                getSharedPreferences("tilem_prefs", MODE_PRIVATE)
                    .edit()
                    .putString("rom_model_${finalRomFile.absolutePath}", modelId.toString())
                    .apply()

                activateRomAndRestart(finalRomFile)
                Toast.makeText(this, "ROM uploaded: ${finalRomFile.name}", Toast.LENGTH_SHORT).show()

            } catch (e: Exception) {
                Log.e(TAG, "romPickerLauncher: Error loading ROM", e)
                tmpRomFile.delete()
                Toast.makeText(this, "Error loading ROM", Toast.LENGTH_SHORT).show()
            }
        }
}
*/
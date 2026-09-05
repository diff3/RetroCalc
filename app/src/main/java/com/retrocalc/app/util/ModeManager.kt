package com.retrocalc.app

import android.util.Log
import com.retrocalc.app.jni.TilemJniBridge
import com.retrocalc.app.TilemKeycodes

object ModeManager {
    private const val TAG = "RetroCalc ModeManager"

    var currentMode: CalculatorMode = CalculatorMode.Normal
        private set

    fun reset() {
        Log.d(TAG, "reset: Returning to NORMAL")
        currentMode = CalculatorMode.Normal
    }

private var lastDump: ByteArray? = null

fun dumpFlagDiff(before: ByteArray?, after: ByteArray?, baseAddress: Int = 0x89F0) {
    if (before == null || after == null) {
        Log.w("ModeManager FlagDiff", "One of the buffers is null")
        return
    }

    if (before.size != after.size) {
        Log.w("ModeManager FlagDiff", "Buffer size mismatch: ${before.size} vs ${after.size}")
        return
    }

    var changes = 0
    for (i in before.indices) {
        val b = before[i].toInt() and 0xFF
        val a = after[i].toInt() and 0xFF
        if (a != b) {
            val addr = baseAddress + i
            Log.d("ModeManager FlagDiff", "0x${addr.toString(16).uppercase()}: $b -> $a")
            changes++
        }
    }

    if (changes == 0) {
        Log.d("ModeManager FlagDiff", "No changes detected in flag region.")
    } else {
        Log.d("ModeManager FlagDiff", "$changes bytes changed.")
    }
}

fun dumpFlags(label: String = "State") {
    val raw = TilemJniBridge.getFlagRegion() ?: run {
        Log.w("ModeManager", "Flag dump failed: No data")
        return
    }

    // Format to hex with position index
    val builder = StringBuilder()
    builder.append("$label: RAM[0x89F0]\n")

    for (i in raw.indices) {
        val byte = raw[i].toInt() and 0xFF
        val address = 0x89F0 + i

        val oldByte = lastDump?.getOrNull(i)?.toInt()?.and(0xFF)
        val marker = if (oldByte != null && oldByte != byte) " ← changed" else ""

        builder.append(String.format("0x%04X: %02X%s\n", address, byte, marker))
    }

    Log.d("ModeManager", builder.toString())

    // Store for next diff
    lastDump = raw.copyOf()
}

private var lastFullRam: ByteArray? = null

fun dumpRamDiff(before: ByteArray?, after: ByteArray?, label: String = "RAM Diff") {
    if (before == null || after == null) {
        Log.w("RamDiff", "One of the buffers is null")
        return
    }

    if (before.size != after.size) {
        Log.w("RamDiff", "Buffer size mismatch: ${before.size} vs ${after.size}")
        return
    }

    val changes = mutableListOf<String>()

    for (i in before.indices) {
        val oldByte = before[i].toInt() and 0xFF
        val newByte = after[i].toInt() and 0xFF
        if (oldByte != newByte) {
            val addr = i
            changes += String.format("0x%04X: %02X → %02X", addr, oldByte, newByte)
        }
    }

    Log.d("RamDiff", "$label: ${changes.size} bytes changed.")

    for (line in changes) {
        Log.d("RamDiff", line)
    }
}


fun pollFlagByte(address: Int = 0x8445, delayMs: Long = 5, iterations: Int = 20) {
    for (i in 0 until iterations) {
        val ram = TilemJniBridge.getRamBankArea() ?: continue
        val byte = ram[address - 0x8000].toInt() and 0xFF
        val shift2nd = (byte and 0b00001000) != 0
        val shiftAlpha = (byte and 0b00010000) != 0
        val shiftALock = (byte and 0b01000000) != 0

        Log.d(
            "FlagPoll",
            "Try #${i + 1}: byte=0b${byte.toString(2).padStart(8, '0')} " +
            "2nd=${if (shift2nd) "ON" else "off"} " +
            "Alpha=${if (shiftAlpha) "ON" else "off"} " +
            "ALock=${if (shiftALock) "ON" else "off"}"
        )

        Thread.sleep(delayMs)
    }
}

private var ramSnapshot2nd: ByteArray? = null
private var ramSnapshotAlpha: ByteArray? = null

fun capture2ndRamSnapshot() {
    val ram = TilemJniBridge.getRamBankArea()
    if (ram == null) {
        Log.w("FlagTracker", "Failed to capture 2nd RAM snapshot")
        return
    }
    // ramSnapshot2nd = ram
    // dumpFlag12(ramSnapshot2nd ?: return)
    repeatFlagDump()
    Thread.sleep(30) 
    
    Log.d("FlagTracker", "Captured 2nd snapshot (${ram.size} bytes)")
}

fun captureAlphaRamSnapshot() {
    val ram = TilemJniBridge.getRamBankArea()
    if (ram == null) {
        Log.w("FlagTracker", "Failed to capture Alpha RAM snapshot")
        return
    }
     // Thread.sleep(10) 
    // ramSnapshotAlpha = ram
    // dumpFlag12(ramSnapshotAlpha ?: return)
    repeatFlagDump()
      Thread.sleep(30) 
    Log.d("FlagTracker", "Captured Alpha snapshot (${ram.size} bytes)")
}

fun compare2ndAndAlphaSnapshots(baseAddress: Int = 0x8000) {
    val second = ramSnapshot2nd
    val alpha = ramSnapshotAlpha

    if (second == null || alpha == null) {
        Log.w("FlagTracker", "Snapshots not available for comparison")
        return
    }

    if (second.size != alpha.size) {
        Log.w("FlagTracker", "Snapshot size mismatch: ${second.size} vs ${alpha.size}")
        return
    }

    var diffCount = 0
    for (i in second.indices) {
        val b = second[i].toInt() and 0xFF
        val a = alpha[i].toInt() and 0xFF
        if (b != a) {
            val addr = baseAddress + i
            Log.d("FlagTracker", "0x${addr.toString(16).uppercase()}: 2nd=$b → Alpha=$a")
            diffCount++
        }
    }

    Log.i("FlagTracker", "Compared snapshots: $diffCount differences")
}
fun dumpFlagByte_old(address: Int, ram: ByteArray) {
    val offset = address - 0x8000
    if (offset !in ram.indices) {
        Log.w("FlagByte", "Invalid offset: $address")
        return
    }

    val byte = ram[offset].toInt() and 0xFF
    Log.d("FlagByte", "Byte at 0x${address.toString(16).uppercase()} = 0b${byte.toString(2).padStart(8, '0')} (${byte})")

    for (i in 7 downTo 0) {
        val isSet = (byte shr i) and 1 == 1
        Log.d("FlagByte", "Bit $i: ${if (isSet) "1 (ON)" else "0 (off)"}")
    }
}

fun repeatFlagDump(address: Int = 0x8445, delayMs: Long = 5, iterations: Int = 5) {
    repeat(iterations) { i ->
        val ram = TilemJniBridge.getRamBankArea() ?: return
        Log.d("FlagPoll", "Iteration ${i + 1}/$iterations:")
        // dumpFlagByte(address, ram)
        val mode = Flag12Interpreter.interpret(ram)
        Log.d("FlagTracker", "-> Interpreted: $mode")
        Thread.sleep(delayMs)
    }
}
object Flag12Interpreter {
    private var lastByte: Int = 0
    private var lastMode: String = "Normal"
    private var last2ndTimestamp: Long = 0
    private var tempAlphaResume: Boolean = false

    fun interpret(ram: ByteArray): String {
        val byte = ram[0x8445 - 0x8000].toInt() and 0xFF

        val shift2nd = (byte shr 3) and 1 == 1
        val shiftAlpha = (byte shr 4) and 1 == 1
        val shiftALock = (byte shr 6) and 1 == 1

        val prev2nd = (lastByte shr 3) and 1 == 1
        val prevAlpha = (lastByte shr 4) and 1 == 1
        lastByte = byte

        // Upptäck kort 2nd-puls
        if (!prev2nd && shift2nd) {
            last2ndTimestamp = System.currentTimeMillis()
        }
        val recent2nd = (System.currentTimeMillis() - last2ndTimestamp) < 150

        // Om vi är i Alpha och trycker 2nd → markera för återgång
        if (prevAlpha && recent2nd) {
            tempAlphaResume = true
        }

        // Bygg mode baserat på tillstånd
        val mode = when {
            shiftALock && recent2nd -> "AlphaLock + 2nd"
            shiftALock -> "AlphaLock"
            shiftAlpha && !shiftALock -> "Alpha"
            recent2nd -> "2nd"
            tempAlphaResume -> {
                tempAlphaResume = false
                "Alpha" // återgå till Alpha efter 2nd-sekvens
            }
            else -> "Normal"
        }

        if (mode != lastMode) {
            android.util.Log.i("Flag12Interpreter", "Mode change: $lastMode → $mode")
            lastMode = mode
        }

        return mode
    }
}
fun dumpFlagByte(address: Int, ram: ByteArray) {
    val offset = address - 0x8000
    if (offset !in ram.indices) {
        Log.w("FlagByte", "Invalid offset: $address")
        return
    }

    val byte = ram[offset].toInt() and 0xFF
    val binary = "0b" + byte.toString(2).padStart(8, '0')
    Log.d("FlagByte", "Byte at 0x${address.toString(16).uppercase()} = $binary (${byte})")

    // Flag 12 (0x8445) bit meanings
    val bitNames = arrayOf(
        "indicRun",       // bit 0
        "indicInUse",     // bit 1
        "indicOnly",      // bit 2
        "shift2nd",       // bit 3
        "shiftAlpha",     // bit 4
        "shiftLwrAlpha",  // bit 5
        "shiftALock",     // bit 6
        "shiftKeepAlph"   // bit 7
    )

    for (i in 7 downTo 0) {
        val isSet = (byte shr i) and 1 == 1
        Log.d("FlagByte", "Bit $i (${bitNames[i]}): ${if (isSet) "1 (ON)" else "0 (off)"}")
    }

    // --- Interpret probable keypad mode ---
    val second = (byte shr 3) and 1 == 1
    val alpha = (byte shr 4) and 1 == 1
    val alphaLock = (byte shr 6) and 1 == 1

    val mode = when {
        alphaLock && second -> "AlphaLock + 2nd"
        alphaLock -> "AlphaLock"
        alpha -> "Alpha"
        second -> "2nd"
        else -> "Normal"
    }

    Log.i("FlagByte", "↳ Interpreted keypad mode: $mode")
}


fun dumpFlag12(ram: ByteArray) {
    val addr = 0x8445 - 0x8000 // = 0x445
    Log.d("Flag12", "Got RAM region size: ${ram.size}")

    if (addr < 0 || addr >= ram.size) {
        Log.w("Flag12", "Invalid offset for Flag 12")
        return
    }

    val byte = ram[addr].toInt() and 0xFF

    val flagNames = arrayOf(
        "MovingWin",     // Bit 0
        "AlphaLock",     // Bit 1
        "LowerAlpha",    // Bit 2
        "Second",        // Bit 3
        "Insert",        // Bit 4
        "Inverse",       // Bit 5
        "AlphaHold",     // Bit 6
        "KeyboardShift"  // Bit 7
    )

    Log.d("Flag12", "Flags 12 (0x8445) = %02X".format(byte))

    for (i in 0..7) {
        val isSet = (byte shr i) and 1 == 1
        Log.d("Flag12", "${flagNames[i]}: ${if (isSet) "ON" else "off"}")
    }
}
fun handleModifierPress(modifier: CalculatorMode, onUiUpdate: (() -> Unit)? = null) {
    Log.d(TAG, "handleModifierPress: incoming=$modifier, current=$currentMode")

    currentMode = when (modifier) {
        is CalculatorMode.Second -> {
            // sendKey() holds the key ~30 ms so the TI-OS keyscan registers it.
            TilemJniBridge.sendKey(TilemKeycodes.TILEM_KEY_2ND)

            when (currentMode) {
                is CalculatorMode.Second -> CalculatorMode.Normal
                is CalculatorMode.AlphaLocked -> CalculatorMode.TempSecond(CalculatorMode.AlphaLocked)
                else -> CalculatorMode.Second
            }
        }

        is CalculatorMode.Alpha -> {
            TilemJniBridge.sendKey(TilemKeycodes.TILEM_KEY_ALPHA)

            when (currentMode) {
                is CalculatorMode.Second -> CalculatorMode.AlphaLocked
                is CalculatorMode.Alpha -> CalculatorMode.Normal
                is CalculatorMode.AlphaLocked -> CalculatorMode.Normal
                else -> CalculatorMode.Alpha
            }
        }

        else -> CalculatorMode.Normal
    }

    // currentMode is the single source of truth for the visual keyboard; the
    // callback repaints labels immediately. No RAM read, no frame wait.
    onUiUpdate?.invoke()
}


fun handleNormalKeyPress(keyCode: Int, onUiUpdate: (() -> Unit)? = null) {
    Log.d(TAG, "handleNormalKeyPress: currentMode=$currentMode, key=$keyCode")

    // sendKey/pressKey hold the key ~30 ms natively so the TI-OS keyscan sees
    // it. The visual keyboard state is derived only from currentMode below.
    TilemJniBridge.pressKey(keyCode)

    currentMode = when (val mode = currentMode) {
        is CalculatorMode.Second,
        is CalculatorMode.Alpha -> CalculatorMode.Normal
        // ALPHA_LOCK + 2nd is a one-shot: this key consumes the temporary 2nd
        // (TI-OS itself applies the 2nd-shifted meaning to it, same as real
        // hardware), then the keyboard must return to ALPHA_LOCK - not Normal.
        is CalculatorMode.TempSecond -> mode.returnTo
        else -> currentMode
    }

    onUiUpdate?.invoke()
}
/*
fun handleKeyPress_old(keyCode: Int) {
    // Fetch current modifier state
    val mode = currentMode

    // Handle toggle logic for Alpha/2nd
    when (mode) {
        is CalculatorMode.Alpha -> {
            // If Alpha pressed again, exit Alpha mode
            if (keyCode == TilemKeycodes.TILEM_KEY_ALPHA) {
                currentMode = CalculatorMode.Normal
                TilemJniBridge.sendKey(TilemKeycodes.TILEM_KEY_ALPHA) // propagate press
                return
            }
        }
        is CalculatorMode.Second -> {
            if (keyCode == TilemKeycodes.TILEM_KEY_2ND) {
                currentMode = CalculatorMode.Normal
                TilemJniBridge.sendKey(TilemKeycodes.TILEM_KEY_2ND)
                return
            }
        }
    }

    // Normal key behavior
    TilemJniBridge.sendKey(keyCode)

    // Optional: log and capture RAM snapshot for analysis
    //val ram = TilemJniBridge.getRamBankArea()
   // dumpFlagByte(0x8445, ram)
} */

fun handleButtonPress(keyCode: Int, onUiUpdate: (() -> Unit)? = null) {
    Log.d(TAG, "handleButtonPress: mode=$currentMode, keyCode=$keyCode")
    TilemJniBridge.sendKey(keyCode)
    capture2ndRamSnapshot() 
     // syncWithEmulatorFlags()

    // Återställ TempSecond till föregående läge
   /*  currentMode = when (val mode = currentMode) {
        is CalculatorMode.Second, is CalculatorMode.Alpha -> CalculatorMode.Normal
        is CalculatorMode.TempSecond -> mode.returnTo  // 👈 här!
        else -> currentMode
    } */

      currentMode = when (val mode = currentMode) {
        is CalculatorMode.Second,
        is CalculatorMode.Alpha,
        is CalculatorMode.TempSecond -> CalculatorMode.Alpha
        else -> currentMode
    }

    onUiUpdate?.invoke()
      KeypadBinder.forceUiRefresh()
}



    fun isAlphaActive(): Boolean =
        currentMode is CalculatorMode.Alpha || currentMode is CalculatorMode.AlphaLocked

    fun isSecondActive(): Boolean =
        currentMode is CalculatorMode.Second

    fun getActiveModifier(): CalculatorMode? = when (currentMode) {
        is CalculatorMode.Second, is CalculatorMode.TempSecond -> CalculatorMode.Second
        is CalculatorMode.Alpha, is CalculatorMode.AlphaLocked -> CalculatorMode.Alpha
        else -> null
    }
}
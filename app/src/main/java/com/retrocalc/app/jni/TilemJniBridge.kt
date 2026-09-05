// TilemJniBridge.kt
package com.retrocalc.app.jni

object TilemJniBridge {
    init {
        System.loadLibrary("retrocalc")
    }
    /** Start emulator with ROM at path */
    external fun isEmulatorStarted(): Boolean
    external fun getRomModelId(romPath: String): Char
    external fun startEmulator(romPath: String): Boolean
    /** Same as startEmulator() but uses [modelId] directly instead of re-running
     *  tilem_guess_rom_type() - for a ROM whose model the user already resolved
     *  (accepted the detected model, or picked one manually). Pass the null char to
     *  fall back to auto-detection, same as startEmulator(). */
    external fun startEmulatorWithModel(romPath: String, modelId: Char): Boolean
    external fun validateRom(romPath: String): Boolean
    /** Boot-only ON pulse used by startIfRomValid() right after start/state-load.
     *  Unlike pressKey(), this does not count as "real user activity" for the
     *  anti-APD manual-power-off heuristic - see the native doc comment. */
    external fun wakeCalculator()
    external fun stopEmulator()
    external fun nativeSetCallback()
    /** Wall-clock pacing multiplier for run_emulator_loop(), clamped to
     *  [0.2, 2.0] (20%-200%). 1.0 ("100%") is calibrated to the app's
     *  original default pace (1.5x literal real-time), not literal 1:1 -
     *  see the native doc comment. Does not touch the Z80 clock-rate
     *  register or any model hardware semantics, and never throttles link
     *  transfer stepping. Thread-safe; takes effect on the next frame. */
    external fun setEmulationSpeed(multiplier: Float)
    /** Forced transactional save: writes <path>.tmp, verifies it, rotates the
     *  previous good file to <path>.bak, then atomically renames into place. */
    external fun saveState(path: String): Boolean
    /** Save only if the emulator state changed since the last successful save.
     *  Returns true when the on-disk state is up to date (incl. "nothing to do"). */
    external fun autosaveIfDirty(path: String): Boolean
    /** Load <path>, falling back to <path>.bak and then to a clean controlled
     *  start. Returns true only if a saved state was actually restored. */
    external fun loadState(path: String): Boolean
    /** True if the emulator received input since the last successful save. */
    external fun isStateDirty(): Boolean
    external fun isEmulatorRunning(): Boolean

    /**
     * Import a TI-83+/84+ .8xp program into the running emulator over the
     * emulated link port. Pass the raw file bytes. Blocking - call off the UI
     * thread. Returns: 0 ok, 1 emulator not started, 2 unreadable/empty,
     * 3 invalid .8xp, 4 not a program, 5 link transfer failed, 6 calc rejected.
     */
    external fun sendProgram(data: ByteArray): Int

    /** Mirrors RomUtils.supportsProgramTransfer() into native as a backstop
     *  against stale/direct calls to sendProgram/listPrograms/exportProgram
     *  that bypass the UI. Call whenever the active ROM starts or changes. */
    external fun setProgramTransferAllowed(allowed: Boolean)

    /**
     * Ask the emulated calculator (DBUS directory request) for its programs.
     * Each entry: "name\ttype\tsize\tarchived" (type 5 = program, 6 = protected;
     * archived 0/1). Empty array on failure - check [linkLastError].
     * Blocking - call off the UI thread.
     */
    external fun listPrograms(): Array<String>

    /**
     * Request program <name> from the calculator (DBUS silent request) and
     * return a complete .8xp file as bytes. Empty array on failure - check
     * [linkLastError]. Blocking - call off the UI thread.
     */
    external fun exportProgram(name: String, type: Int, archived: Boolean): ByteArray

    /** Result code of the last listPrograms()/exportProgram(): 0 ok, 1 not
     *  running, 5 link failed, 6 rejected/gone, 7 dir request failed, 8 build failed. */
    external fun linkLastError(): Int

    external fun pressKey(keyCode: Int)
    external fun pressOnly(keyCode: Int)
    external fun releaseOnly(keyCode: Int)
    external fun keepCalculatorAwake()

    external fun getFlagRegion(): ByteArray?
    external fun getFullRamRegion(): ByteArray?
    external fun getRamBankArea(): ByteArray?

    // --- LCD touch helpers (TI-84 Plus OS 2.55MP) ---
    /** [state, curRow, curCol, winLeft]. state 1 = home screen with an editable expression.
     *  Cursor-move only - "copy visible line" does not use this. */
    external fun readHomeCursor(): IntArray
    /** Move the TI-OS cursor toward (row,col) by sending LEFT/RIGHT and re-reading
     *  curCol after each. Blocking - worker thread only. Returns presses sent, -1 on failure. */
    external fun moveHomeCursor(row: Int, col: Int): Int

    /** Snapshot of the LCD exactly as rendered: one byte per pixel (0x00/0xFF),
     *  row-major, width*height (see [com.retrocalc.app.util.LcdUtils.getLcdDimensions]).
     *  Never reads TI-OS RAM and never steps the emulator - this is "copy visible
     *  line"'s only data source. Empty array if the emulator has no frame yet. */
    external fun getLcdFrame(): ByteArray

    fun sendModifiedKey(modifierKey: Int, keyCode: Int) {
      //  pressOnly(modifierKey)
      //  releaseOnly(modifierKey)
        pressOnly(keyCode)
        Thread.sleep(30)
        releaseOnly(keyCode)
         android.util.Log.d("TilemJni", "PRESS $keyCode")   
    }

    fun sendKey(keyCode: Int) {
        pressOnly(keyCode)
        Thread.sleep(30)
        releaseOnly(keyCode)
        android.util.Log.d("TilemJni", "PRESS $keyCode")   
    }

     fun pressOnlyKey(keyCode: Int) {
        pressOnly(keyCode)
       // Thread.sleep(30)
        android.util.Log.d("TilemJni", "Press only $keyCode")   
    }

     fun releaseOnlyKey(keyCode: Int) {
        releaseOnly(keyCode)
        Thread.sleep(30)
        android.util.Log.d("TilemJni", "Release only $keyCode")   
    }
}

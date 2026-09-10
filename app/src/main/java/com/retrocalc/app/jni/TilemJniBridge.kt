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
     * Import a TI-83+/84+ variable-file container (.8xp/.83p/.8xl/.8xm/.8xv/
     * .8xg/… - any allowlisted RAM variable type, see native
     * is_transferable_var_type) into the running emulator over the emulated link
     * port. Pass the raw file bytes; every allowlisted entry is sent in file
     * order via the same generic DBUS silent-variable path programs use.
     * Blocking - call off the UI thread. Returns: 0 ok, 1 emulator not started,
     * 2 unreadable/empty, 3 invalid container, 4 no transferable variable,
     * 5 link transfer failed, 6 calc rejected.
     */
    external fun sendProgram(data: ByteArray): Int

    /** Mirrors RomUtils.supportsProgramTransfer() into native as a backstop
     *  against stale/direct calls to sendProgram/listPrograms/exportProgram
     *  that bypass the UI. Call whenever the active ROM starts or changes. */
    external fun setProgramTransferAllowed(allowed: Boolean)

    /**
     * Ask the emulated calculator (DBUS directory request) for its variables.
     * Each entry: "nameHex\ttype\tsize\tarchived" where nameHex = 16 hex chars
     * of the raw 8-byte VAR-header name (so token-byte names round-trip), type =
     * any allowlisted variable type, archived 0/1. Empty array on failure -
     * check [linkLastError]. Blocking - call off the UI thread.
     */
    external fun listPrograms(): Array<String>

    /**
     * Request variable <nameHex> (16 hex chars = raw name8, from [listPrograms])
     * of the given allowlisted <type> from the calculator (DBUS silent request)
     * and return a complete **TI83F* container as bytes. Empty array on failure
     * - check [linkLastError]. Blocking - call off the UI thread.
     */
    external fun exportProgram(nameHex: String, type: Int, archived: Boolean): ByteArray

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
    /** READ-ONLY TI-OS keyboard modifier state (2nd / ALPHA / ALPHA-LOCK), from
     *  RAM 0x8A02 & 0xF8 - verified for TI84Psev2_55mp.rom / OS 2.55MP (model
     *  'n') only. One z80_rdmem under emulatorMutex; never writes RAM or steps
     *  the CPU. Returns a packed int: low byte = state ordinal
     *  (0 NORMAL, 1 SECOND, 2 ALPHA, 3 ALPHA_LOCK, 4 ALPHA_LOCK_SECOND,
     *  5 UNKNOWN), next byte = the raw (0x8A02 & 0xF8). UNKNOWN when calc is
     *  gone, model != 'n', or the masked byte is not one of the five known
     *  values. Decode with [com.retrocalc.app.util.ModifierIndicator]. */
    external fun readTiModifierState(): Int

    /** READ-ONLY TI-OS HOME editor gap-buffer state (editTop/editCursor/editTail/
     *  editBtm @ 0x96F4-FA + textInsMode @ 0x89F5 bit4), verified for
     *  TI84Psev2_55mp.rom / OS 2.55MP (model 'n') only. One emulatorMutex hold;
     *  never writes RAM or steps the CPU. Packed blob:
     *    [0] ver=1  [1] flags(b0 available, b1 homeOk, b2 empty, b3 insertMode)
     *    [2..3] u16 cursorOffset  [4..5] u16 length  [6..7] u16 tokenLen
     *    [8..] token bytes = [editTop,editCursor) ++ [editTail,editBtm)
     *  b0 clear => not the verified model -> caller uses the legacy copy path.
     *  Decode with [com.retrocalc.app.util.TiHomeEditorState] +
     *  [com.retrocalc.app.util.TiTokens] / [com.retrocalc.app.util.MathPrint]. */
    external fun readTiHomeEditorState(): ByteArray

    /** Raw TI-BASIC token bytes of the current home-screen entry line, in logical
     *  order (text before the cursor gap, then text after it). Empty array unless
     *  the built-in home screen is up with an editable expression. Read-only;
     *  never steps the emulator. Detokenise with [com.retrocalc.app.util.TiTokens]. */
    external fun readEditBuffer(): ByteArray

    /** ONE atomic snapshot for the long-press copy router: LCD frame + all
     *  home-screen edit metadata + the edit-buffer token bytes, all read under a
     *  single emulatorMutex hold so classification and detokenisation describe
     *  the same emulator instant. Packed byte array (version 3 adds hdr[22]
     *  mpFlags) - see the native readHomeSnapshot() header comment for the
     *  layout. Empty if not running. */
    external fun readHomeSnapshot(): ByteArray

    /** MathPrint linearisation material: moves the cursor to the OUTERMOST edit
     *  level (injecting RIGHT, counted), atomically captures the outer edit
     *  buffer + the node blob at editCursor, then restores the cursor (exact
     *  LEFT count) and verifies. Packed blob - see native readMathPrintOuter()
     *  header. restoreOk==0 means the caller MUST abort (LCD fallback). Blocking,
     *  injects keys - call off the UI thread; exclusive via g_linkBusy. */
    external fun readMathPrintOuter(): ByteArray

    /** numLastEntries (0x8E29): count of stored previous home-screen entries.
     *  0 if not on the built-in home editor. Cheap, non-invasive. */
    external fun getNumLastEntries(): Int

    /** Previous home-screen entry [index] (1 = most recent .. getNumLastEntries()
     *  = oldest), obtained by driving the OS's own [2nd][ENTER] recall, captured
     *  atomically inside that recall transaction, then transactionally restored
     *  (currLastEntry back to 0, empty line, numLastEntries unchanged - verified).
     *  Packed blob, little-endian: [0]ver=1 [1]restoreOk [2]histFlags(bit0 = the
     *  recalled bytes hold an EF <2A|27>..EF 2D MathPrint template) [3]captured
     *  [4..5]editLen [6..7]gapLen, then the recalled edit bytes, then (MathPrint
     *  only) the node blob read from editCursor at recall time. deliver fails
     *  (editLen=gapLen=0) if capture or the restore could not be verified ->
     *  caller uses the LCD fallback. Requires the edit line empty. Blocking +
     *  injects keypresses - call off the UI thread; exclusive with link
     *  transfers. Detokenise with [com.retrocalc.app.util.TiTokens] or, when
     *  histFlags bit0 is set, linearise with [com.retrocalc.app.util.MathPrint]. */
    external fun readHistoryEntry(index: Int): ByteArray

    /** Snapshot of the LCD exactly as rendered: one byte per pixel (0x00/0xFF),
     *  row-major, width*height (see [com.retrocalc.app.util.LcdUtils.getLcdDimensions]).
     *  Never reads TI-OS RAM and never steps the emulator - this is "copy visible
     *  line"'s only data source. Empty array if the emulator has no frame yet. */
    external fun getLcdFrame(): ByteArray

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

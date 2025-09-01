// TilemJniBridge.kt
package com.retrocalc.app.jni

object TilemJniBridge {
    init {
        System.loadLibrary("retrocalc")
    }
    /** Start emulator with ROM at path */

    external fun getRomModelId(romPath: String): Char
    external fun startEmulator(romPath: String): Boolean
    external fun validateRom(romPath: String): Boolean
    external fun stopEmulator()
    external fun nativeSetCallback()
    external fun saveState(path: String): Boolean
    external fun loadState(path: String): Boolean
    external fun importProgramData(path: String): Boolean
    external fun finalizeProgramImport(): Boolean
    external fun isVatReady(): Boolean
    external fun sendProgramToEmulator(name: String, data: ByteArray): Boolean
    external fun isEmulatorRunning(): Boolean
}

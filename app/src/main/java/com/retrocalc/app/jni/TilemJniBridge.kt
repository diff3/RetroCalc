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
    external fun pressKey(keyCode: Int)
    external fun pressOnly(keyCode: Int)
    external fun releaseOnly(keyCode: Int)
    external fun keepCalculatorAwake()
    external fun sendFileToEmulator(path: String): Boolean
    



    fun sendModifiedKey(modifierKey: Int, keyCode: Int) {
        pressOnly(modifierKey)
        releaseOnly(modifierKey)
        pressOnly(keyCode)
        releaseOnly(keyCode)
    }

    fun sendKey(keyCode: Int) {
        pressOnly(keyCode)
        Thread.sleep(20)
        releaseOnly(keyCode)
    }
}

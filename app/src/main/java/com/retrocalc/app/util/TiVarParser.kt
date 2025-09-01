package com.retrocalc.app.util
import android.util.Log
import java.io.File

data class TiProgram(
    val name: String,
    val data: ByteArray
)

fun parse83p(file: File): TiProgram? {

    val TAG = "RetroCalc TiVarParser.kt"

    val bytes = file.readBytes()

    // Kontroll: filen måste vara tillräckligt stor
    if (bytes.size < 0x46) return null

    // Kontroll: magic header
    val magic = bytes.sliceArray(0x00..0x07)
    if (!magic.contentEquals("**TI83**".toByteArray()) && !magic.contentEquals("**TI83F*".toByteArray())) {
        Log.e(TAG, "Ogiltig header")
        return null
    }

    // Programnamn: 8 bytes vid offset 0x3C
    val nameBytes = bytes.sliceArray(0x3C until 0x3C + 8)
    val name = nameBytes.takeWhile { it != 0.toByte() }
        .toByteArray().toString(Charsets.US_ASCII).trim()

    // Längd: 2 bytes vid offset 0x44 (little endian)
    val length = (bytes[0x44].toInt() and 0xFF) or ((bytes[0x45].toInt() and 0xFF) shl 8)

    // Programdata: från 0x46 till length
    val data = bytes.sliceArray(0x46 until (0x46 + length))

    return TiProgram(name, data)
}
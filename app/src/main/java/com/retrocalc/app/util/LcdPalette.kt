// src/main/java/com/example/tilem/util/LcdPalette.kt
package com.retrocalc.app.util

enum class LcdPalette(val label: String, val on: Int, val off: Int) {
    TI_MONO("TI-lik grön/grå", 0xFF2B3A2E.toInt(), 0xFFDCE5D6.toInt()),
    BLUE_GHOST("Blåton", 0xFF1F2C3A.toInt(), 0xFFD6E0EE.toInt());

    companion object {
        fun fromOrdinal(i: Int) = entries.getOrElse(i) { TI_MONO }
    }
}

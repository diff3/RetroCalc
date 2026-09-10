package com.retrocalc.app.util

/**
 * Central metadata for the TI-83+/84+ variable types RetroCalc can move over the
 * existing generic DBUS silent-variable path (see native
 * `is_transferable_var_type`). One table - type id, display label, PC file
 * extension - so MainActivity never grows a per-type `when`.
 *
 * The payload is always opaque; nothing here parses variable contents. The only
 * decoding is [decodeVarName], used purely to show a readable name in the export
 * picker - the raw name8 bytes are what actually go back on the wire.
 */
object TiVarTypes {

    data class Info(val id: Int, val label: String, val ext: String)

    /** Order = the order the export picker lists them in. */
    val ALL: List<Info> = listOf(
        Info(0x00, "Real",              "8xn"),
        Info(0x01, "List",              "8xl"),
        Info(0x02, "Matrix",            "8xm"),
        Info(0x03, "Equation",          "8xy"),
        Info(0x04, "String",            "8xs"),
        Info(0x05, "Program",           "8xp"),
        Info(0x06, "Protected Program", "8xp"),
        Info(0x07, "Picture",           "8xi"),
        Info(0x08, "GDB",               "8xd"),
        Info(0x0C, "Complex",           "8xc"),
        Info(0x15, "AppVar",            "8xv"),
        Info(0x17, "Group",             "8xg"),
    )

    private val byId: Map<Int, Info> = ALL.associateBy { it.id }

    fun isTransferable(id: Int): Boolean = byId.containsKey(id)

    fun label(id: Int): String = byId[id]?.label ?: "Type 0x%02X".format(id)

    /** Extension WITHOUT the leading dot, e.g. "8xl". Falls back to "8xv". */
    fun ext(id: Int): String = byId[id]?.ext ?: "8xv"

    /** Extensions the import file-picker pre-filter accepts (leading dot,
     *  lower-case). The existing program/group set plus every type above.
     *  Real validation is still the file magic + entry structure, native side. */
    val IMPORT_EXTENSIONS: List<String> =
        (listOf("8xp", "83p", "8xg", "83g") + ALL.map { it.ext })
            .distinct()
            .map { ".$it" }

    /**
     * Human-readable name for the export list, from the raw 8-byte VAR-header
     * name. Handles the fixed system-var token prefixes (list / matrix / string
     * / picture / GDB / Y-var); anything else is shown as trimmed printable
     * ASCII (programs, AppVars, custom list names), or hex as a last resort.
     *
     * This is DISPLAY ONLY. The bytes sent back to the calculator are always the
     * original name8 (carried as hex from `listPrograms`).
     */
    fun decodeVarName(name8: ByteArray): String {
        if (name8.isEmpty()) return ""
        val b0 = name8[0].toInt() and 0xFF
        val b1 = if (name8.size > 1) name8[1].toInt() and 0xFF else 0
        when (b0) {
            0x5D -> {                                   // list
                if (b1 in 0x00..0x05) return "L${b1 + 1}"
                if (b1 == 0x09) return "L0"
                asciiTail(name8, 1)?.let { return it }  // custom list: 0x5D + ASCII
            }
            0x5C -> if (b1 in 0x00..0x09) return "[${'A' + b1}]"   // matrix
            0xAA -> if (b1 in 0x00..0x09) return "Str${if (b1 == 9) 0 else b1 + 1}"
            0x60 -> if (b1 in 0x00..0x09) return "Pic${if (b1 == 9) 0 else b1 + 1}"
            0x61 -> if (b1 in 0x00..0x09) return "GDB${if (b1 == 9) 0 else b1 + 1}"
            0x5E -> when (b1) {                          // Y / param / polar
                in 0x10..0x18 -> return "Y${b1 - 0x0F}"
                0x19 -> return "Y0"
            }
        }
        return asciiTail(name8, 0)
            ?: name8.take(8).joinToString("") { "%02X".format(it.toInt() and 0xFF) }
    }

    /** Printable-ASCII run from [from], up to the first NUL / space, or null if
     *  it is empty or contains a non-printable byte. */
    private fun asciiTail(bytes: ByteArray, from: Int): String? {
        val sb = StringBuilder()
        for (i in from until bytes.size) {
            val c = bytes[i].toInt() and 0xFF
            if (c == 0x00 || c == 0x20) break
            if (c < 0x21 || c > 0x7E) return null
            sb.append(c.toChar())
        }
        return if (sb.isEmpty()) null else sb.toString()
    }
}

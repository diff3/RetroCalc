package com.retrocalc.app.keys

import com.retrocalc.app.TilemKeycodes as K

/**
 * Maps plain ASCII text to sequences of TilEm calculator scancodes so clipboard
 * text can be "typed" through the existing key-input path
 * ([com.retrocalc.app.jni.TilemJniBridge.pressKey]).
 *
 * Each Int in a returned sequence is one scancode that pressKey() delivers as a
 * full press + 30 ms hold + release. An `ALPHA` element is just an ordinary key
 * press; TI-OS reads it as the alpha shift for the key that follows. Nothing
 * here (or in [com.retrocalc.app.ModeManager]) tracks modifier state - the
 * emulated OS owns the real shift state, exactly as it does for a physical
 * keypad.
 *
 * The letter / punctuation sequences are taken verbatim from the bundled TilEm
 * reference `misc/tilem_src.zip:data/keybindings.ini`, groups `[common]` and
 * `[ti83]` (the latter is `INHERIT`ed by `[ti83p]` -> ti83pse / ti84p / ti84pse
 * / ti84pns, so one table covers models 'p' 's' '4' 'z' 'n'). Example rows:
 *   `A = Alpha, Math`   `space = Alpha, 0`   `quotedbl = Alpha, Add`
 *
 * Supported subset (everything else is unsupported and dropped by [plan]):
 * `A-Z`, `a-z` (typed as uppercase), `0-9`, space, `+ - * / ^`, `( )`, `.`,
 * `,`, `"`, newline -> ENTER, backspace/DEL -> DEL.
 */
object PasteKeyMap {

    /** A-Z: ALPHA followed by the physical key that carries the letter. */
    private val alphaKeyFor: Map<Char, Int> = mapOf(
        'A' to K.TILEM_KEY_MATH,   'B' to K.TILEM_KEY_MATRIX, 'C' to K.TILEM_KEY_PRGM,
        'D' to K.TILEM_KEY_RECIP,  'E' to K.TILEM_KEY_SIN,    'F' to K.TILEM_KEY_COS,
        'G' to K.TILEM_KEY_TAN,    'H' to K.TILEM_KEY_POWER,  'I' to K.TILEM_KEY_SQUARE,
        'J' to K.TILEM_KEY_COMMA,  'K' to K.TILEM_KEY_LPAREN, 'L' to K.TILEM_KEY_RPAREN,
        'M' to K.TILEM_KEY_DIV,    'N' to K.TILEM_KEY_LOG,    'O' to K.TILEM_KEY_7,
        'P' to K.TILEM_KEY_8,      'Q' to K.TILEM_KEY_9,      'R' to K.TILEM_KEY_MUL,
        'S' to K.TILEM_KEY_LN,     'T' to K.TILEM_KEY_4,      'U' to K.TILEM_KEY_5,
        'V' to K.TILEM_KEY_6,      'W' to K.TILEM_KEY_SUB,    'X' to K.TILEM_KEY_STORE,
        'Y' to K.TILEM_KEY_1,      'Z' to K.TILEM_KEY_2,
    )

    private val digitKey: Map<Char, Int> = mapOf(
        '0' to K.TILEM_KEY_0, '1' to K.TILEM_KEY_1, '2' to K.TILEM_KEY_2,
        '3' to K.TILEM_KEY_3, '4' to K.TILEM_KEY_4, '5' to K.TILEM_KEY_5,
        '6' to K.TILEM_KEY_6, '7' to K.TILEM_KEY_7, '8' to K.TILEM_KEY_8,
        '9' to K.TILEM_KEY_9,
    )

    /** Lower-case function names that have a dedicated calculator key. Typed as
     *  the real function token (one key, no ALPHA) instead of letter-by-letter
     *  through the alpha keys - the alpha keys only produce upper-case on this
     *  OS, which is why `ln(` used to land as `LN(`. Matched greedily in [plan]
     *  before the per-character path. None is a prefix of another. */
    private val functionSeq: Map<String, IntArray> = mapOf(
        "ln("  to intArrayOf(K.TILEM_KEY_LN),
        "log(" to intArrayOf(K.TILEM_KEY_LOG),
        "sin(" to intArrayOf(K.TILEM_KEY_SIN),
        "cos(" to intArrayOf(K.TILEM_KEY_COS),
        "tan(" to intArrayOf(K.TILEM_KEY_TAN),
    )

    /** Scancode sequence for one character, or null if it is not in the subset. */
    fun sequenceFor(c: Char): IntArray? {
        digitKey[c]?.let { return intArrayOf(it) }
        alphaKeyFor[c.uppercaseChar()]?.let { return intArrayOf(K.TILEM_KEY_ALPHA, it) }
        return when (c) {
            ' '            -> intArrayOf(K.TILEM_KEY_ALPHA, K.TILEM_KEY_0)   // keybindings.ini: space = Alpha, 0
            '+'            -> intArrayOf(K.TILEM_KEY_ADD)
            '-'            -> intArrayOf(K.TILEM_KEY_SUB)
            '*'            -> intArrayOf(K.TILEM_KEY_MUL)
            '/'            -> intArrayOf(K.TILEM_KEY_DIV)
            '^'            -> intArrayOf(K.TILEM_KEY_POWER)                    // keybindings.ini: asciicircum = Power
            '('            -> intArrayOf(K.TILEM_KEY_LPAREN)
            ')'            -> intArrayOf(K.TILEM_KEY_RPAREN)
            '.'            -> intArrayOf(K.TILEM_KEY_DECPNT)
            ','            -> intArrayOf(K.TILEM_KEY_COMMA)
            '"'            -> intArrayOf(K.TILEM_KEY_ALPHA, K.TILEM_KEY_ADD)  // keybindings.ini: quotedbl = Alpha, Add
            '\n', '\r'     -> intArrayOf(K.TILEM_KEY_ENTER)
            '\b', '\u007F' -> intArrayOf(K.TILEM_KEY_DEL)
            else           -> null
        }
    }

    /** Result of flattening a whole string: the concatenated scancode stream,
     *  the count of source characters that mapped, and the count dropped as
     *  unsupported. Not a data class on purpose (IntArray identity). */
    class Plan(val scancodes: IntArray, val supported: Int, val skipped: Int)

    /** Flatten [text] into one scancode stream. A CR-LF pair collapses to a
     *  single ENTER. Unsupported characters are counted in [Plan.skipped] and
     *  left out entirely. */
    fun plan(text: String): Plan {
        val out = ArrayList<Int>(text.length * 2)
        var supported = 0
        var skipped = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') { i++; continue }
            // A dedicated-key function name ("ln(", "cos(", ...) -> emit its
            // token key, not the case-losing letter-by-letter ALPHA path.
            val fn = functionSeq.entries.firstOrNull { text.startsWith(it.key, i) }
            if (fn != null) {
                for (sc in fn.value) out.add(sc)
                supported += fn.key.length
                i += fn.key.length
                continue
            }
            val seq = sequenceFor(c)
            if (seq == null) {
                skipped++
            } else {
                for (sc in seq) out.add(sc)
                supported++
            }
            i++
        }
        return Plan(out.toIntArray(), supported, skipped)
    }
}

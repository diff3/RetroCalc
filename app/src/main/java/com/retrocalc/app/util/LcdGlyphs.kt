package com.retrocalc.app.util

import android.util.Log

/**
 * Deterministic bitmap matching for "copy visible line": turns one 6x8 pixel
 * cell of the LCD framebuffer into a character. This is pixel-glyph matching,
 * NOT the TI token-byte-to-ASCII mapping used elsewhere (ti_font_to_ascii in
 * native code) - those are two unrelated concerns.
 *
 * Not OCR: each cell's exact on/off pixel pattern is packed into a 48-bit key
 * (8 rows x 6 bits) and looked up in TABLE, built empirically from the real
 * emulator's own rendered output (TilEm ships no separate font/glyph table -
 * the font lives inside the ROM's own display routine, not as source data).
 * An unmatched pattern always returns '?' and logs the pattern - it never
 * falls back to reading RAM/history/program buffers.
 */
object LcdGlyphs {
    private const val TAG = "RetroCalc LcdGlyphs"
    const val CELL_W = 6
    const val CELL_H = 8

    /** Packs one cell's 6x8 on/off pixels into a 48-bit key (row-major, MSB=leftmost pixel).
     *  (x0, y0) is the cell's top-left pixel - callers search over this for
     *  content that isn't aligned to the plain col*6/row*8 grid. */
    private fun cellPatternAt(frame: ByteArray, frameW: Int, x0: Int, y0: Int): Long {
        var pattern = 0L
        for (dy in 0 until CELL_H) {
            var rowBits = 0L
            val rowOffset = (y0 + dy) * frameW
            for (dx in 0 until CELL_W) {
                val on = (frame[rowOffset + x0 + dx].toInt() and 0xFF) != 0
                rowBits = (rowBits shl 1) or (if (on) 1L else 0L)
            }
            pattern = (pattern shl CELL_W) or rowBits
        }
        return pattern
    }

    private fun decodeCell(pattern: Long, x0: Int, y0: Int, log: Boolean): Char {
        TABLE[pattern]?.let { return it }
        if (log) Log.d(TAG, "unknown glyph pattern=0x${pattern.toString(16).padStart(12, '0')} at x=$x0 y=$y0")
        return '?'
    }

    private fun decodeAt(frame: ByteArray, frameW: Int, xPhase: Int, y0: Int, cols: Int, log: Boolean): Pair<String, Int> {
        val sb = StringBuilder()
        var score = 0
        var x = xPhase
        var n = 0
        while (x + CELL_W <= frameW && n < cols) {
            val ch = decodeCell(cellPatternAt(frame, frameW, x, y0), x, y0, log)
            if (ch != '?' && ch != ' ') score++
            sb.append(ch)
            x += CELL_W
            n++
        }
        return sb.toString() to score
    }

    /**
     * Decodes one 16-column text row of the LCD framebuffer to a raw string
     * (blanks kept as spaces, NOT trimmed - the caller trims leading/trailing
     * only).
     *
     * Two alignment quirks, both confirmed empirically against the real
     * emulator output (not guessed):
     *  - Horizontal: left-aligned text (the edit line, history) sits on the
     *    plain 6px-per-cell grid starting at x=0, but a right-justified
     *    numeric result is pixel-positioned to end flush at the right margin
     *    and is generally NOT a multiple of 6px from x=0 (e.g. "579" sits at
     *    x0=77,83,89). So this tries all 6 horizontal phases.
     *  - Vertical: text rows are NOT spaced a plain 8px apart on screen -
     *    each successive row sits ~1 extra pixel lower than row*8, i.e.
     *    row N's true top is close to N*8+N (confirmed for rows 0,1,2,4: a
     *    stack of "2+2"/4/"3+3"/6/"4+4"/8 measured at y-offsets 0,1,2,4 from
     *    the plain row*8 grid). A wide blind vertical search is dangerous
     *    here - it can "steal" a neighboring row's taller content (e.g. a
     *    2-3 char expression) over the target row's own short answer,
     *    because the neighbor scores higher. So this only searches a small
     *    +/-1px window around the row*8+row estimate, never far enough to
     *    reach another row's true content.
     *
     * Still exact bitmap matching throughout - this only solves for the
     * grid's pixel origin, never approximates or collapses a glyph.
     */
    fun decodeRow(frame: ByteArray, frameW: Int, frameH: Int, textRow: Int, cols: Int = 16): String {
        var bestText = ""
        var bestScore = -1
        var bestPhase = 0
        val estimatedY0 = textRow * CELL_H + textRow
        var bestY0 = estimatedY0.coerceIn(0, (frameH - CELL_H).coerceAtLeast(0))
        for (yOffset in -1..1) {
            val y0 = estimatedY0 + yOffset
            if (y0 < 0 || y0 + CELL_H > frameH) continue
            for (phase in 0 until CELL_W) {
                val (text, score) = decodeAt(frame, frameW, phase, y0, cols, log = false)
                if (score > bestScore) {
                    bestScore = score
                    bestText = text
                    bestPhase = phase
                    bestY0 = y0
                }
            }
        }
        // Re-decode the winning (phase, y0) once more with logging on, so an
        // actual unrecognized glyph in the chosen alignment gets its bitmap
        // logged (never silently swallowed, never a reason to fall back to RAM).
        if (bestText.contains('?')) {
            decodeAt(frame, frameW, bestPhase, bestY0, cols, log = true)
        }
        Log.d(TAG, "decodeRow: textRow=$textRow -> phase=$bestPhase y0=$bestY0 score=$bestScore text=\"$bestText\"")
        return bestText
    }

    // Captured from the real emulator's own rendered LCD frame (TI-84 Plus SE
    // OS 2.55MP, TI_MONO palette) - see cellPatternAt() above for the encoding.
    // Empty cell (all pixels off) is the common case and always maps to space.
    // Letters (A-Z) are not yet captured - unrecognized cells fall back to '?'
    // and log their bitmap (see decodeCell) rather than ever reading RAM.
    private val TABLE: Map<Long, Char> = buildMap {
        put(0x000000000000L, ' ')
        put(0x218208208700L, '1')
        put(0x722084210f80L, '2')
        put(0xf842040a2700L, '3')
        put(0x10c524f84100L, '4')
        put(0xfa0f020a2700L, '5')
        put(0x31083c8a2700L, '6')
        put(0xf82108410400L, '7')
        put(0x72289c8a2700L, '8')
        put(0x72289e084600L, '9')
        put(0x7229aaca2700L, '0')
        put(0x00823e208000L, '+')
        put(0x00003e000000L, '-')
        put(0x008a9ca88000L, '*')
        put(0x002108420000L, '/')
        put(0x000000018600L, '.')
        put(0x108410408100L, '(')
        put(0x408104108400L, ')')
    }
}

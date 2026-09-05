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

    /** One contiguous vertical run of "ink" (any lit pixel in that scanline),
     *  i.e. one visible text line's true pixel extent. [yEnd] is exclusive. */
    data class InkBand(val yStart: Int, val yEnd: Int)

    /**
     * Finds every horizontal ink band in the frame: a maximal run of
     * consecutive scanlines that each have at least one lit pixel anywhere
     * in [0, frameW). This is how we discover where TI-OS actually put each
     * text line, instead of assuming a fixed row*8 (or any other formula)
     * grid - see decodeLineNear() for why that assumption doesn't hold.
     */
    fun findInkBands(frame: ByteArray, frameW: Int, frameH: Int): List<InkBand> {
        val hasInk = BooleanArray(frameH)
        for (y in 0 until frameH) {
            val rowOffset = y * frameW
            for (x in 0 until frameW) {
                if ((frame[rowOffset + x].toInt() and 0xFF) != 0) {
                    hasInk[y] = true
                    break
                }
            }
        }
        val bands = mutableListOf<InkBand>()
        var y = 0
        while (y < frameH) {
            if (hasInk[y]) {
                val start = y
                while (y < frameH && hasInk[y]) y++
                bands.add(InkBand(start, y))
            } else {
                y++
            }
        }
        return bands
    }

    private fun nearestBand(bands: List<InkBand>, touchY: Int): InkBand? {
        if (bands.isEmpty()) return null
        bands.firstOrNull { touchY >= it.yStart && touchY < it.yEnd }?.let { return it }
        return bands.minByOrNull { band ->
            if (touchY < band.yStart) band.yStart - touchY else touchY - (band.yEnd - 1)
        }
    }

    /**
     * Decodes the visible text line nearest a long-press at LCD pixel row
     * [touchY] (0..63), returning the raw decoded string (blanks kept as
     * spaces, NOT trimmed - the caller trims leading/trailing only) and the
     * ink band it used (for logging), or null if the frame has no ink at all.
     *
     * Two alignment quirks, both confirmed empirically against the real
     * emulator output (not guessed):
     *  - Horizontal: left-aligned text (the edit line, history) sits on the
     *    plain 6px-per-cell grid starting at x=0, but a right-justified
     *    numeric result is pixel-positioned to end flush at the right margin
     *    and is generally NOT a multiple of 6px from x=0 (e.g. "579" sits at
     *    x0=77,83,89). So this tries all 6 horizontal phases.
     *  - Vertical: text rows are NOT spaced a plain 8px apart on screen, and
     *    the offset from a naive row*8 grid grows with each additional line
     *    on screen (confirmed empirically) - a fixed formula is fragile and
     *    was the root cause of some rows decoding correctly and others not,
     *    plus instability after adding a new calculation. Instead this finds
     *    the actual ink band nearest the touch point directly from the frame
     *    (see findInkBands) - a real text glyph is typically 7 of the 8 cell
     *    rows tall (one blank row, at the top for a right-flush answer, at
     *    the bottom otherwise), so the true 8px cell top is either the
     *    band's own top or one pixel above it. Both are tried; never wider,
     *    so this can't "steal" a neighboring band's content.
     *
     * Still exact bitmap matching throughout - this only solves for the
     * grid's pixel origin, never approximates or collapses a glyph.
     */
    fun decodeLineNear(frame: ByteArray, frameW: Int, frameH: Int, touchY: Int, cols: Int = 16): Pair<String, InkBand>? {
        val bands = findInkBands(frame, frameW, frameH)
        val band = nearestBand(bands, touchY) ?: return null

        var bestText = ""
        var bestScore = -1
        var bestPhase = 0
        var bestY0 = band.yStart
        for (y0 in (band.yStart - 1)..band.yStart) {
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
        Log.d(TAG, "decodeLineNear: touchY=$touchY band=[${band.yStart},${band.yEnd}) -> phase=$bestPhase y0=$bestY0 score=$bestScore text=\"$bestText\"")
        return bestText to band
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

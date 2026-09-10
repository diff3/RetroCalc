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

    /** True if [band] has a lit pixel within the first character cell (x < CELL_W),
     *  i.e. it is left-justified text - an entry line rather than a right-flush
     *  numeric result. */
    private fun bandLeftAligned(frame: ByteArray, frameW: Int, band: InkBand): Boolean {
        val maxX = if (frameW < CELL_W) frameW else CELL_W
        for (y in band.yStart until band.yEnd) {
            val row = y * frameW
            for (x in 0 until maxX) if ((frame[row + x].toInt() and 0xFF) != 0) return true
        }
        return false
    }

    /** A near-solid narrow ink rectangle: the text cursor / caret on an empty
     *  edit line, not a glyph. Excluded from band classification so it doesn't
     *  count as a history entry. (A real glyph fills far less of its bbox.) */
    private fun bandIsCaret(frame: ByteArray, frameW: Int, band: InkBand): Boolean {
        var minX = frameW
        var maxX = -1
        var lit = 0
        for (y in band.yStart until band.yEnd) {
            val row = y * frameW
            for (x in 0 until frameW) if ((frame[row + x].toInt() and 0xFF) != 0) {
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                lit++
            }
        }
        if (maxX < 0) return false
        val w = maxX - minX + 1
        val area = w * (band.yEnd - band.yStart)
        return w <= 12 && area > 0 && lit.toFloat() / area >= 0.75f
    }

    /**
     * True if [band]'s right margin carries the TI-OS horizontal-overflow
     * indicator - a solid right-pointing triangle (`▶`) flush to the edge that
     * means "this row's logical text continues past the visible width". It is a
     * UI marker, never a character.
     *
     * Detected by shape, not by an exact bitmap, so the preceding glyph can't
     * throw it off (measured identical on OS 2.55MP after `...5`, `...1`, `...0`):
     * a strictly rightward-narrowing lit-pixel column profile ending in a
     * one-pixel apex one column in from the edge -
     *   x=W-4 : >=4 lit    x=W-3 : 2..4    x=W-2 : 1..2    x=W-1 : 0
     * with real ink somewhere to the left of it (so stray pixels don't match).
     */
    fun bandHasRightArrow(frame: ByteArray, frameW: Int, band: InkBand): Boolean {
        if (frameW < 8 || band.yEnd <= band.yStart) return false
        fun colCount(x: Int): Int {
            var c = 0
            for (y in band.yStart until band.yEnd)
                if ((frame[y * frameW + x].toInt() and 0xFF) != 0) c++
            return c
        }
        val c2 = colCount(frameW - 4)
        val c3 = colCount(frameW - 3)
        val c4 = colCount(frameW - 2)
        val c5 = colCount(frameW - 1)
        if (!(c5 == 0 && c4 in 1..2 && c3 in 2..4 && c2 >= 4 && c2 > c3 && c3 >= c4)) return false
        for (y in band.yStart until band.yEnd)
            for (x in 0 until frameW - 8)
                if ((frame[y * frameW + x].toInt() and 0xFF) != 0) return true
        return false
    }

    private fun nearestBandIndex(bands: List<InkBand>, touchY: Int): Int {
        bands.indexOfFirst { touchY >= it.yStart && touchY < it.yEnd }.let { if (it >= 0) return it }
        var best = 0
        var bestDist = Int.MAX_VALUE
        bands.forEachIndexed { i, b ->
            val d = if (touchY < b.yStart) b.yStart - touchY else touchY - (b.yEnd - 1)
            if (d < bestDist) { bestDist = d; best = i }
        }
        return best
    }

    enum class LongPressKind { EDIT, HISTORY, RESULT, UNKNOWN }

    /** [kind] of the ink band under a long-press, its index in the frame's band
     *  list ([bandIndex], -1 if no ink), for HISTORY the 1-based Last Entry
     *  index ([historyIndex]; 0 otherwise), and [overflow] = the touched band
     *  carries the horizontal-overflow `▶` marker (its logical text is wider
     *  than the screen - the caller must copy the FULL logical row, not pixels). */
    data class LongPressBand(
        val kind: LongPressKind, val bandIndex: Int, val historyIndex: Int,
        val overflow: Boolean = false,
    )

    /**
     * Classify the long-press at [touchY] on the Home screen so the caller can
     * route it (EDIT -> current edit buffer, HISTORY -> Last Entry recall,
     * RESULT/UNKNOWN -> LCD pixel decoder).
     *
     * Home-screen layout, bottom-up: [current edit line] then, for each past
     * calculation, a right-justified result and a left-justified entry. So:
     *  - a right-justified band          -> RESULT
     *  - the bottom-most left-justified band, when [editLineHasText]  -> EDIT
     *  - any other left-justified band   -> HISTORY, index = its position
     *    counting left-justified bands from the bottom (skipping the edit line),
     *    which matches TI-OS currLastEntry / the [2nd][ENTER] recall order
     *  - no ink                          -> UNKNOWN
     */
    fun classifyLongPress(
        frame: ByteArray, frameW: Int, frameH: Int, touchY: Int, editLineHasText: Boolean
    ): LongPressBand {
        val bands = findInkBands(frame, frameW, frameH)
        if (bands.isEmpty()) return LongPressBand(LongPressKind.UNKNOWN, -1, 0)

        // The text caret on an EMPTY edit line: a solid narrow block, always the
        // bottom-most band. Only test the last band, and only when the edit line
        // has no text - so a lone narrow glyph elsewhere is never mistaken for it.
        val caretIdx = (bands.size - 1).takeIf {
            !editLineHasText && bandIsCaret(frame, frameW, bands[it])
        } ?: -1

        val ti = nearestBandIndex(bands, touchY)
        val ovf = bandHasRightArrow(frame, frameW, bands[ti])
        if (ti == caretIdx)
            return LongPressBand(LongPressKind.UNKNOWN, ti, 0, ovf)   // pressed the caret / empty line
        if (!bandLeftAligned(frame, frameW, bands[ti]))
            return LongPressBand(LongPressKind.RESULT, ti, 0, ovf)

        val leftIdx = bands.indices.filter {
            it != caretIdx && bandLeftAligned(frame, frameW, bands[it])
        }
        if (leftIdx.isEmpty()) return LongPressBand(LongPressKind.UNKNOWN, ti, 0, ovf)
        val bottomLeft = leftIdx.last()
        if (editLineHasText && ti == bottomLeft)
            return LongPressBand(LongPressKind.EDIT, ti, 0, ovf)

        var h = 0
        for (i in leftIdx.asReversed()) {
            if (editLineHasText && i == bottomLeft) continue     // skip the edit line
            h++
            if (i == ti) return LongPressBand(LongPressKind.HISTORY, ti, h, ovf)
        }
        return LongPressBand(LongPressKind.UNKNOWN, ti, 0, ovf)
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

        // Drop the trailing cell if it is the horizontal-overflow `▶` marker -
        // it is a UI indicator, not a character, and must never reach the text.
        val effCols = if (bandHasRightArrow(frame, frameW, band)) (cols - 1).coerceAtLeast(1) else cols

        var bestText = ""
        var bestScore = -1
        var bestPhase = 0
        var bestY0 = band.yStart
        for (y0 in (band.yStart - 1)..band.yStart) {
            if (y0 < 0 || y0 + CELL_H > frameH) continue
            for (phase in 0 until CELL_W) {
                val (text, score) = decodeAt(frame, frameW, phase, y0, effCols, log = false)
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
            decodeAt(frame, frameW, bestPhase, bestY0, effCols, log = true)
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
        put(0x00003e000000L, '-')   // minus on the left-aligned edit/history line (5px bar)
        // Minus as rendered on a right-justified numeric RESULT line: a narrower
        // 3px bar in the vertical middle. It sits at a proportional (non-6px)
        // offset before the next glyph, so at the digit-aligned phase it lands
        // in its own cell as a lone mid-height bar - captured here at both y0
        // candidates decodeLineNear tries. Without this, "-.6" / "-.988" /
        // "cos(2)" results decoded as "?.6" etc.
        put(0x000380000000L, '-')
        put(0x00000e000000L, '-')
        put(0x008a9ca88000L, '*')
        put(0x002108420000L, '/')
        put(0x000000018600L, '.')
        put(0x108410408100L, '(')
        put(0x408104108400L, ')')
    }
}

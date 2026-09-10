package com.retrocalc.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Matrix
import android.os.Build
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.widget.ImageView
import android.widget.Toast
import com.retrocalc.app.jni.TilemJniBridge
import com.retrocalc.app.keys.PasteKeyMap
import com.retrocalc.app.util.LcdGlyphs
import com.retrocalc.app.util.MathPrint
import com.retrocalc.app.util.TiHomeEditorState
import com.retrocalc.app.util.TiTokens
import java.util.concurrent.Executors

/**
 * Touch gestures directly on the emulated LCD:
 *
 *  - long press  -> copy the tapped screen row's text to the Android clipboard
 *  - double tap  -> paste the Android clipboard text as calculator key presses
 *
 * The gestures never overlap: [GestureDetector.SimpleOnGestureListener] fires
 * onLongPress OR onDoubleTap.
 *
 * Nothing here writes TI-OS RAM. Long-press copy reads (never writes) the
 * tokenised entry line from RAM when the press is on the current home-screen
 * entry, and otherwise decodes the visible pixels.
 */
class LcdTouchController(
    private val activity: Activity,
    private val lcdView: ImageView,
) {
    private val tag = "RetroCalc LcdTouch"
    // Step 0 verification only: `adb shell setprop log.tag.RetroCalcTiCopy DEBUG`
    // dumps the Last Entry / edit-buffer RAM on every home-screen long-press.
    private val diagTag = "RetroCalcTiCopy"
    private val worker = Executors.newSingleThreadExecutor()

    // The emulated LCD is always 96 x 64 for the supported models.
    private val lcdW = 96f
    private val lcdH = 64f

    private val detector = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onLongPress(e: MotionEvent) {
            val (_, py) = viewToLcdPoint(e.x, e.y) ?: return
            copyLineNear(py.toInt().coerceIn(0, lcdH.toInt() - 1))
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            pasteFromClipboard()
            return true
        }
    })

    // Longest clipboard text a single paste will type. Each character costs one
    // or two pressKey() calls (~30 ms hold each), so this also bounds how long
    // the worker is busy. A home-screen entry is far shorter in practice.
    private val maxPasteChars = 200

    // Delay after each paste pressKey() so two identical consecutive keys are
    // seen as separate presses by TI-OS. Paste-local only.
    private val PASTE_INTER_KEY_MS = 40L

    fun attach() {
        lcdView.isClickable = true
        lcdView.setOnTouchListener { _, ev -> detector.onTouchEvent(ev); true }
    }

    fun release() {
        worker.shutdownNow()
    }

    /** View (px) -> LCD pixel coords (0..95, 0..63). null if outside the LCD image. */
    private fun viewToLcdPoint(x: Float, y: Float): Pair<Float, Float>? {
        val drawable = lcdView.drawable ?: return null
        val iw = drawable.intrinsicWidth.toFloat()
        val ih = drawable.intrinsicHeight.toFloat()
        if (iw <= 0f || ih <= 0f) return null

        val inv = Matrix()
        if (!lcdView.imageMatrix.invert(inv)) return null

        val pts = floatArrayOf(x - lcdView.paddingLeft, y - lcdView.paddingTop)
        inv.mapPoints(pts)                    // -> drawable pixel coords
        var px = pts[0]
        var py = pts[1]

        // The drawable may still be the placeholder; normalise to 96x64.
        if (iw != lcdW) px = px * lcdW / iw
        if (ih != lcdH) py = py * lcdH / ih

        if (px < 0f || py < 0f || px >= lcdW || py >= lcdH) return null
        return px to py
    }

    // Long-press copy router. Band-first, three steps:
    //  1. find the ink band under the finger
    //  2. classify it (LcdGlyphs.classifyLongPress): current EDIT line /
    //     previous left-justified HISTORY entry / right-justified RESULT / UNKNOWN
    //  3. route: EDIT -> RAM edit buffer, HISTORY -> RAM Last-Entry recall,
    //     RESULT|UNKNOWN -> LCD pixel decoder (last resort).
    // A clean RAM detokenisation (no unknown tokens + balanced parens) ALWAYS
    // wins over the LCD. LCD is only for numeric results, MathPrint 2D, and rows
    // that genuinely don't decode. Never depends on touchY/8-vs-curRow.
    // Logs one INFO line per press: the chosen source + result, or the LCD
    // fallback plus the reason it was chosen.
    private fun copyLineNear(touchY: Int) {
        worker.execute {
            val (source, text) = routeCopy(touchY)
            activity.runOnUiThread {
                if (text.isEmpty()) {
                    Toast.makeText(activity, "Nothing to copy", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("RetroCalc", text))
                // Android 13+ (API 33) shows its own clipboard-copied confirmation
                // automatically on setPrimaryClip() - showing ours too would be a
                // second, redundant toast right after it. Only pre-33 needs one.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    Toast.makeText(activity, "Copied: $text", Toast.LENGTH_SHORT).show()
                }
                Log.i(tag, "copied (source=$source) near y=$touchY: \"$text\"")
            }
        }
    }

    /** Parsed [TilemJniBridge.readHomeSnapshot] blob (version 2, or 3 which adds
     *  hdr[22] mpFlags and shifts the payload one byte). */
    private class HomeSnap(private val raw: ByteArray) {
        private val ver = if (raw.size >= 22) raw[0].toInt() and 0xFF else 0
        val valid = raw.size >= 22 && ver in 2..3
        private fun u8(i: Int) = raw[i].toInt() and 0xFF
        private fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
        val homeOk = valid && u8(1) == 1
        val editTop = if (valid) u16(2) else 0
        val editCursor = if (valid) u16(4) else 0
        val editTail = if (valid) u16(6) else 0
        val editBtm = if (valid) u16(8) else 0
        val curRow = if (valid) u8(10) else 0
        val curCol = if (valid) u8(11) else 0
        val winLeft = if (valid) u8(12) else 0
        val numLastEntries = if (valid) u8(13) else 0
        val currLastEntry = if (valid) u8(14) else 0
        val cxCurApp = if (valid) u8(15) else 0
        val frameW = if (valid) u16(16) else 0
        val frameH = if (valid) u16(18) else 0
        val editLen = if (valid) u16(20) else 0
        /** bit0 = editBuf has an EF <2A|27>..EF 2D template; bit1 = cursor is
         *  nested inside a MathPrint template (EF 2D just before editTop). */
        val mpFlags = if (valid && ver >= 3 && raw.size >= 23) u8(22) else 0
        private val payloadStart = if (ver >= 3) 23 else 22
        val editBytes: ByteArray =
            if (valid && editLen in 1..(raw.size - payloadStart))
                raw.copyOfRange(payloadStart, payloadStart + editLen)
            else ByteArray(0)
        val frame: ByteArray = run {
            if (!valid) return@run ByteArray(0)
            val off = payloadStart + editLen
            val n = frameW * frameH
            if (n > 0 && off + n <= raw.size) raw.copyOfRange(off, off + n) else ByteArray(0)
        }
    }

    private fun snap(): HomeSnap = HomeSnap(
        try { TilemJniBridge.readHomeSnapshot() }
        catch (t: Throwable) { Log.e(diagTag, "readHomeSnapshot threw", t); ByteArray(0) }
    )

    /** Returns (source, text). source is RAM_EDIT | RAM_HISTORY | LCD.
     *  Everything for the decision comes from ONE atomic native snapshot (frame +
     *  edit metadata + edit bytes under a single emulatorMutex hold), so the
     *  band classification and the token decode describe the same instant. */
    private fun routeCopy(touchY: Int): Pair<String, String> {
        val s = snap()
        val w = if (s.frameW > 0) s.frameW else lcdW.toInt()
        val h = if (s.frameH > 0) s.frameH else lcdH.toInt()
        val haveFrame = s.frame.size == w * h
        val editRaw = s.editBytes
        val editHasText = s.homeOk && editRaw.isNotEmpty()

        val band = if (haveFrame)
            LcdGlyphs.classifyLongPress(s.frame, w, h, touchY, editHasText)
        else LcdGlyphs.LongPressBand(LcdGlyphs.LongPressKind.UNKNOWN, -1, 0)

        val editRes = TiTokens.decode(editRaw)

        // One INFO line per long-press: the chosen source + result, or the LCD
        // fallback with the reason it was chosen.
        fun result(source: String, text: String): Pair<String, String> {
            Log.i(diagTag, "COPY -> source=$source text=\"${text.trim()}\"")
            return source to text.trim()
        }
        fun lcdFallback(reason: String): Pair<String, String> {
            val lcd = if (haveFrame)
                LcdGlyphs.decodeLineNear(s.frame, w, h, touchY)?.first.orEmpty()
            else ""
            Log.i(diagTag, "COPY LCD-FALLBACK reason=$reason -> \"${lcd.trim()}\"")
            return "LCD" to lcd.trim()
        }
        // Overflow rows (spec): the row is wider than the LCD and the visible
        // pixels are only a prefix. We must copy the FULL logical row from RAM or
        // copy nothing at all - never the truncated pixels. nothingToCopy() ends
        // the press with "Nothing to copy" (an empty result).
        fun nothingToCopy(reason: String): Pair<String, String> {
            Log.i(diagTag, "COPY NOTHING reason=$reason")
            return "NONE" to ""
        }

        // TI-OS token-buffer copy is the primary path for an EDIT line / a
        // HISTORY entry: the WHOLE logical expression straight from TI-OS's own
        // gap buffer / [2nd][ENTER] recall, regardless of on-screen scroll or
        // overflow, no pixel decode. It returns null - and we fall through to
        // the pixel/framebuffer path below - for RESULT / UNKNOWN rows, an
        // unverified ROM, or when the tokens don't resolve cleanly.
        run {
            val tios = tryTiOsCopy(band, s, editHasText)
            if (tios != null) {
                Log.i(diagTag, "COPY source=${tios.first} text=\"${tios.second}\"")
                return tios
            }
        }

        when (band.kind) {
            LcdGlyphs.LongPressKind.EDIT -> {
                // MathPrint 2D content present (or the cursor is nested inside a
                // template): try the read-only lineariser (exponent + radical
                // only). Any failure -> LCD fallback, never a wrong RAM string.
                if (s.mpFlags != 0) {
                    val mp = tryMathPrintLinearize()
                    if (mp != null && mp.isNotBlank()) return result("RAM_EDIT", mp)
                    return if (band.overflow) nothingToCopy("EDIT-overflow-MathPrint(mpFlags=${s.mpFlags})")
                    else lcdFallback("MathPrint-linearize(mpFlags=${s.mpFlags})")
                }
                // Plain linear edit line - allowed to be half-typed ("cos(2",
                // "(2+3"), so parentheses need NOT balance here (logged, not
                // gated). Only an unresolved token sends it to the LCD.
                val ok = editRes.unknown.isEmpty() && editRes.text.isNotBlank()
                if (band.overflow) {
                    // readHomeSnapshot copies [editTop,editCursor)+[editTail,
                    // editBtm) - the WHOLE logical line regardless of the on-
                    // screen horizontal scroll. Verify its visible prefix, then
                    // copy it in full; otherwise copy nothing.
                    if (ok && visiblePrefixOk(editRes.text, s, w, h, touchY))
                        return result("RAM_EDIT_FULL", editRes.text)
                    return nothingToCopy("EDIT-overflow(ok=$ok " +
                            "prefixOk=${visiblePrefixOk(editRes.text, s, w, h, touchY)})")
                }
                if (ok) return result("RAM_EDIT", editRes.text)
                return lcdFallback("EDIT-decode-rejected(unknown=${editRes.unknown} " +
                        "parensBalanced=${parensBalanced(editRes.text)} blank=${editRes.text.isBlank()})")
            }

            LcdGlyphs.LongPressKind.HISTORY -> {
                val n = s.numLastEntries
                if (!s.homeOk || editHasText || band.historyIndex !in 1..n)
                    return if (band.overflow)
                        nothingToCopy("HISTORY-overflow-preconditions(homeOk=${s.homeOk} " +
                                "editHasText=$editHasText idx=${band.historyIndex} numLast=$n)")
                    else lcdFallback("HISTORY-preconditions(homeOk=${s.homeOk} " +
                            "editHasText=$editHasText idx=${band.historyIndex} numLast=$n)")

                val raw = try {
                    TilemJniBridge.readHistoryEntry(band.historyIndex)
                } catch (t: Throwable) {
                    Log.e(diagTag, "readHistoryEntry threw", t); ByteArray(0)
                }

                // Packed blob (see native readHistoryEntry return layout):
                //   0 ver=1  1 restoreOk  2 histFlags  3 captured
                //   4..5 editLen  6..7 gapLen  then editBytes, then gapBytes.
                if (raw.size < 8 || (raw[0].toInt() and 0xFF) != 1)
                    return if (band.overflow) nothingToCopy("HISTORY-overflow-bad-blob(size=${raw.size})")
                    else lcdFallback("readHistoryEntry-bad-blob(size=${raw.size})")
                val hRestoreOk = (raw[1].toInt() and 0xFF) == 1
                val hCaptured = (raw[3].toInt() and 0xFF) == 1
                val hEditLen = (raw[4].toInt() and 0xFF) or ((raw[5].toInt() and 0xFF) shl 8)
                val hGapLen = (raw[6].toInt() and 0xFF) or ((raw[7].toInt() and 0xFF) shl 8)
                if (!hCaptured || !hRestoreOk || hEditLen == 0 ||
                    8 + hEditLen + hGapLen > raw.size)
                    return if (band.overflow) nothingToCopy("HISTORY-overflow-empty(captured=$hCaptured " +
                            "restoreOk=$hRestoreOk editLen=$hEditLen gapLen=$hGapLen)")
                    else lcdFallback("readHistoryEntry-empty(captured=$hCaptured " +
                            "restoreOk=$hRestoreOk editLen=$hEditLen gapLen=$hGapLen)")
                val histEdit = raw.copyOfRange(8, 8 + hEditLen)
                val histGap = raw.copyOfRange(8 + hEditLen, 8 + hEditLen + hGapLen)

                // MathPrint 2D entry: recalled buffer holds a supported EF
                // template. Run the SAME lineariser as the live edit line on the
                // blob captured atomically inside the recall transaction (ref is
                // single-use).
                if (hasEfTemplate(histEdit)) {
                    val mp = MathPrint.linearize(histEdit, histGap)
                    if (band.overflow) {
                        if (mp != null && mp.isNotBlank() && visiblePrefixOk(mp, s, w, h, touchY))
                            return result("RAM_HISTORY_FULL", mp)
                        return nothingToCopy("HISTORY-overflow-MathPrint(idx=${band.historyIndex})")
                    }
                    if (mp != null && mp.isNotBlank())
                        return result("RAM_HISTORY_MATHPRINT", mp)
                    return lcdFallback("HISTORY-MathPrint-linearize")
                }

                val res = TiTokens.decode(histEdit)
                val ok = res.unknown.isEmpty() && parensBalanced(res.text)
                if (band.overflow) {
                    // The [2nd][ENTER] recall pasted this exact Last Entry index
                    // (transactionally, then restored). Confirm its visible
                    // prefix matches the row's pixels, then copy it whole.
                    if (ok && res.text.isNotBlank() && visiblePrefixOk(res.text, s, w, h, touchY))
                        return result("RAM_HISTORY_FULL", res.text)
                    return nothingToCopy("HISTORY-overflow(idx=${band.historyIndex} ok=$ok " +
                            "unknown=${res.unknown})")
                }
                if (ok && res.text.isNotBlank()) return result("RAM_HISTORY", res.text)
                return lcdFallback("HISTORY-decode-rejected(unknown=${res.unknown} " +
                        "balanced=${parensBalanced(res.text)})")
            }

            LcdGlyphs.LongPressKind.RESULT ->
                return if (band.overflow) nothingToCopy("RESULT-overflow(old results are not recallable)")
                else lcdFallback("RESULT-row")
            LcdGlyphs.LongPressKind.UNKNOWN ->
                return if (band.overflow) nothingToCopy("UNKNOWN-overflow")
                else lcdFallback("UNKNOWN-band(haveFrame=$haveFrame homeOk=${s.homeOk})")
        }
    }

    /**
     * "Use TI-OS copy state" path. Returns an already-trimmed (source, text)
     * pair when the row's expression could be taken authoritatively from TI-OS
     * RAM, or null to fall back to the legacy [routeCopy] logic. Never handles
     * RESULT / UNKNOWN. Never writes RAM. Reuses the existing MathPrint / token
     * helpers - no new parser, no new state machine.
     */
    private fun tryTiOsCopy(
        band: LcdGlyphs.LongPressBand,
        s: HomeSnap,
        editHasText: Boolean,
    ): Pair<String, String>? {
        when (band.kind) {
            LcdGlyphs.LongPressKind.EDIT -> {
                val st = TiHomeEditorState.read()          // live gap-buffer read, model-guarded
                if (!st.available || !st.homeOk) return null
                if (st.empty) return null                  // legacy handles the empty line
                // 2D MathPrint: reuse the existing outer-form lineariser exactly
                // as the legacy EDIT path does. Failure -> legacy.
                if (s.mpFlags != 0 || hasEfTemplate(st.tokens)) {
                    val mp = tryMathPrintLinearize()
                    return if (mp != null && mp.isNotBlank()) "TIOS_EDIT_MP" to mp.trim() else null
                }
                // Plain linear entry: the whole [editTop,editCursor)+[editTail,
                // editBtm) stream via the existing TiTokens decoder. Only an
                // unresolved token (or a blank decode) sends it to legacy; a
                // half-typed line is fine (parens need not balance here).
                val res = TiTokens.decode(st.tokens)
                if (res.unknown.isEmpty() && res.text.isNotBlank())
                    return "TIOS_EDIT" to res.text.trim()
                return null
            }

            LcdGlyphs.LongPressKind.HISTORY -> {
                val n = s.numLastEntries
                // Same precondition + row->index mapping the legacy path uses -
                // do NOT copy "the latest entry" if anything is off.
                if (!s.homeOk || editHasText || band.historyIndex !in 1..n) return null
                if (!TiHomeEditorState.read().available) return null   // verified model only
                val raw = try {
                    TilemJniBridge.readHistoryEntry(band.historyIndex)  // transaction-safe recall
                } catch (t: Throwable) {
                    Log.e(diagTag, "readHistoryEntry threw", t); ByteArray(0)
                }
                if (raw.size < 8 || (raw[0].toInt() and 0xFF) != 1) return null
                val restoreOk = (raw[1].toInt() and 0xFF) == 1
                val captured = (raw[3].toInt() and 0xFF) == 1
                val editLen = (raw[4].toInt() and 0xFF) or ((raw[5].toInt() and 0xFF) shl 8)
                val gapLen = (raw[6].toInt() and 0xFF) or ((raw[7].toInt() and 0xFF) shl 8)
                if (!captured || !restoreOk || editLen == 0 || 8 + editLen + gapLen > raw.size)
                    return null
                val histEdit = raw.copyOfRange(8, 8 + editLen)
                val histGap = raw.copyOfRange(8 + editLen, 8 + editLen + gapLen)
                if (hasEfTemplate(histEdit)) {
                    val mp = MathPrint.linearize(histEdit, histGap)
                    return if (mp != null && mp.isNotBlank()) "TIOS_HISTORY_MP" to mp.trim() else null
                }
                val res = TiTokens.decode(histEdit)
                if (res.unknown.isEmpty() && parensBalanced(res.text) && res.text.isNotBlank())
                    return "TIOS_HISTORY" to res.text.trim()
                return null
            }

            LcdGlyphs.LongPressKind.RESULT,
            LcdGlyphs.LongPressKind.UNKNOWN -> return null
        }
    }

    /** Overflow safety net: the RAM/recall string's visible prefix must match
     *  the pixels actually on the selected row. `?` (a glyph outside our table)
     *  is a wildcard; a concrete character that disagrees, or a decoded prefix
     *  longer than the whole string, means the RAM read does NOT describe this
     *  row -> refuse rather than copy the wrong thing. Requires >=2 concrete
     *  characters verified (or nothing decodable at all) so a mostly-unreadable
     *  overflow row can't slip through unchecked. */
    private fun visiblePrefixOk(full: String, s: HomeSnap, w: Int, h: Int, touchY: Int): Boolean {
        val haveFrame = s.frame.size == w * h
        val visible = (if (haveFrame) LcdGlyphs.decodeLineNear(s.frame, w, h, touchY)?.first else null)
            ?.trim()?.filterNot { it == ' ' } ?: return true
        if (visible.isEmpty()) return true
        val fv = full.filterNot { it == ' ' }
        if (visible.length > fv.length) return false
        var verified = 0
        for (i in visible.indices) {
            val c = visible[i]
            if (c == '?') continue
            if (c != fv[i]) return false
            verified++
        }
        return verified >= 2
    }

    /** False as soon as ')' outnumbers '(' reading left to right, or if the
     *  string ends unbalanced. A complete home-screen expression is always
     *  balanced; an unbalanced decode means we read an inner MathPrint
     *  sub-context rather than the whole entry. */
    private fun parensBalanced(s: String): Boolean {
        var depth = 0
        for (c in s) {
            if (c == '(') depth++
            else if (c == ')' && --depth < 0) return false
        }
        return depth == 0
    }

    /** True if the byte stream contains a supported MathPrint template lead -
     *  the signal to linearise rather than detokenise a recalled history entry.
     *  Kinds must match MathPrint.render(): EF 25 (e^), EF 26 (10^), EF 27
     *  (radical), EF 2A (exponent). */
    private fun hasEfTemplate(b: ByteArray): Boolean {
        for (i in 0 until b.size - 1)
            if ((b[i].toInt() and 0xFF) == 0xEF) {
                val k = b[i + 1].toInt() and 0xFF
                if (k == 0x25 || k == 0x26 || k == 0x27 || k == 0x2A) return true
            }
        return false
    }

    /** Step: read the outer MathPrint form (native moves the cursor out with
     *  RIGHT, captures, restores with LEFT, verifies), then linearise the
     *  supported templates. Returns null (-> LCD fallback) on any failure or
     *  if the native side could not verify the cursor was put back. */
    private fun tryMathPrintLinearize(): String? {
        val raw = try {
            TilemJniBridge.readMathPrintOuter()
        } catch (t: Throwable) {
            Log.e(diagTag, "readMathPrintOuter threw", t); return null
        }
        if (raw.size < 8 || (raw[0].toInt() and 0xFF) != 1) return null
        val restoreOk = (raw[1].toInt() and 0xFF) == 1
        val editLen = (raw[4].toInt() and 0xFF) or ((raw[5].toInt() and 0xFF) shl 8)
        val gapLen = (raw[6].toInt() and 0xFF) or ((raw[7].toInt() and 0xFF) shl 8)
        if (editLen < 0 || gapLen < 0 || 8 + editLen + gapLen > raw.size) return null
        // The native side could not put the cursor back where it was - never
        // return a copy in that case, the user's edit state comes first.
        if (!restoreOk) {
            Log.w(diagTag, "MathPrint: edit-state restore NOT verified -> abort, LCD fallback")
            return null
        }
        val editB = raw.copyOfRange(8, 8 + editLen)
        val gapB = raw.copyOfRange(8 + editLen, 8 + editLen + gapLen)
        return MathPrint.linearize(editB, gapB)
    }

    // --- Clipboard paste ----------------------------------------------------
    // Android clipboard text -> PasteKeyMap scancode sequence -> the existing
    // TilemJniBridge.pressKey() path (press + 30 ms hold + release, under
    // emulatorMutex) -> emulated keypad -> TI-OS. No RAM writes, no token
    // injection, no synthesized View/MotionEvents, no native key queue - just
    // the same call the on-screen keypad buttons make, issued in sequence on
    // this controller's worker thread so the UI thread never blocks.

    /** Read the primary clip as text and, if there is any, hand it to the
     *  worker to type. Empty / no-text clipboard: silently do nothing. */
    private fun pasteFromClipboard() {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = cm.primaryClip ?: return
        if (clip.itemCount == 0) return
        val raw = clip.getItemAt(0).coerceToText(activity)?.toString().orEmpty()
        if (raw.isEmpty()) return
        val truncated = raw.length > maxPasteChars
        val text = if (truncated) raw.substring(0, maxPasteChars) else raw
        worker.execute { runPaste(text, truncated) }
    }

    private fun emulatorRunning(): Boolean =
        try { TilemJniBridge.isEmulatorRunning() } catch (t: Throwable) { false }

    private fun toast(msg: String) = activity.runOnUiThread {
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
    }

    /** Worker-thread body: map [text] to scancodes and press them in order.
     *  Bails immediately if the emulator stops or the worker is interrupted
     *  (LcdTouchController.release() / Activity teardown) so a paste can never
     *  outlive the calculator instance it started against. */
    private fun runPaste(text: String, truncated: Boolean) {
        if (!emulatorRunning()) { toast("Calculator is not running"); return }

        val plan = PasteKeyMap.plan(text)
        if (plan.scancodes.isEmpty()) {
            toast(if (plan.skipped > 0) "Clipboard has nothing that can be typed" else "Nothing to paste")
            return
        }

        var sent = 0
        for (sc in plan.scancodes) {
            if (Thread.currentThread().isInterrupted || !emulatorRunning()) break
            try {
                TilemJniBridge.pressKey(sc)
            } catch (t: Throwable) {
                Log.e(tag, "paste: pressKey($sc) failed", t)
                break
            }
            sent++
            // Inter-key gap so TI-OS keyscan sees a released state between two
            // IDENTICAL consecutive scancodes (e.g. "111", "123+123"). pressKey()
            // itself already holds each key ~30 ms; this only spaces the releases
            // and is local to paste - native pressKey() / global key timing are
            // untouched.
            try {
                Thread.sleep(PASTE_INTER_KEY_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }

        Log.i(tag, "paste: chars=${plan.supported} skipped=${plan.skipped} " +
                "scancodes=${plan.scancodes.size} sent=$sent truncated=$truncated")

        if (plan.skipped > 0 || truncated || sent < plan.scancodes.size) {
            val note = buildString {
                append("Pasted ${plan.supported} character")
                if (plan.supported != 1) append("s")
                if (plan.skipped > 0) append(", skipped ${plan.skipped} unsupported")
                if (truncated) append(" (limited to $maxPasteChars)")
            }
            toast(note)
        }
    }
}

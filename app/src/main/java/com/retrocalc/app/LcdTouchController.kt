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
import com.retrocalc.app.util.LcdGlyphs
import java.util.concurrent.Executors

/**
 * Touch gestures directly on the emulated LCD:
 *
 *  - short tap  -> move the TI-OS cursor to the tapped column (home-screen editing only)
 *  - long press -> copy the tapped screen row's text to the Android clipboard
 *
 * The two never overlap: [GestureDetector.SimpleOnGestureListener] fires
 * onLongPress OR onSingleTapConfirmed, never both.
 *
 * Nothing here writes TI-OS RAM. Cursor movement is done by injecting normal
 * LEFT/RIGHT key presses; TI-OS moves its own cursor.
 */
class LcdTouchController(
    private val activity: Activity,
    private val lcdView: ImageView,
) {
    private val tag = "RetroCalc LcdTouch"
    private val worker = Executors.newSingleThreadExecutor()

    // The emulated LCD is always 96 x 64 for the supported models; text grid 16 x 8.
    private val lcdW = 96f
    private val lcdH = 64f
    private val cellW = 6f
    private val cellH = 8f

    private val detector = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onLongPress(e: MotionEvent) {
            val (_, py) = viewToLcdPoint(e.x, e.y) ?: return
            copyLineNear(py.toInt().coerceIn(0, lcdH.toInt() - 1))
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            val (col, row) = viewToCell(e.x, e.y) ?: return false
            moveCursor(row, col)
            return true
        }
    })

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

    /** View (px) -> TI text cell (col 0..15, row 0..7). null if outside the LCD image.
     *  Used only for cursor placement (short tap) - "copy visible line" uses the raw
     *  pixel Y and finds the actual ink band instead, see [copyLineNear]. */
    private fun viewToCell(x: Float, y: Float): Pair<Int, Int>? {
        val (px, py) = viewToLcdPoint(x, y) ?: return null
        val col = (px / cellW).toInt().coerceIn(0, 15)
        val row = (py / cellH).toInt().coerceIn(0, 7)
        return col to row
    }

    // "Copy visible line": source of truth is the same LCD framebuffer the
    // renderer draws on screen. The touch Y is mapped to the actual ink band
    // nearest it (LcdGlyphs.decodeLineNear) rather than a fixed row*8 slot -
    // see that function's doc for why a fixed grid was unreliable. Never
    // reads TI-OS RAM (no textShadow, history, VAT or program buffers) and
    // never steps the emulator - it reads whatever the last complete
    // rendered frame was, taken fresh on every long-press.
    private fun copyLineNear(touchY: Int) {
        worker.execute {
            val frame = try {
                TilemJniBridge.getLcdFrame()
            } catch (t: Throwable) {
                Log.e(tag, "getLcdFrame failed", t); ByteArray(0)
            }

            val frameW = lcdW.toInt()
            val frameH = lcdH.toInt()
            val text = if (frame.size == frameW * frameH) {
                Log.d(tag, "COPY source=LCD_FRAMEBUFFER touchY=$touchY frameSize=${frame.size}")
                val result = LcdGlyphs.decodeLineNear(frame, frameW, frameH, touchY)
                if (result == null) {
                    Log.d(tag, "copyLineNear: no ink anywhere in frame")
                    ""
                } else {
                    result.first
                }
            } else {
                Log.w(tag, "COPY source=LCD_FRAMEBUFFER touchY=$touchY -> no/bad frame (size=${frame.size}, expected=${frameW * frameH})")
                ""
            }.trim()   // ONLY leading/trailing whitespace; internal spaces kept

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
                Log.i(tag, "copied line near y=$touchY: \"$text\"")
            }
        }
    }

    private fun moveCursor(row: Int, col: Int) {
        worker.execute {
            val st = try {
                TilemJniBridge.readHomeCursor()
            } catch (t: Throwable) {
                Log.e(tag, "readHomeCursor failed", t); intArrayOf(0, 0, 0, 0)
            }
            // st = [state, curRow, curCol, winLeft]
            if (st.size < 4 || st[0] != 1) return@execute          // not home / not editing
            if (st[3] != 0) return@execute                         // winLeft != 0 -> disabled in v1
            if (row != st[1]) return@execute                       // tapped a history/result row
            if (col == st[2]) return@execute                       // already there

            val moves = try {
                TilemJniBridge.moveHomeCursor(row, col)
            } catch (t: Throwable) {
                Log.e(tag, "moveHomeCursor failed", t); -1
            }
            Log.d(tag, "moveCursor -> row=$row col=$col from=${st[2]} moves=$moves")
        }
    }
}

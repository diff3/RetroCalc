package com.retrocalc.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Matrix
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
            val (_, row) = viewToCell(e.x, e.y) ?: return
            copyRow(row)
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

    /** View (px) -> TI text cell (col 0..15, row 0..7). null if outside the LCD image. */
    private fun viewToCell(x: Float, y: Float): Pair<Int, Int>? {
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

        val col = (px / cellW).toInt().coerceIn(0, 15)
        val row = (py / cellH).toInt().coerceIn(0, 7)
        return col to row
    }

    // "Copy visible line": source of truth is the same LCD framebuffer the
    // renderer draws on screen, decoded cell-by-cell with a deterministic
    // bitmap glyph table (LcdGlyphs). Never reads TI-OS RAM (no textShadow,
    // history, VAT or program buffers) and never steps the emulator - it
    // reads whatever the last complete rendered frame was.
    private fun copyRow(row: Int) {
        worker.execute {
            val frame = try {
                TilemJniBridge.getLcdFrame()
            } catch (t: Throwable) {
                Log.e(tag, "getLcdFrame failed", t); ByteArray(0)
            }

            val frameW = lcdW.toInt()
            val frameH = lcdH.toInt()
            val text = if (frame.size == frameW * frameH) {
                Log.d(tag, "COPY source=LCD_FRAMEBUFFER row=$row frameSize=${frame.size}")
                LcdGlyphs.decodeRow(frame, frameW, frameH, row)
            } else {
                Log.w(tag, "COPY source=LCD_FRAMEBUFFER row=$row -> no/bad frame (size=${frame.size}, expected=${frameW * frameH})")
                ""
            }.trim()   // ONLY leading/trailing whitespace; internal spaces kept

            activity.runOnUiThread {
                if (text.isEmpty()) {
                    Toast.makeText(activity, "Nothing to copy", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("RetroCalc", text))
                Toast.makeText(activity, "Copied: $text", Toast.LENGTH_SHORT).show()
                Log.i(tag, "copied row $row: \"$text\"")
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

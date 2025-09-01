package com.retrocalc.app.util

import android.content.Context
import android.graphics.*
import android.graphics.drawable.BitmapDrawable
import android.util.Log
import android.widget.ImageView

/**
 * Utilities for rendering TI calculator LCD screens and interfacing with native frames.
 */
object LcdUtils {

    private const val TAG = "LCDdebug"

    // =========================
    // Frame Reception
    // =========================

    /**
     * Optional receiver for native-delivered LCD frames.
     * Set this from MainActivity or UI controller.
     */
    var lcdFrameReceiver: ((ByteArray) -> Unit)? = null

    /**
     * Called by native code to deliver new LCD frame data.
     *
     * @param data Byte array of raw LCD pixels.
     */
    @JvmStatic
    fun nativeReceiveFrame(data: ByteArray?) {
        if (data == null) {
            Log.w(TAG, "nativeReceiveFrame Received null frame")
            return
        }
        Log.d(TAG, "nativeReceiveFrame Received frame of size: ${data.size}")
        lcdFrameReceiver?.invoke(data)
    }

    // =========================
    // LCD Frame Rendering
    // =========================

    /**
     * Renders raw LCD data as a bitmap with palette colors and assigns it to the ImageView.
     */
    fun renderLcdFrame(
        context: Context,
        lcdView: ImageView,
        data: ByteArray,
        onColor: Int,
        offColor: Int
    ) {
        val model = RomUtils.getCurrentRomModelName(context)
        val (width, height) = getLcdDimensions(model)
        val expectedSize = width * height

        if (data.size < expectedSize) {
            Log.w(TAG, "renderLcdFrame Incomplete frame: size=${data.size}, expected=$expectedSize")
            return
        }

        Log.d(TAG, "renderLcdFrame Rendering frame for model=$model, size=${data.size}")

        val pixels = IntArray(expectedSize) { i ->
            val v = data[i].toInt() and 0xFF
            if (v >= 128) onColor else offColor
        }

        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, width, 0, 0, width, height)

        lcdView.post {
            if (lcdView.scaleType != ImageView.ScaleType.FIT_CENTER) {
                lcdView.scaleType = ImageView.ScaleType.FIT_CENTER
                lcdView.adjustViewBounds = true
            }

            val drawable = BitmapDrawable(context.resources, bmp).apply {
                isFilterBitmap = false
                setAntiAlias(false)
                setDither(false)
            }
            lcdView.setImageDrawable(drawable)
        }
    }

    /**
     * Draw a placeholder/dummy LCD image using a solid fill color.
     */
    fun drawDummyLcd(lcdView: ImageView, color: Int) {
        Log.d(TAG, "drawDummyLcd Drawing dummy screen with color=$color")
        val bmp = Bitmap.createBitmap(128, 64, Bitmap.Config.ARGB_8888)
        for (y in 0 until 64) {
            for (x in 0 until 128) {
                bmp.setPixel(x, y, color)
            }
        }
        lcdView.setImageBitmap(bmp)
    }

    // =========================
    // LCD Metadata
    // =========================

    fun getLcdDimensions(model: String?): Pair<Int, Int> {
        val dims = when (model) {
            "TI-85", "TI-86" -> 128 to 64
            "TI-81", "TI-82", "TI-83", "TI-83 Plus", "TI-84 Plus", "TI-Nspire (84+ emu)" -> 96 to 64
            else -> 96 to 64
        }
        Log.d(TAG, "getLcdDimensions Model=$model => ${dims.first}x${dims.second}")
        return dims
    }

    // =========================
    // Text to LCD
    // =========================

fun drawTextOnLcd(
    context: Context,
    lcdView: ImageView,
    text: String,
    textSize: Float,
    textColor: Int,
    backgroundColor: Int = Color.WHITE
) {
    val scale = 10
    val width = 96 * scale
    val height = 64 * scale

    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)

    canvas.drawColor(backgroundColor)

    val paint = Paint().apply {
        isAntiAlias = false
        isFilterBitmap = false
        color = textColor
        textAlign = Paint.Align.CENTER
        this.textSize = textSize * scale
    }

    val lines = text.split("\n")
    val lineHeight = paint.fontMetrics.bottom - paint.fontMetrics.top
    val startY = (height - lines.size * lineHeight) / 2f - paint.fontMetrics.top
    val x = width / 2f

    lines.forEachIndexed { i, line ->
        val y = startY + i * lineHeight
        canvas.drawText(line, x, y, paint)
    }

    lcdView.setImageBitmap(bitmap)
}



    fun textToBitmap(
        text: String,
        textSize: Float,
        textColor: Int,
        width: Int,
        height: Int
    ): Bitmap {
        Log.d(TAG, "textToBitmap Text='$text', Size=$textSize, Width=$width, Height=$height")
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint().apply {
            color = textColor
            isAntiAlias = true
            this.textSize = textSize
            textAlign = Paint.Align.LEFT
        }

        canvas.drawColor(Color.BLACK)

        val bounds = Rect()
        paint.getTextBounds(text, 0, text.length, bounds)
        val x = (width - bounds.width()) / 2f
        val y = (height + bounds.height()) / 2f
        canvas.drawText(text, x, y, paint)

        return bmp
    }
}

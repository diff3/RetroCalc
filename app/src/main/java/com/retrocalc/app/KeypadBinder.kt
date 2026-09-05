package com.retrocalc.app

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.util.TypedValue
import android.view.MotionEvent
import android.widget.Button
import com.retrocalc.app.jni.TilemJniBridge
import com.retrocalc.app.keys.keyMap
import com.retrocalc.app.keys.secondLabels
import com.retrocalc.app.keys.alphaLabels
import com.retrocalc.app.keys.LabelInfo

object KeypadBinder {
    private const val TAG = "RetroCalc KeypadBinder"
    private const val DEFAULT_TEXT_SIZE = 13f

    private val defaultTextMap = mutableMapOf<Int, String>()
    private val defaultTextSizeMap = mutableMapOf<Int, Float>()
    private var latestActivity: Activity? = null

    // The visual keyboard state (NORMAL / SECOND / ALPHA) is fully UI-driven and
    // owned by ModeManager.currentMode: RetroCalc sees every key press, so it
    // always knows the modifier state without reading TI-OS RAM or waiting for
    // emulator frames. TilEm still receives the real 2nd / ALPHA keys so the
    // emulated calculator behaves normally - the two just don't query each other.
    private val isSecondActive get() = ModeManager.isSecondActive()
    private val isAlphaActive  get() = ModeManager.isAlphaActive()

    private val MENU_BREAK_KEYS = setOf(
        R.id.btnApps, R.id.btnApps2, R.id.btnPrgm, R.id.btnVars,
        R.id.btnMath, R.id.btnStat
    )

    fun resetDefaultButtonTexts(activity: Activity) {
        keyMap.keys.forEach { id ->
            activity.findViewById<Button>(id)?.let { btn ->
                defaultTextMap[id] = btn.text.toString()
                val spSize = btn.textSize / activity.resources.displayMetrics.scaledDensity
                defaultTextSizeMap[id] = spSize
            }
        }
    }

    fun setup(activity: Activity, pressKey: (Int) -> Unit) {
        latestActivity = activity
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vibratorManager = activity.getSystemService(VibratorManager::class.java)
            vibratorManager.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            activity.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }

        resetDefaultButtonTexts(activity)
        applyUi(activity)

        fun vibrateIfEnabled() {
            if (SettingsHelper.isEnabled(activity, "feedback_enabled")) {
                val duration = 30L
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION") vibrator.vibrate(duration)
                }
            }
        }

        keyMap.forEach { (buttonId, keyCode) ->
            val btn = activity.findViewById<Button>(buttonId) ?: return@forEach
            btn.setOnTouchListener { _, ev ->
                if (ev.action != MotionEvent.ACTION_DOWN) return@setOnTouchListener true

                Log.d(TAG, "Button pressed: id=$buttonId, keyCode=$keyCode")

                when (buttonId) {
                   R.id.btn2nd -> {
                    Log.d(TAG, "Pressed 2ND – Current Mode: ${ModeManager.currentMode}")
                    ModeManager.handleModifierPress(CalculatorMode.Second) {
                    Log.d(TAG, "Mode changed to: ${ModeManager.currentMode} (after 2ND)")
                    applyUi(activity)
                    }
                }
                    R.id.btnAlpha -> {
                        Log.d(TAG, "Pressed Alpha – Current Mode: ${ModeManager.currentMode}")
                     //   pressKey(TilemKeycodes.TILEM_KEY_ALPHA)
                        ModeManager.handleModifierPress(CalculatorMode.Alpha) {
                        Log.d(TAG, "Mode changed to: ${ModeManager.currentMode} (after Alpha)")
                        applyUi(activity)
                    }
                    }

                    R.id.btnOn -> {
                        Log.d(TAG, "btnOn pressed")
                        val fm = (activity as? MainActivity)?.supportFragmentManager

                        if (ModeManager.currentMode is CalculatorMode.Second) {
                            // 2nd + ON is consumed entirely by RetroCalc: open the
                            // config dialog and NEVER send ON to TilEm, so TI-OS
                            // can't read 2nd+ON as "power off". Send 2nd once more
                            // to clear the TI-OS pending-2nd flag (keeps TilEm and
                            // the UI in sync), then drop the keyboard to NORMAL.
                            Log.d(TAG, "btnOn: 2ND active → consuming 2nd+ON, opening settings")

                            pressKey(TilemKeycodes.TILEM_KEY_2ND)
                            ModeManager.reset()
                            applyUi(activity)
                            fm?.let { SettingsDialog().show(it, "settings") }

                            vibrateIfEnabled()
                            return@setOnTouchListener true
                        }

                        pressKey(keyCode)
                        applyUi(activity)
                    }

                    R.id.btnClear -> {
                        pressKey(keyCode)
                        applyUi(activity)
                        vibrateIfEnabled()
                        return@setOnTouchListener true
                    }

                    else -> {
                        if (buttonId in MENU_BREAK_KEYS && isAlphaActive) {
                            // Pressing these buttons cancels alpha mode
                            pressKeyWithTracking(TilemKeycodes.TILEM_KEY_ALPHA)
                        }

                        // pressKey(keyCode)

                        ModeManager.handleNormalKeyPress(keyCode) {
                           applyUi(activity)
                        }
                        applyUi(activity)
                    }
                }

                vibrateIfEnabled()
                true
            }
        }
    }
fun dumpFlagByte(ram: ByteArray?, address: Int = 0x8445) {
    if (ram == null || address < 0 || address >= ram.size) {
        Log.w("FlagByte", "Invalid address or null data")
        return
    }

    val byte = ram[address].toInt() and 0xFF
    Log.d("FlagByte", "Byte at 0x${address.toString(16).uppercase()} = 0b${byte.toString(2).padStart(8, '0')} (${byte})")
    for (bit in 7 downTo 0) {
        val flag = (byte shr bit) and 1
        Log.d("FlagByte", "Bit $bit: $flag (${if (flag == 1) "ON" else "off"})")
    }
}
    fun pressKeyWithTracking(keycode: Int) {
    Log.d("KeyTracker", "Pressing key $keycode")
    TilemJniBridge.pressKey(keycode)

    // Valfri analys:
    val ram = TilemJniBridge.getRamBankArea()
    dumpFlagByte(ram, 0x8445)
}

    fun forceUiRefresh() {
        latestActivity?.let {
            updateKeyLabels(it)
            updateModifierIndicators(it)
        }
    }

    private fun applyUi(activity: Activity) {
        updateKeyLabels(activity)
        updateModifierIndicators(activity)
    }

    private fun updateModifierIndicators(activity: Activity) {
        activity.findViewById<Button>(R.id.btn2nd)?.isSelected = isSecondActive
        activity.findViewById<Button>(R.id.btnAlpha)?.isSelected = isAlphaActive
    }

    private fun applyLabelAndSize(button: Button, labelInfo: LabelInfo, context: Context) {
        button.text = labelInfo.text
        val sizeSp = labelInfo.textSize ?: defaultTextSizeMap[button.id] ?: DEFAULT_TEXT_SIZE
        val sizePx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP, sizeSp, context.resources.displayMetrics
        )
        button.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx)
    }

    private fun restoreDefaultSize(button: Button, id: Int) {
        val sizeSp = defaultTextSizeMap[id] ?: DEFAULT_TEXT_SIZE
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    }

    private fun updateKeyLabels(activity: Activity) {
        val modifier = ModeManager.getActiveModifier()

        keyMap.keys.forEach { id ->
            val btn = activity.findViewById<Button>(id) ?: return@forEach
            val label = when (modifier) {
                is CalculatorMode.Second -> secondLabels[id]
                is CalculatorMode.Alpha -> alphaLabels[id]
                else -> null
            }

            if (label != null) {
                applyLabelAndSize(btn, label, activity)
            } else {
                btn.text = defaultTextMap[id]
                restoreDefaultSize(btn, id)
            }
        }
    }
}
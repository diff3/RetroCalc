// KeypadBinder.kt
/*
package com.retrocalc.app

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.view.MotionEvent
import android.widget.Button
import com.retrocalc.app.jni.TilemJniBridge
import com.retrocalc.app.keys.keyMap
import com.retrocalc.app.keys.secondLabels
import com.retrocalc.app.keys.alphaLabels
import com.retrocalc.app.CalculatorMode
import com.retrocalc.app.ModeManager
import com.retrocalc.app.TilemKeycodes
import android.util.TypedValue

import com.retrocalc.app.keys.LabelInfo


object KeypadBinder {
    private const val TAG = "RetroCalc KeypadBinder"
    private const val DEFAULT_TEXT_SIZE = 13f

    private val defaultTextMap = mutableMapOf<Int, String>()
    private val defaultTextSizeMap = mutableMapOf<Int, Float>()

    private val MENU_BREAK_KEYS = setOf(
        R.id.btnApps, R.id.btnApps2, R.id.btnPrgm, R.id.btnVars, R.id.btnMath, R.id.btnStat
    )

    fun resetDefaultButtonTexts(activity: Activity) {
        keyMap.keys.forEach { buttonId ->
            activity.findViewById<Button>(buttonId)?.let { button ->
                defaultTextMap[buttonId] = button.text.toString()
                val textSizeSp = button.textSize / activity.resources.displayMetrics.scaledDensity
                defaultTextSizeMap[buttonId] = textSizeSp
            }
        }
    }

    fun setup(activity: Activity, pressKey: (Int) -> Unit) {
        val vibrator = activity.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator

        resetDefaultButtonTexts(activity)
        applyUi(activity)

        fun vibrateIfEnabled() {
            if (SettingsHelper.isEnabled(activity, "feedback_enabled")) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createOneShot(30, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(30)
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
                        ModeManager.handleModifierPress(CalculatorMode.Second) {
                            applyUi(activity)
                        }
                        vibrateIfEnabled()
                        true
                    }

                    R.id.btnAlpha -> {
                        ModeManager.handleModifierPress(CalculatorMode.Alpha) {
                            applyUi(activity)
                        }
                        vibrateIfEnabled()
                        true
                    }

                    R.id.btnClear -> {
                        ModeManager.reset()
                        applyUi(activity)
                        ModeManager.handleButtonPress(buttonId, keyCode) {
                            applyUi(activity)
                        }
                        vibrateIfEnabled()
                        true
                    }

                    R.id.btnOn -> {
                        Log.d(TAG, "btnOn pressed")

                        val fm = (activity as? MainActivity)?.supportFragmentManager

                        if (ModeManager.currentMode is CalculatorMode.Second) {
                            Log.d(TAG, "btnOn: 2ND active → Opening settings dialog")
                            
                            ModeManager.handleButtonPress(buttonId, TilemKeycodes.TILEM_KEY_2ND)
                            ModeManager.reset() // Återställ till Normal
                            applyUi(activity)

                            fm?.let { SettingsDialog().show(it, "settings") }

                            vibrateIfEnabled()
                            return@setOnTouchListener true
                        }

                        ModeManager.handleButtonPress(buttonId, keyCode) {
                            Log.d(TAG, "applyUi after ON press")
                            applyUi(activity)
                        }

                        vibrateIfEnabled()
                        true
                    }
                    else -> {
                        if (buttonId in MENU_BREAK_KEYS && ModeManager.isAlphaActive()) {
                            ModeManager.reset()
                            applyUi(activity)
                        }
                        ModeManager.handleButtonPress(buttonId, keyCode) {
                            applyUi(activity)
                        }
                        vibrateIfEnabled()
                        true
                    }
                }
            }
        }
    }





    

    private fun applyUi(activity: Activity) {
        updateKeyLabels(activity, ModeManager.currentMode)
        updateModifierIndicators(activity)
    }

    private fun updateModifierIndicators(activity: Activity) {
        activity.findViewById<Button>(R.id.btn2nd)?.isSelected = ModeManager.isSecondActive()
        activity.findViewById<Button>(R.id.btnAlpha)?.isSelected = ModeManager.isAlphaActive()
    }

    private fun applyLabelAndSize(button: Button, labelInfo: LabelInfo, context: Context) {
        button.text = labelInfo.text
        val textSizeSp = labelInfo.textSize ?: defaultTextSizeMap[button.id] ?: DEFAULT_TEXT_SIZE
        val textSizePx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            textSizeSp,
            context.resources.displayMetrics
        )
        button.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)
    }

    private fun restoreDefaultSize(button: Button, id: Int) {
        val defaultSizeSp = defaultTextSizeMap[id] ?: DEFAULT_TEXT_SIZE
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, defaultSizeSp)
    }

    private fun updateKeyLabels(activity: Activity, modifier: CalculatorMode?) {
        keyMap.keys.forEach { id ->
            val button = activity.findViewById<Button>(id) ?: return@forEach
            when (modifier) {
                is CalculatorMode.Second, is CalculatorMode.TempSecond -> {
                    val label = secondLabels[id]
                    if (label != null) {
                        applyLabelAndSize(button, label, activity)
                    } else {
                        button.text = defaultTextMap[id]
                        restoreDefaultSize(button, id)
                    }
                }

                is CalculatorMode.Alpha, is CalculatorMode.AlphaLocked -> {
                    val label = alphaLabels[id]
                    if (label != null) {
                        applyLabelAndSize(button, label, activity)
                    } else {
                        button.text = defaultTextMap[id]
                        restoreDefaultSize(button, id)
                    }
                }

                else -> {
                    button.text = defaultTextMap[id]
                    restoreDefaultSize(button, id)
                }
            }
        }
    }
}
*/
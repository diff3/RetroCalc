/* package com.retrocalc.app

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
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
        val vibrator = activity.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator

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
                        ModeManager.handleModifierPress(CalculatorMode.Second) {
                            applyUi(activity)
                        }
                    }

                    R.id.btnAlpha -> {
                        ModeManager.handleModifierPress(CalculatorMode.Alpha) {
                            applyUi(activity)
                        }
                    }

                    R.id.btnOn -> {
                        Log.d(TAG, "btnOn pressed")
                        val fm = (activity as? MainActivity)?.supportFragmentManager

                        if (ModeManager.currentMode is CalculatorMode.Second) {
                            Log.d(TAG, "btnOn: 2ND active → Opening settings dialog")

                            ModeManager.handleButtonPress(TilemKeycodes.TILEM_KEY_2ND)
                            // ModeManager.reset()
                            // applyUi(activity)
                            fm?.let { SettingsDialog().show(it, "settings") }
                            vibrateIfEnabled()
                            return@setOnTouchListener true
                        }

                        ModeManager.handleButtonPress(keyCode) {
                            applyUi(activity)
                        }
                    }
                    R.id.btnClear -> {
                         ModeManager.reset()
                        
                            ModeManager.handleButtonPress(keyCode) {
                                applyUi(activity) // ⬅️ UI ska uppdateras EFTER knappen trycks
                            }

                        vibrateIfEnabled()
                        true
}

                    else -> {
                        if (buttonId in MENU_BREAK_KEYS && ModeManager.isAlphaActive()) {
                            ModeManager.reset()
                        }

                        ModeManager.handleButtonPress(keyCode) {
                            applyUi(activity)
                        }
                    }
                }

                vibrateIfEnabled()
                true
            }
        }
    }
  fun forceUiRefresh() {
        latestActivity?.let {
            updateKeyLabels(it, ModeManager.currentMode)
            updateModifierIndicators(it)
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

    private fun updateKeyLabels(activity: Activity, modifier: CalculatorMode?) {
        keyMap.keys.forEach { id ->
            val btn = activity.findViewById<Button>(id) ?: return@forEach
            val label = when (modifier) {
                is CalculatorMode.Second, is CalculatorMode.TempSecond -> secondLabels[id]
                is CalculatorMode.Alpha, is CalculatorMode.AlphaLocked -> alphaLabels[id]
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

*/
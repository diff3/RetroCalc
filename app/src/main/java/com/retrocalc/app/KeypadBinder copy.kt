/* package com.retrocalc.app

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.view.MotionEvent
import android.widget.Button
import com.retrocalc.app.jni.TilemJniBridge
import com.retrocalc.app.keys.secondLabels
import com.retrocalc.app.keys.alphaLabels
import com.retrocalc.app.keys.keyMap
import android.util.TypedValue


object KeypadBinder {

    private const val TAG = "RetroCalc KeypadBinder"

    private enum class ModifierState { SECOND, ALPHA }

    private var pendingModifier: ModifierState? = null
    private var lockedModifier: ModifierState? = null

    private val defaultTextMap = mutableMapOf<Int, String>()
    private val defaultTextSizeMap = mutableMapOf<Int, Float>()

    private fun restoreDefaultSize(button: Button, id: Int) {
        val defaultSizeSp = defaultTextSizeMap[id] ?: DEFAULT_TEXT_SIZE
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, defaultSizeSp)
    }
    
    private const val DEFAULT_TEXT_SIZE = 13f
    data class LabelInfo(val text: String, val textSize: Float? = null)

    private fun sendKey(keyCode: Int) {
        Log.d(TAG, "sendKey: keyCode=$keyCode")
        TilemJniBridge.pressOnly(keyCode)
        Thread.sleep(25)
        TilemJniBridge.releaseOnly(keyCode)
    }

    private val MENU_BREAK_KEYS = setOf(
        R.id.btnApps, R.id.btnApps2, R.id.btnPrgm, R.id.btnVars, R.id.btnMath, R.id.btnStat
    )

    fun resetDefaultButtonTexts(activity: Activity) {
        Log.d(TAG, "resetDefaultButtonTexts")
        keyMap.keys.forEach { buttonId ->
            activity.findViewById<Button>(buttonId)?.let { button ->
                defaultTextMap[buttonId] = button.text.toString()
                // Konvertera från px till sp
                val textSizeSp = button.textSize / activity.resources.displayMetrics.scaledDensity
                defaultTextSizeMap[buttonId] = textSizeSp
            }
        }
    }

    fun setup(activity: Activity, pressKey: (Int) -> Unit) {
        Log.d(TAG, "setup: Initializing keypad")
        val vibrator = activity.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator

        resetDefaultButtonTexts(activity)
        applyUi(activity)

        fun vibrateIfEnabled() {
            if (SettingsHelper.isEnabled(activity, "feedback_enabled")) {
                Log.d(TAG, "vibrateIfEnabled: Vibrating...")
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

                Log.d(TAG, "Button pressed: id=$buttonId → key=$keyCode")

                when (buttonId) {

    R.id.btn2nd -> {
        Log.d(TAG, "2ND pressed: pending=$pendingModifier, locked=$lockedModifier")

        when {
            lockedModifier == ModifierState.ALPHA -> {
                // Temporärt 2ND inom ett ALPHA-lås
                // Släpp och "blinka" ALPHA så den inte stör
                TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                Thread.sleep(10)
                TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                Thread.sleep(25)
                TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_ALPHA)

                // Aktivera 2ND tillfälligt
                TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_2ND)
                Thread.sleep(25)

                pendingModifier = ModifierState.SECOND

                Log.d(TAG, "2ND: Within ALPHA lock → temporary SECOND (ALPHA lock preserved)")
            }

            pendingModifier == ModifierState.SECOND -> {
                // Dubbeltryck på 2ND → nollställ
                Log.d(TAG, "2ND: Double press → releasing and clearing state")
                TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_2ND)
                Thread.sleep(25)
                TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_2ND)
                Thread.sleep(25)
                TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_2ND)

                pendingModifier = null
                lockedModifier = null
            }

            else -> {
                // Vanligt 2ND-tryck → pending
                TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_2ND)
                pendingModifier = ModifierState.SECOND
                Log.d(TAG, "2ND: First press → SECOND active")
            }
        }

        applyUi(activity)
        vibrateIfEnabled()
        true
    }

    R.id.btnAlpha -> {
        Log.d(TAG, "ALPHA pressed: pending=$pendingModifier, locked=$lockedModifier")

        when {
            pendingModifier == ModifierState.SECOND -> {
                // 2ND → ALPHA → lås ALPHA istället
                Log.d(TAG, "ALPHA: 2ND was pending → Locking ALPHA, releasing 2ND")
                TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_2ND)
                lockedModifier = ModifierState.ALPHA
                pendingModifier = null
                TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_ALPHA)
            }

            pendingModifier == ModifierState.ALPHA || lockedModifier == ModifierState.ALPHA -> {
                // Dubbeltryck → avaktivera
                Log.d(TAG, "ALPHA: Double press → releasing")
                TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                Thread.sleep(10)
                TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                Thread.sleep(25)
                TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                pendingModifier = null
                lockedModifier = null
            }

            else -> {
                // Vanligt tryck → pending ALPHA
                Log.d(TAG, "ALPHA: First press → Activating pending ALPHA")
                TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                pendingModifier = ModifierState.ALPHA
            }
        }

        applyUi(activity)
        vibrateIfEnabled()
        true
    }


                    R.id.btnClear -> {
                        TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_2ND)
                        TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                        pendingModifier = null
                        lockedModifier = null
                        Log.d(TAG, "CLEAR pressed: Resetting modifiers")
                        applyUi(activity)
                        pressKey(TilemKeycodes.TILEM_KEY_CLEAR)
                        vibrateIfEnabled()
                        true
                    }

                    R.id.btnOn -> {
                        Log.d(TAG, "btnOn pressed")

                        val fm = (activity as? MainActivity)?.supportFragmentManager

                        if (pendingModifier == ModifierState.SECOND) {
                            handleModifiedPress(activity, TilemKeycodes.TILEM_KEY_2ND)
                            Log.d(TAG, "btnOn 2ND + ON → Opening settings dialog")
                            fm?.let { SettingsDialog().show(it, "settings") }

                            // Viktigt: vi vill *inte* trycka ON i detta fall, bara öppna dialog
                            // och släppa SECOND
                            pendingModifier = null
                            TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_2ND)
                            applyUi(activity)
                            vibrateIfEnabled()
                            return@setOnTouchListener true
                        }

                        // I alla andra fall, bara tryck ON
                        Thread.sleep(30)
                        pressKey(TilemKeycodes.TILEM_KEY_ON)
                        vibrateIfEnabled()
                        return@setOnTouchListener true
                    }
                else -> {
                        if (buttonId in MENU_BREAK_KEYS && lockedModifier == ModifierState.ALPHA) {
                            Log.d(TAG, "Menu key breaks ALPHA lock: $buttonId")
                            lockedModifier = null
                            applyUi(activity)
                        }
                        handleModifiedPress(activity, keyCode)
                        vibrateIfEnabled()
                        true
                    }
                }
            }
        }
    }

private fun handleModifiedPress(activity: Activity, keyCode: Int) {
    val active = pendingModifier ?: lockedModifier
    Log.d(TAG, "handleModifiedPress: key=$keyCode activeModifier=$active")

    when (active) {
        ModifierState.SECOND -> {
    TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_2ND)
    Thread.sleep(25)
    sendKey(keyCode)
    pendingModifier = null

 if (lockedModifier == ModifierState.ALPHA) {
    Log.d(TAG, "Restoring ALPHA lock after temporary 2ND")
    lockedModifier = ModifierState.ALPHA // 👈 sätt den direkt
    TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_ALPHA)
}

    applyUi(activity)
}


        ModifierState.ALPHA -> {
            TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_ALPHA)
            sendKey(keyCode)
            if (pendingModifier == ModifierState.ALPHA) {
                pendingModifier = null
                Log.d(TAG, "Releasing ALPHA pending")
            }

            applyUi(activity)
        }

        null -> {
            sendKey(keyCode)
            applyUi(activity)
        }
    }
}


    private fun applyUi(activity: Activity) {
        Log.d(TAG, "applyUi: Updating key labels and indicators")
        updateKeyLabels(activity, pendingModifier ?: lockedModifier)
        updateModifierIndicators(activity)
    }

    private fun updateModifierIndicators(activity: Activity) {
        activity.findViewById<Button>(R.id.btn2nd)?.isSelected =
            pendingModifier == ModifierState.SECOND || lockedModifier == ModifierState.SECOND
        activity.findViewById<Button>(R.id.btnAlpha)?.isSelected =
            pendingModifier == ModifierState.ALPHA || lockedModifier == ModifierState.ALPHA
    }

    private fun applyLabelAndSize(button: Button, info: LabelInfo, context: Context) {
        button.text = info.text

        val textSizeSp = info.textSize ?: defaultTextSizeMap[button.id] ?: 13f
        val textSizePx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            textSizeSp,
            context.resources.displayMetrics
        )

        button.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)
    }
 
    private fun applyDefaultLabelAndSize(button: Button, id: Int) {
        defaultTextMap[id]?.let { button.text = it }
        defaultTextSizeMap[id]?.let { button.textSize = it }
    }

    private fun updateKeyLabels(activity: Activity, modifier: ModifierState?) {
        Log.d(TAG, "updateKeyLabels: modifier=$modifier")
        keyMap.keys.forEach { id ->
            val button = activity.findViewById<Button>(id) ?: return@forEach

            when (modifier) {
                ModifierState.SECOND -> {
                    val labelInfo = secondLabels[id]
                    if (labelInfo != null) {
                        applyLabelAndSize(button, labelInfo, activity)
                    } else {
                        button.text = defaultTextMap[id]
                        restoreDefaultSize(button, id)
                    }
                }

                ModifierState.ALPHA -> {
                    val labelInfo = alphaLabels[id]
                    if (labelInfo != null) {
                        applyLabelAndSize(button, labelInfo, activity)
                    } else {
                        button.text = defaultTextMap[id]
                        restoreDefaultSize(button, id)
                    }
                }

                null -> {
                    button.text = defaultTextMap[id]
                    restoreDefaultSize(button, id)
                }
            }
        }
    }
}
*/
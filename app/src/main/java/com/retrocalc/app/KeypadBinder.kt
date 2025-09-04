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

object KeypadBinder {

    private const val TAG = "RetroCalc KeypadBinder"

    private enum class ModifierState { SECOND, ALPHA }

    private var pendingModifier: ModifierState? = null
    private var lockedModifier: ModifierState? = null

    private val defaultTextMap = mutableMapOf<Int, String>()

    private fun sendKey(keyCode: Int) {
        Log.d(TAG, "sendKey: keyCode=$keyCode")
        TilemJniBridge.pressOnly(keyCode)
        Thread.sleep(25)
        TilemJniBridge.releaseOnly(keyCode)
    }

    private val secondLabels = mapOf(
        R.id.btn0 to "Catalog", R.id.btn1 to "L1", R.id.btn2 to "L2", R.id.btn3 to "L3",
        R.id.btn4 to "L4", R.id.btn5 to "L5", R.id.btn6 to "L6", R.id.btn7 to "u",
        R.id.btn8 to "v", R.id.btn9 to "w", R.id.btnAdd to "MEM", R.id.btnSub to "]",
        R.id.btnMul to "[", R.id.btnDiv to "e", R.id.btnDot to "i", R.id.btnChs to "ANS",
        R.id.btnEnter to "ENTRY", R.id.btnMode to "QUIT", R.id.btnApps to "LINK",
        R.id.btnStat to "LIST", R.id.btnMath to "TEST", R.id.btnPrgm to "DRAW",
        R.id.btnVars to "DISTR", R.id.btnDel to "INS", R.id.btnLn to "e^x",
        R.id.btnLog to "10^x", R.id.btnSin to "SIN⁻¹", R.id.btnCos to "COS⁻¹",
        R.id.btnTan to "TAN⁻¹", R.id.btnParLeft to "{", R.id.btnParRight to "}",
        R.id.btnComma to "EE", R.id.btnPower to "π", R.id.btnX1 to "MATRIX",
        R.id.btnX2 to "√", R.id.btnYeq to "Stat Plot", R.id.btnWindow to "TBLSET",
        R.id.btnZoom to "FORMAT", R.id.btnTrace to "CALC", R.id.btnGraph to "TABLE",
        R.id.btnApps2 to "ANGLE", R.id.btnSto to "RCL", R.id.btnOn to "CONF"
    )

    private val alphaLabels = mapOf(
        R.id.btn0 to "\u00A0", R.id.btn1 to "Y", R.id.btn2 to "Z", R.id.btn3 to "Ø",
        R.id.btn4 to "T", R.id.btn5 to "U", R.id.btn6 to "V", R.id.btn7 to "O",
        R.id.btn8 to "P", R.id.btn9 to "Q", R.id.btnAdd to "\"", R.id.btnSub to "W",
        R.id.btnMul to "R", R.id.btnDiv to "M", R.id.btnDot to ":", R.id.btnChs to "?",
        R.id.btnEnter to "SOLVE", R.id.btnLn to "S", R.id.btnLog to "N",
        R.id.btnSin to "E", R.id.btnCos to "F", R.id.btnTan to "G",
        R.id.btnParLeft to "K", R.id.btnParRight to "L", R.id.btnComma to "J",
        R.id.btnPower to "H", R.id.btnX1 to "D", R.id.btnX2 to "I",
        R.id.btnYeq to "F1", R.id.btnWindow to "F2", R.id.btnZoom to "F3",
        R.id.btnTrace to "F4", R.id.btnGraph to "F5", R.id.btnMath to "A",
        R.id.btnApps2 to "B", R.id.btnPrgm to "C", R.id.btnVars to "DISTR",
        R.id.btnSto to "X"
    )

    private val keyMap = mapOf(
        R.id.btn0 to TilemKeycodes.TILEM_KEY_0, R.id.btn1 to TilemKeycodes.TILEM_KEY_1,
        R.id.btn2 to TilemKeycodes.TILEM_KEY_2, R.id.btn3 to TilemKeycodes.TILEM_KEY_3,
        R.id.btn4 to TilemKeycodes.TILEM_KEY_4, R.id.btn5 to TilemKeycodes.TILEM_KEY_5,
        R.id.btn6 to TilemKeycodes.TILEM_KEY_6, R.id.btn7 to TilemKeycodes.TILEM_KEY_7,
        R.id.btn8 to TilemKeycodes.TILEM_KEY_8, R.id.btn9 to TilemKeycodes.TILEM_KEY_9,
        R.id.btnAdd to TilemKeycodes.TILEM_KEY_ADD, R.id.btnSub to TilemKeycodes.TILEM_KEY_SUB,
        R.id.btnMul to TilemKeycodes.TILEM_KEY_MUL, R.id.btnDiv to TilemKeycodes.TILEM_KEY_DIV,
        R.id.btnDot to TilemKeycodes.TILEM_KEY_DECPNT, R.id.btnChs to TilemKeycodes.TILEM_KEY_CHS,
        R.id.btnEnter to TilemKeycodes.TILEM_KEY_ENTER, R.id.btnClear to TilemKeycodes.TILEM_KEY_CLEAR,
        R.id.btnDel to TilemKeycodes.TILEM_KEY_DEL, R.id.btnLn to TilemKeycodes.TILEM_KEY_LN,
        R.id.btnLog to TilemKeycodes.TILEM_KEY_LOG, R.id.btnSin to TilemKeycodes.TILEM_KEY_SIN,
        R.id.btnCos to TilemKeycodes.TILEM_KEY_COS, R.id.btnTan to TilemKeycodes.TILEM_KEY_TAN,
        R.id.btnParLeft to TilemKeycodes.TILEM_KEY_LPAREN, R.id.btnParRight to TilemKeycodes.TILEM_KEY_RPAREN,
        R.id.btnComma to TilemKeycodes.TILEM_KEY_COMMA, R.id.btnPower to TilemKeycodes.TILEM_KEY_POWER,
        R.id.btnX1 to TilemKeycodes.TILEM_KEY_RECIP, R.id.btnX2 to TilemKeycodes.TILEM_KEY_SQUARE,
        R.id.btnYeq to TilemKeycodes.TILEM_KEY_YEQU, R.id.btnWindow to TilemKeycodes.TILEM_KEY_WINDOW,
        R.id.btnZoom to TilemKeycodes.TILEM_KEY_ZOOM, R.id.btnTrace to TilemKeycodes.TILEM_KEY_TRACE,
        R.id.btnGraph to TilemKeycodes.TILEM_KEY_GRAPH, R.id.btnMode to TilemKeycodes.TILEM_KEY_MODE,
        R.id.btnAlpha to TilemKeycodes.TILEM_KEY_ALPHA, R.id.btn2nd to TilemKeycodes.TILEM_KEY_2ND,
        R.id.btnStat to TilemKeycodes.TILEM_KEY_STAT, R.id.btnMath to TilemKeycodes.TILEM_KEY_MATH,
        R.id.btnApps to TilemKeycodes.TILEM_KEY_GRAPHVAR, R.id.btnApps2 to TilemKeycodes.TILEM_KEY_MATRIX,
        R.id.btnPrgm to TilemKeycodes.TILEM_KEY_PRGM, R.id.btnVars to TilemKeycodes.TILEM_KEY_VARS,
        R.id.btnSto to TilemKeycodes.TILEM_KEY_STORE, R.id.btnOn to TilemKeycodes.TILEM_KEY_ON,
        R.id.btnLeft to TilemKeycodes.TILEM_KEY_LEFT, R.id.btnRight to TilemKeycodes.TILEM_KEY_RIGHT,
        R.id.btnUp to TilemKeycodes.TILEM_KEY_UP, R.id.btnDown to TilemKeycodes.TILEM_KEY_DOWN
    )

    private val MENU_BREAK_KEYS = setOf(
        R.id.btnApps, R.id.btnApps2, R.id.btnPrgm, R.id.btnVars, R.id.btnMath, R.id.btnStat
    )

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
                                TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                                Thread.sleep(10)
                                TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                                Thread.sleep(25)
                                TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_ALPHA)

                                TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_2ND)
                                Thread.sleep(25)

                                pendingModifier = ModifierState.SECOND
                                lockedModifier = ModifierState.ALPHA

                                Log.d(TAG, "2ND: Within ALPHA lock → temporary SECOND (ALPHA lock preserved)")
                            }

                            pendingModifier == ModifierState.SECOND -> {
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
                                Log.d(TAG, "ALPHA: 2ND was pending → Locking ALPHA, releasing 2ND")
                                TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_2ND)
                                lockedModifier = ModifierState.ALPHA
                                pendingModifier = null
                                TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                            }

                            pendingModifier == ModifierState.ALPHA || lockedModifier == ModifierState.ALPHA -> {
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
                        if (pendingModifier == ModifierState.SECOND) {
                            pendingModifier = null
                            (activity as? MainActivity)?.supportFragmentManager?.let {
                                SettingsDialog().show(it, "settings")
                                Log.d(TAG, "2ND + ON → Opening settings dialog")
                            }
                            applyUi(activity)
                            vibrateIfEnabled()
                            return@setOnTouchListener true
                        }

                        pressKey(TilemKeycodes.TILEM_KEY_ON)
                        vibrateIfEnabled()
                        true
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
                    TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                    Log.d(TAG, "Restoring ALPHA lock after 2ND")
                }
            }

            ModifierState.ALPHA -> {
                TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                sendKey(keyCode)
                if (pendingModifier == ModifierState.ALPHA) {
                    pendingModifier = null
                    Log.d(TAG, "Releasing ALPHA pending")
                }
            }

            null -> {
                sendKey(keyCode)
            }
        }

        applyUi(activity)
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

    private fun updateKeyLabels(activity: Activity, modifier: ModifierState?) {
        Log.d(TAG, "updateKeyLabels: modifier=$modifier")
        keyMap.keys.forEach { id ->
            val button = activity.findViewById<Button>(id)
            val txt = when (modifier) {
                ModifierState.SECOND -> secondLabels[id] ?: defaultTextMap[id]
                ModifierState.ALPHA -> alphaLabels[id] ?: defaultTextMap[id]
                else -> defaultTextMap[id]
            }
            button?.text = txt
        }
    }

    fun resetDefaultButtonTexts(activity: Activity) {
        Log.d(TAG, "resetDefaultButtonTexts")
        keyMap.keys.forEach { buttonId ->
            activity.findViewById<Button>(buttonId)?.let { button ->
                defaultTextMap[buttonId] = button.text.toString()
            }
        }
    }
}

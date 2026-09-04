/*package com.retrocalc.app

import android.util.Log
import com.retrocalc.app.jni.TilemJniBridge
import com.retrocalc.app.TilemKeycodes

object ModeManager {
    private const val TAG = "RetroCalc ModeManager"

    var currentMode: CalculatorMode = CalculatorMode.Normal
        private set

    private var pendingModifier: ModifierState? = null
    private var lockedModifier: ModifierState? = null

    private enum class ModifierState {
        SECOND,
        ALPHA
    }

    fun reset() {
        pendingModifier = null
        lockedModifier = null
        currentMode = CalculatorMode.Normal
        TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_ALPHA)
        TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_2ND)
    }


    


    fun handleModifierPress(modifier: CalculatorMode, onUiUpdate: (() -> Unit)? = null): Boolean {
        Log.d(TAG, "handleModifierPress: incoming modifier=$modifier, currentMode=$currentMode")

        when (modifier) {
            is CalculatorMode.Second -> {
                if (pendingModifier == ModifierState.SECOND) {
                    Log.d(TAG, "2ND: Double press → releasing")
                    TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_2ND)
                    Thread.sleep(25)
                    TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_2ND)
                    pendingModifier = null
                } else {
                    Log.d(TAG, "2ND: First press → pending SECOND")
                    TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_2ND)
                    Thread.sleep(25)
                    TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_2ND)
                    pendingModifier = ModifierState.SECOND
                }
            }

            is CalculatorMode.Alpha -> {
                if (pendingModifier == ModifierState.ALPHA || lockedModifier == ModifierState.ALPHA) {
                    Log.d(TAG, "ALPHA: Double press → releasing")
                    TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                    Thread.sleep(25)
                    TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                    
                    pendingModifier = null
                    lockedModifier = null
                } else if (pendingModifier == ModifierState.SECOND) {
                    TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_2ND)
                    Thread.sleep(25)
                    TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_2ND)
                  //  Log.d(TAG, "ALPHA: 2ND was pending → lock ALPHA")
                  //  TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_2ND)
                  //  lockedModifier = ModifierState.ALPHA
                   // pendingModifier = null
                  //  TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                } else {
                    Log.d(TAG, "ALPHA: First press → pending ALPHA")
                    TilemJniBridge.pressOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                    Thread.sleep(25)
                    TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                    pendingModifier = ModifierState.ALPHA
                }
            }

            else -> {}
        }

        updateCurrentMode()
        onUiUpdate?.invoke()
        return true
    }

    fun handleButtonPress(buttonId: Int, keyCode: Int, onUiUpdate: (() -> Unit)? = null) {
        val active = pendingModifier ?: lockedModifier
        Log.d(TAG, "handleButtonPress: active=$active, keyCode=$keyCode")

        when (active) {
            ModifierState.ALPHA -> {
                TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_ALPHA)
                TilemJniBridge.sendKey(keyCode)

                if (pendingModifier == ModifierState.ALPHA) {
                    pendingModifier = null
                }
            }
            ModifierState.SECOND -> {
                TilemJniBridge.releaseOnly(TilemKeycodes.TILEM_KEY_2ND)
                Thread.sleep(25)
                TilemJniBridge.sendKey(keyCode)

                val restoringAlpha = (lockedModifier == ModifierState.ALPHA)
                pendingModifier = null

                if (lockedModifier == ModifierState.ALPHA) {
                    Log.d(TAG, "Restoring ALPHA lock after temporary 2ND")
                    lockedModifier = ModifierState.ALPHA
                    updateCurrentMode()
                    onUiUpdate?.invoke()
                }
                updateCurrentMode()
            }

          

            null -> {
                TilemJniBridge.sendKey(keyCode)
            }
        }

        updateCurrentMode()
        onUiUpdate?.invoke()
    }

    fun isAlphaActive(): Boolean =
        pendingModifier == ModifierState.ALPHA || lockedModifier == ModifierState.ALPHA

    fun isSecondActive(): Boolean =
        pendingModifier == ModifierState.SECOND

    fun getActiveModifier(): CalculatorMode? {
        return when {
            isSecondActive() -> CalculatorMode.Second
            isAlphaActive() -> CalculatorMode.Alpha
            else -> null
        }
    }

private fun updateCurrentMode() {
    currentMode = when {
        currentMode is CalculatorMode.TempSecond -> currentMode
        lockedModifier == ModifierState.ALPHA -> CalculatorMode.AlphaLocked
        pendingModifier == ModifierState.ALPHA -> CalculatorMode.Alpha
        pendingModifier == ModifierState.SECOND -> CalculatorMode.Second
        else -> CalculatorMode.Normal
    }
}
}
 */
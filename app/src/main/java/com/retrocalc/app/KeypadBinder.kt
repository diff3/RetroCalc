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
import com.retrocalc.app.util.ModifierIndicator

object KeypadBinder {
    private const val TAG = "RetroCalc KeypadBinder"
    private const val DEFAULT_TEXT_SIZE = 13f

    private val defaultTextMap = mutableMapOf<Int, String>()
    private val defaultTextSizeMap = mutableMapOf<Int, Float>()
    private var latestActivity: Activity? = null

    // How key presses are GENERATED is still owned by ModeManager.currentMode
    // (unchanged - RetroCalc sees every press and drives the input state machine
    // from it). What the keyboard SHOWS is now resolved by ModifierIndicator:
    // TI-OS's own RAM modifier flag (0x8A02) when it is known, otherwise the
    // ModeManager fallback. This makes OS-driven changes (CATALOG auto alpha-
    // lock, a consumed 2nd, error dialogs, ...) appear on the visual keyboard
    // without ModeManager having to predict them.
    private val isSecondActive get() = ModifierIndicator.isSecondPending()
    private val isAlphaActive  get() = ModifierIndicator.isAlphaActive()

    private val MENU_BREAK_KEYS = setOf(
        R.id.btnApps, R.id.btnApps2, R.id.btnPrgm, R.id.btnVars,
        R.id.btnMath, R.id.btnStat
    )

    // --- Key repeat: ONLY the four arrow keys ---------------------------------
    private val ARROW_KEYS = setOf(R.id.btnLeft, R.id.btnRight, R.id.btnUp, R.id.btnDown)
    private const val REPEAT_INITIAL_DELAY_MS = 400L
    private const val REPEAT_INTERVAL_MS = 75L

    private val repeatThread by lazy { HandlerThread("retrocalc-key-repeat").apply { start() } }
    private val repeatHandler by lazy { Handler(repeatThread.looper) }
    @Volatile private var repeatKeyCode = 0
    private val repeatRunnable = object : Runnable {
        override fun run() {
            val k = repeatKeyCode
            if (k == 0) return
            TilemJniBridge.pressKey(k)                       // normal key-injection path
            repeatHandler.postDelayed(this, REPEAT_INTERVAL_MS)
        }
    }
    private fun startRepeat(keyCode: Int) {
        repeatKeyCode = keyCode
        repeatHandler.removeCallbacks(repeatRunnable)
        repeatHandler.postDelayed(repeatRunnable, REPEAT_INITIAL_DELAY_MS)
    }
    private fun stopRepeat() {
        repeatKeyCode = 0
        repeatHandler.removeCallbacks(repeatRunnable)
    }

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

            // Arrow keys: single press on DOWN + auto-repeat while held.
            if (buttonId in ARROW_KEYS) {
                btn.setOnTouchListener { _, ev ->
                    when (ev.action) {
                        MotionEvent.ACTION_DOWN -> {
                            // exactly one press now, through the normal state machine
                            ModeManager.handleNormalKeyPress(keyCode) { applyUi(activity) }
                            applyUi(activity)
                            vibrateIfEnabled()
                            // then repeat the BARE key (never touches ModeManager / modifier state)
                            startRepeat(keyCode)
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> stopRepeat()
                    }
                    true
                }
                return@forEach
            }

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
                        // CLEAR always drops the on-screen keyboard back to
                        // NORMAL: an active 2nd / ALPHA (or ALPHA-lock) must not
                        // survive a CLEAR. Emulator-side is unchanged - TI-OS
                        // clears its own pending shift when it receives CLEAR.
                        if (ModeManager.currentMode !is CalculatorMode.Normal) {
                            ModeManager.reset()
                        }
                        applyUi(activity)
                        vibrateIfEnabled()
                        return@setOnTouchListener true
                    }

                    else -> {
                        // Do not cancel ALPHA before a menu-position key.  On a
                        // real calculator those keys produce letters while
                        // ALPHA is pending (MATH=A, APPS=B, PRGM=C, etc.).
                        // Cancelling it here made program-name entry invoke a
                        // menu instead of inserting the requested letter.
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
    fun forceUiRefresh() {
        latestActivity?.let {
            updateKeyLabels(it)
            updateModifierIndicators(it)
        }
    }

    private fun applyUi(activity: Activity) {
        // Pull the freshest TI-OS modifier fact before repainting. One cheap
        // JNI int read; safe to call right after a key event even though the
        // emulator may not have processed that key yet - the per-frame refresh
        // in MainActivity picks up the settled value a frame later.
        ModifierIndicator.refresh()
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
        val modifier = ModifierIndicator.activeLabelModifier()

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

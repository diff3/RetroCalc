package com.retrocalc.app

sealed class CalculatorMode {
    object Normal : CalculatorMode()
    object Second : CalculatorMode()
    object Alpha : CalculatorMode()
    object AlphaLocked : CalculatorMode()
    data class TempSecond(val returnTo: CalculatorMode) : CalculatorMode()
}

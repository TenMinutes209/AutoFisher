package com.autofishing.vision

import org.opencv.core.Rect

data class ButtonResult(val state: String, val green: Float = 0f, val grey: Float = 0f, val purple: Float = 0f, val confidence: Float = 0f)

data class PromptResult(val present: Boolean, val purpleFrac: Float = 0f, val yellowFrac: Float = 0f, val textFrac: Float = 0f,
                        val confidence: Float = 0f, val bbox: Rect? = null)

data class BarResult(val present: Boolean, val left: Int = 0, val right: Int = 0, val top: Int = 0, val bottom: Int = 0,
                     val centerY: Int = 0, val confidence: Float = 0f)

data class YellowResult(val left: Int = 0, val right: Int = 0, val center: Int = 0, val width: Int = 0,
                        val confidence: Float = 0f, val mergedOcclusion: Boolean = false, val runs: List<IntArray> = emptyList())

data class FloatResult(val found: Boolean = false, val x: Float = 0f, val y: Float = 0f, val width: Int = 0, val height: Int = 0,
                       val area: Int = 0, val confidence: Float = 0f)

data class RewardResult(val itemReward: Boolean = false, val fishReward: Boolean = false, val dim: Float = 0f,
                        val confidence: Float = 0f, val medV: Float = 255f, val itemConf: Float = 0f, val fishConf: Float = 0f,
                        val textCenterFrac: Float = 0f, val textSym: Float = 0f, val bandFrac: Float = 0f, val bandFracFade: Float = 0f,
                        val aboveV: Float = 255f, val textFrac: Float = 0f, val iconBright: Float = 0f)

data class MultiplierResult(val value: Int? = null, val score: Float = 0f)

/** Everything the vision pipeline reports for one frame (mirrors afcore.FrameObservation). */
class FrameObservation(
    val t: Double,
    val btnState: String = "unknown", val btnConf: Float = 0f,
    val prompt: Boolean = false, val promptConf: Float = 0f,
    val bar: Boolean = false, val barLeft: Int = 0, val barRight: Int = 0,
    val floatFound: Boolean = false, val floatX: Float = 0f, val floatConf: Float = 0f,
    val yellowOk: Boolean = false, val yl: Int = 0, val yr: Int = 0, val yconf: Float = 0f,
    val flash: Float = 0f, val effectText: Boolean = false,
    val itemReward: Boolean = false, val itemConf: Float = 0f,
    val fishReward: Boolean = false, val fishConf: Float = 0f,
    val dim: Boolean = false, val medV: Float = 255f,
    val multiplier: Int? = null
) {
    fun copyAt(tNew: Double): FrameObservation = FrameObservation(
        tNew, btnState, btnConf, prompt, promptConf, bar, barLeft, barRight, floatFound, floatX, floatConf,
        yellowOk, yl, yr, yconf, flash, effectText, itemReward, itemConf, fishReward, fishConf, dim, medV, multiplier
    )
}

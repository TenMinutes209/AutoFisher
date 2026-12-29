package com.autofishing.vision

import org.opencv.core.Rect

/**
 * Pixel layout derived from params.json and the actual frame size (reference 1080x2400).
 * Mirrors tools/afvision.py Layout. Rect is an OpenCV Rect (x, y, width, height).
 */
class Layout(val W: Int, val H: Int, val p: Params) {
    val sx: Float = W / 1080f
    val sy: Float = H / 2400f

    private fun rect(x0: Double, y0: Double, x1: Double, y1: Double): Rect {
        val X0 = Math.round(x0 * W).toInt().coerceIn(0, W)
        val X1 = Math.round(x1 * W).toInt().coerceIn(0, W)
        val Y0 = Math.round(y0 * H).toInt().coerceIn(0, H)
        val Y1 = Math.round(y1 * H).toInt().coerceIn(0, H)
        return Rect(X0, Y0, (X1 - X0).coerceAtLeast(0), (Y1 - Y0).coerceAtLeast(0))
    }

    private fun l(key: String): Double = p.d("layout.$key", 0.0)

    fun buttonRoi(): Rect {
        val rx = l("buttonRadiusX") * 1.12
        val ry = l("buttonRadiusY") * 1.12
        return rect(l("buttonCenterX") - rx, l("buttonCenterY") - ry, l("buttonCenterX") + rx, l("buttonCenterY") + ry)
    }

    fun multiplierRoi(): Rect {
        val rx = l("multiplierRadiusX") * 1.15
        val ry = l("multiplierRadiusY") * 1.15
        return rect(l("multiplierCenterX") - rx, l("multiplierCenterY") - ry,
            l("multiplierCenterX") + rx, l("multiplierCenterY") + ry)
    }

    fun barRoi(): Rect = rect(l("barLeft") - 0.035, l("barOuterTop") - 0.012, l("barRight") + 0.035, l("barOuterBottom") + 0.012)

    fun barInner(): Rect = rect(l("barLeft"), l("barTop"), l("barRight"), l("barBottom"))

    fun floatSearch(): Rect = rect(
        l("barLeft") - l("floatSearchPadX"), l("barTop") - l("floatSearchPadTop"),
        l("barRight") + l("floatSearchPadX"), l("barBottom") + l("floatSearchPadBottom")
    )

    fun promptRoi(): Rect = rect(l("promptLeft"), l("promptTop"), l("promptRight"), l("promptBottom"))

    fun countdownRoi(): Rect = rect(l("promptLeft") + 0.03, l("countdownTop"), l("promptRight") - 0.03, l("countdownBottom"))

    fun itemTextRoi(): Rect = rect(l("itemTextLeft"), l("itemTextTop"), l("itemTextRight"), l("itemTextBottom"))

    /** Wide search band for the adaptive 奖励提示文字 yellow text cluster. */
    fun itemSearchRoi(): Rect = rect(
        p.d("layout.itemSearchLeft", 0.20), p.d("layout.itemSearchTop", 0.16),
        p.d("layout.itemSearchRight", 0.80), p.d("layout.itemSearchBottom", 0.34)
    )

    fun itemIconRoi(): Rect = rect(l("itemTextLeft"), l("itemIconTop"), l("itemTextRight"), l("itemIconBottom"))

    fun fishPanelRoi(): Rect = rect(0.05, l("fishPanelTop"), 0.95, l("fishPanelBottom"))

    fun fishAboveRoi(): Rect = rect(0.05, l("fishAboveTop"), 0.95, l("fishAboveBottom"))

    fun fishBelowRoi(): Rect = rect(0.05, l("fishBelowTop"), 0.95, l("fishBelowBottom"))

    fun buttonCenter(): Pair<Int, Int> =
        Pair(Math.round(l("buttonCenterX") * W).toInt(), Math.round(l("buttonCenterY") * H).toInt())

    fun multiplierCenter(): Pair<Int, Int> =
        Pair(Math.round(l("multiplierCenterX") * W).toInt(), Math.round(l("multiplierCenterY") * H).toInt())

    fun safeTapPoint(): Pair<Int, Int> =
        Pair(Math.round(l("safeTapX") * W).toInt(), Math.round(l("safeTapY") * H).toInt())

    fun buttonRectPx(): Rect {
        val (cx, cy) = buttonCenter()
        val rx = Math.round(l("buttonRadiusX") * 0.9 * W).toInt()
        val ry = Math.round(l("buttonRadiusY") * 0.9 * H).toInt()
        return Rect((cx - rx).coerceAtLeast(0), (cy - ry).coerceAtLeast(0), (2 * rx).coerceAtLeast(1), (2 * ry).coerceAtLeast(1))
    }

    fun barRectPx(): Rect {
        val x0 = l("barLeft") - 0.035
        val y0 = l("barOuterTop") - 0.012
        val x1 = l("barRight") + 0.035
        val y1 = l("barOuterBottom") + 0.012
        return rect(x0, y0, x1, y1)
    }
}

package com.autofishing.vision

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Scalar

/** Mirrors afvision.detect_button: green (idle) / grey (waiting) / purple (hook) button in the bottom button ROI. */
class IdleButtonDetector(private val p: Params, private val lay: Layout) {
    private val roi = lay.buttonRoi()
    private val th = p.f("detectors.buttonMinConf")
    private val greenR = p.range("hsv.greenButton")
    private val purpleR = p.range("hsv.purple")
    private val grey = p.obj("hsv.greyButton")
    private val greySMax = grey.optInt("sMax", 45)
    private val greyVMin = grey.optInt("vMin", 80)
    private val greyVMax = grey.optInt("vMax", 235)

    fun detect(hsv: Mat): ButtonResult {
        val sub = hsv.submat(roi)
        val area = (sub.rows() * sub.cols()).toFloat()
        if (area <= 0f) return ButtonResult("unknown")
        val m = Mat()
        HsvOps.inRange(sub, greenR, m)
        val green = Core.countNonZero(m).toFloat() / area
        HsvOps.inRange(sub, purpleR, m)
        val purple = Core.countNonZero(m).toFloat() / area
        // Python: cv2.inRange(roi, (0, 0, vMin), (179, sMax, vMax)) -> Scalar(H,S,V)
        Core.inRange(sub, Scalar(0.0, 0.0, greyVMin.toDouble()), Scalar(179.0, greySMax.toDouble(), greyVMax.toDouble()), m)
        val greyF = Core.countNonZero(m).toFloat() / area
        m.release()
        var state = "unknown"
        var conf = 0f
        if (green >= th && green >= purple && green >= greyF) {
            state = "green"; conf = green
        } else if (greyF >= th && greyF >= purple && greyF > green) {
            state = "grey"; conf = greyF
        } else if (purple >= th) {
            state = "purple"; conf = purple
        }
        return ButtonResult(state, green, greyF, purple, conf)
    }
}

/** Mirrors the grey part of afvision.detect_button: the waiting-for-bite button. */
class WaitingButtonDetector(private val idle: IdleButtonDetector) {
    fun detect(hsv: Mat): ButtonResult {
        val r = idle.detect(hsv)
        return if (r.state == "grey") r else ButtonResult("unknown", r.green, r.grey, r.purple, 0f)
    }
}

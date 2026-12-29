package com.autofishing.vision

import org.opencv.core.Rect
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Scalar

/** Mirrors afvision.detect_bite_prompt: purple rounded prompt box + yellow countdown + white text. */
class BitePromptDetector(private val p: Params, private val lay: Layout) {
    private val roi = lay.promptRoi()
    private val countdown = lay.countdownRoi()
    private val purpleR = p.range("hsv.purple")
    private val yellowR = p.range("hsv.barYellow")
    private val whiteR = p.range("hsv.white")
    private val minMedV = p.i("detectors.promptMinMedianV")
    private val purpleMin = p.f("detectors.promptPurpleMinFrac")
    private val yellowMin = p.f("detectors.promptYellowMinFrac")
    private val textMin = p.f("detectors.promptTextMinFrac")

    fun detect(hsv: Mat, medV: Float): PromptResult {
        if (medV < minMedV) return PromptResult(false)
        val sub = hsv.submat(roi)
        val area = (sub.rows() * sub.cols()).toFloat()
        val pm = Mat()
        HsvOps.inRange(sub, purpleR, pm)
        val labels = Mat(); val stats = Mat(); val centroids = Mat()
        val n = org.opencv.imgproc.Imgproc.connectedComponentsWithStats(pm, labels, stats, centroids, 8, org.opencv.core.CvType.CV_32S)
        var best = 0
        var bbox: Rect? = null
        if (n > 1) {
            val order = (1 until n).sortedByDescending { stats.get(it, 4)[0].toInt() }
            for (o in order.take(3)) {
                val x = stats.get(o, 0)[0].toInt(); val y = stats.get(o, 1)[0].toInt()
                val w = stats.get(o, 2)[0].toInt(); val h = stats.get(o, 3)[0].toInt(); val a = stats.get(o, 4)[0].toInt()
                if (w > 0.3 * (roi.width) && h > 0.25 * (roi.height)) {
                    best = a
                    bbox = Rect(x + roi.x, y + roi.y, w, h)
                    break
                }
            }
        }
        labels.release(); stats.release(); centroids.release(); pm.release()
        val purpleFrac = best / area
        // countdown yellow
        val csub = hsv.submat(countdown)
        val ym = Mat()
        HsvOps.inRange(csub, yellowR, ym)
        val yellowFrac = Core.countNonZero(ym).toFloat() / (csub.rows() * csub.cols() + 1e-6f)
        ym.release()
        // white text between the top of the prompt and the countdown
        val bx = bbox
        val tx0 = if (bx != null) bx.x + (0.05 * bx.width).toInt() else roi.x
        val tx1 = if (bx != null) bx.x + bx.width - (0.05 * bx.width).toInt() else roi.x + roi.width
        val ty0 = if (bx != null) bx.y + (0.10 * bx.height).toInt() else roi.y
        val ty1 = countdown.y
        var textFrac = 0f
        if (ty1 > ty0 && tx1 > tx0) {
            val w = tx1 - tx0
            val h = ty1 - ty0
            val trect = Rect(tx0.coerceIn(0, lay.W), ty0.coerceIn(0, lay.H), w.coerceAtLeast(0), h.coerceAtLeast(0))
            if (trect.width > 0 && trect.height > 0) {
                val tsub = hsv.submat(trect)
                val wm = Mat()
                HsvOps.inRange(tsub, whiteR, wm)
                textFrac = Core.countNonZero(wm).toFloat() / (tsub.rows() * tsub.cols() + 1e-6f)
                wm.release()
            }
        }
        val s1 = purpleFrac >= purpleMin
        val s2 = yellowFrac >= yellowMin
        val s3 = textFrac >= textMin
        var score = 0f
        if (s1) score += minOf(0.6f, 0.6f * purpleFrac / maxOf(purpleMin * 2.5f, 1e-6f))
        if (s2) score += minOf(0.25f, 0.25f * yellowFrac / maxOf(yellowMin * 3f, 1e-6f))
        if (s3) score += minOf(0.15f, 0.15f * textFrac / maxOf(textMin * 3f, 1e-6f))
        val present = s1 && (s2 || s3)
        if (!present) score = minOf(score, 0.3f)
        return PromptResult(present, purpleFrac, yellowFrac, textFrac, minOf(1f, score), bbox)
    }
}

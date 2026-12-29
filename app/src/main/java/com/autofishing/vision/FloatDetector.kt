package com.autofishing.vision

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Rect

/**
 * Mirrors afvision.detect_float: red/white vertical float near the bar. Red dual-range
 * connected components, size/aspect filters, must intersect the bar vertical band, scored by
 * area and closeness to the previous x. X is the red-body centroid (column projection).
 */
class FloatDetector(private val p: Params, private val lay: Layout) {
    private val whiteR = p.range("hsv.white")
    private val minArea = p.f("detectors.floatMinArea") * lay.sx * lay.sy
    private val maxW = p.f("detectors.floatMaxWidth") * lay.sx
    private val minH = p.f("detectors.floatMinHeight") * lay.sy
    private val minAspect = p.f("detectors.floatMinAspect")

    fun detect(hsv: Mat, bar: BarResult, prevX: Float? = null): FloatResult {
        if (!bar.present) return FloatResult()
        val fs = lay.floatSearch()
        val pad = (0.03f * lay.W).toInt()
        val x0 = Math.max(fs.x, bar.left - pad)
        val x1 = Math.min(fs.x + fs.width, bar.right + pad)
        val y0 = fs.y; val y1 = fs.y + fs.height
        if (x1 <= x0 || y1 <= y0) return FloatResult()
        val roi = hsv.submat(Rect(x0, y0, x1 - x0, y1 - y0))
        val rm = Mat()
        HsvOps.redMask(roi, p, rm)
        val labels = Mat(); val stats = Mat(); val centroids = Mat()
        val n = org.opencv.imgproc.Imgproc.connectedComponentsWithStats(rm, labels, stats, centroids, 8, org.opencv.core.CvType.CV_32S)
        val cy0 = (bar.centerY - y0).toDouble()
        var bestScore = -1.0; var bestIdx = -1
        for (i in 1 until n) {
            val x = stats.get(i, 0)[0].toInt(); val y = stats.get(i, 1)[0].toInt()
            val w = stats.get(i, 2)[0].toInt(); val h = stats.get(i, 3)[0].toInt(); val a = stats.get(i, 4)[0].toInt()
            if (a < minArea || w > maxW || h < minH) continue
            if (h < minAspect * w) continue
            val cxi = x + w / 2.0
            if (!(y <= cy0 + 12 && y + h >= cy0 - 12)) continue
            var score = a.toDouble()
            if (prevX != null) score /= (1.0 + Math.abs(cxi + x0 - prevX) / 60.0)
            if (score > bestScore) { bestScore = score; bestIdx = i }
        }
        if (bestIdx < 0) { rm.release(); labels.release(); stats.release(); centroids.release(); return FloatResult() }
        val x = stats.get(bestIdx, 0)[0].toInt(); val y = stats.get(bestIdx, 1)[0].toInt()
        val w = stats.get(bestIdx, 2)[0].toInt(); val h = stats.get(bestIdx, 3)[0].toInt(); val a = stats.get(bestIdx, 4)[0].toInt()
        // centroid x of the red body (column projection of the component mask)
        val compRect = Rect(x, y, w, h)
        val comp = Mat()
        Core.compare(labels.submat(compRect), org.opencv.core.Scalar(bestIdx.toDouble()), comp, Core.CMP_EQ)
        val counts = HsvOps.colCounts(comp)
        comp.release()
        var sw = 0.0; var swx = 0.0
        for (c in 0 until w) { sw += counts[c]; swx += counts[c] * (c + x).toDouble() }
        val cx = (if (sw > 0) swx / sw else (x + w / 2.0)) + x0
        // white outline presence left/right of the red body inside the bar rows
        val wy0 = Math.max(0, bar.top - y0); val wy1 = Math.min(roi.rows(), bar.bottom - y0 + 1)
        var whiteOk = false
        if (wy1 > wy0) {
            val wm = Mat()
            HsvOps.inRange(roi.submat(Rect(0, wy0, roi.cols(), wy1 - wy0)), whiteR, wm)
            val lx0 = Math.max(0, x - 14)
            val rx1 = Math.min(roi.cols(), x + w + 14)
            val lw = if (x > 0 && x > lx0) Core.countNonZero(wm.submat(Rect(lx0, 0, x - lx0, wm.rows()))) else 0
            val rw = if (x + w < roi.cols() && rx1 > x + w) Core.countNonZero(wm.submat(Rect(x + w, 0, rx1 - (x + w), wm.rows()))) else 0
            whiteOk = (lw + rw) >= 30
            wm.release()
        }
        rm.release(); labels.release(); stats.release(); centroids.release()
        var conf = 0.55f + 0.25f * (if (whiteOk) 1f else 0f) + 0.2f * minOf(1f, a / 900f)
        if (!whiteOk) conf *= 0.75f
        return FloatResult(true, cx.toFloat(), (y + h / 2.0 + y0).toFloat(), w, h, a, minOf(1f, conf))
    }
}

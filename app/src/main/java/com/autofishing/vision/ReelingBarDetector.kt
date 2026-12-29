package com.autofishing.vision

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Scalar

/**
 * Mirrors afvision.detect_bar: the reeling bar is a rounded capsule whose top and bottom
 * inner border rows are long white runs (interrupted only by the float, hence the gap
 * tolerance). Two row clusters (top/bottom border) -> bar left/right/top/bottom.
 */
class ReelingBarDetector(private val p: Params, private val lay: Layout) {
    private val roi = lay.barRoi()
    private val whiteR = p.range("hsv.white")
    private val gap = Math.round(p.f("detectors.barGapPx") * lay.sx)
    private val rowMinCov = p.f("detectors.barRowMinCov")
    private val minH = Math.round(p.f("detectors.barMinHeightPx") * lay.sy)
    private val maxH = Math.round(p.f("detectors.barMaxHeightPx") * lay.sy)
    private val minW = Math.round(p.f("detectors.barMinWidthPx") * lay.sx)
    private val centerTol = p.f("detectors.barCenterTolFrac") * lay.H
    private val barCenterY = p.f("layout.barCenterY") * lay.H
    // blur-tolerant fallback (whole-screen MediaProjection frames can be soft/blurred on
    // some devices, destroying the thin white border; the yellow zone + navy body survive)
    private val yellowR = p.range("hsv.barYellow")
    private val navyBlurR = p.range("hsv.barNavyBlur")
    private val blurMinW = Math.round(p.d("detectors.barBlurYellowMinWidthPx", 60.0) * lay.sx)
    private val blurMinH = Math.round(p.d("detectors.barBlurYellowMinHeightPx", 16.0) * lay.sy)
    private val blurMaxH = Math.round(p.d("detectors.barBlurYellowMaxHeightPx", 60.0) * lay.sy)
    private val blurDensMin = p.d("detectors.barBlurYellowDensityMin", 0.55).toFloat()
    private val blurCenterFactor = p.d("detectors.barBlurCenterTolFactor", 1.2).toFloat()
    private val blurNavyMin = p.d("detectors.barBlurNavyMinFrac", 0.12).toFloat()

    private fun longestRunGap(flags: BooleanArray, maxGap: Int): IntArray {
        var first = -1
        for (i in flags.indices) if (flags[i]) { first = i; break }
        if (first < 0) return intArrayOf(0, -1, 0)
        var bestS = first; var bestE = first
        var start = first; var prev = first
        for (c in first + 1 until flags.size) {
            if (!flags[c]) continue
            if (c - prev > maxGap + 1) {
                if (prev - start > bestE - bestS) { bestS = start; bestE = prev }
                start = c
            }
            prev = c
        }
        if (prev - start > bestE - bestS) { bestS = start; bestE = prev }
        return intArrayOf(bestS, bestE, bestE - bestS + 1)
    }

    fun detect(hsv: Mat): BarResult {
        val primary = detectPrimary(hsv)
        if (primary.present) return primary
        return detectBlurred(hsv)
    }

    private fun detectPrimary(hsv: Mat): BarResult {
        val sub = hsv.submat(roi)
        val H = sub.rows(); val Wd = sub.cols()
        if (H < 10 || Wd < 50) return BarResult(false)
        val white = Mat()
        HsvOps.inRange(sub, whiteR, white)
        val buf = ByteArray(Wd)
        val rowCov = FloatArray(H)
        val rowA = IntArray(H) { -1 }
        val rowB = IntArray(H) { -1 }
        val flags = BooleanArray(Wd)
        for (r in 0 until H) {
            white.get(r, 0, buf)
            for (c in 0 until Wd) flags[c] = (buf[c].toInt() and 0xFF) != 0
            val run = longestRunGap(flags, gap)
            if (run[1] >= run[0]) {
                rowCov[r] = (run[1] - run[0] + 1).toFloat() / Wd
                rowA[r] = run[0]; rowB[r] = run[1]
            }
        }
        white.release()
        val rows = (0 until H).filter { rowCov[it] >= rowMinCov }
        if (rows.size < 4) return BarResult(false)
        // split into clusters where gap between consecutive rows > 3
        val clusters = ArrayList<IntArray>()
        var cs = 0
        for (i in 1..rows.size) {
            if (i == rows.size || rows[i] - rows[i - 1] > 3) {
                clusters.add(rows.subList(cs, i).toIntArray())
                cs = i
            }
        }
        if (clusters.size < 2) return BarResult(false)
        val topC = clusters[0]
        val botC = clusters[clusters.size - 1]
        val top = topC[0]; val bottom = botC[botC.size - 1]
        val innerH = botC[0] - topC[topC.size - 1] - 1
        if (innerH < minH || innerH > maxH) return BarResult(false)
        if (topC.size > 12 || botC.size > 12) return BarResult(false)
        val borderRows = topC + botC
        val aVals = borderRows.map { rowA[it] }.sorted()
        val bVals = borderRows.map { rowB[it] }.sorted()
        val left = aVals[aVals.size / 2]
        val right = bVals[bVals.size / 2]
        val width = right - left + 1
        if (width < minW) return BarResult(false)
        val centerYAbs = (top + bottom) / 2.0 + roi.y
        if (Math.abs(centerYAbs - barCenterY) > centerTol) return BarResult(false)
        var conf = 0.40f
        conf += 0.20f * minOf(1f, innerH / (34f * lay.sy))
        conf += 0.20f * minOf(1f, width / (520f * lay.sx))
        conf += 0.10f * minOf(1f, (topC.size + botC.size) / 6f)
        conf += 0.10f * minOf(1f, borderRows.map { rowCov[it] }.average().toFloat() / 0.85f)
        return BarResult(true, left + roi.x, right + roi.x, top + roi.y, bottom + roi.y,
            Math.round(centerYAbs).toInt(), minOf(1f, conf))
    }

    /**
     * Blur-tolerant bar detection: finds the yellow target zone inside the bar ROI and
     * validates vertical alignment (bar center) + surrounding navy capsule pixels.
     * Returns bar bounds from the calibrated inner-bar layout.
     */
    private fun detectBlurred(hsv: Mat): BarResult {
        val sub = hsv.submat(roi)
        val H = sub.rows(); val Wd = sub.cols()
        if (H < 10 || Wd < 50) return BarResult(false)
        val m = Mat()
        HsvOps.inRange(sub, yellowR, m)
        val colCnt = HsvOps.colCounts(m)
        val rowCnt = HsvOps.rowCounts(m)
        var bx0 = -1; var bx1 = -1
        for (c in 0 until Wd) if (colCnt[c] >= 2) { if (bx0 < 0) bx0 = c; bx1 = c }
        var ry0 = -1; var ry1 = -1
        for (r in 0 until H) if (rowCnt[r] >= 6) { if (ry0 < 0) ry0 = r; ry1 = r }
        if (bx0 < 0 || ry0 < 0) { m.release(); return BarResult(false) }
        val bw = bx1 - bx0 + 1; val bh = ry1 - ry0 + 1
        if (bw < blurMinW || bh < blurMinH || bh > blurMaxH) { m.release(); return BarResult(false) }
        val ySub = m.submat(org.opencv.core.Rect(bx0, ry0, bw, bh))
        val n = Core.countNonZero(ySub)
        ySub.release(); m.release()
        val dens = n.toFloat() / (bw * bh).toFloat()
        if (dens < blurDensMin) return BarResult(false)
        val centerYAbs = (ry0 + ry1) / 2.0 + roi.y
        if (Math.abs(centerYAbs - barCenterY) > centerTol * blurCenterFactor) return BarResult(false)
        // navy capsule pixels in the rows around the yellow zone
        val bandY0 = Math.max(0, ry0 - 3); val bandY1 = Math.min(H, ry1 + 4)
        val band = sub.submat(org.opencv.core.Rect(0, bandY0, Wd, bandY1 - bandY0))
        val nm = Mat(); HsvOps.inRange(band, navyBlurR, nm)
        val navyFrac = Core.countNonZero(nm).toFloat() / (band.rows() * band.cols()).toFloat()
        nm.release()
        if (navyFrac < blurNavyMin) return BarResult(false)
        val bi = lay.barInner()
        val conf = minOf(1f, 0.55f + 0.25f * minOf(1f, dens / 0.8f) + 0.20f * minOf(1f, navyFrac / 0.4f))
        return BarResult(true, bi.x, bi.x + bi.width, bi.y, bi.y + bi.height,
            Math.round(centerYAbs).toInt(), conf)
    }
}

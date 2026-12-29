package com.autofishing.vision

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Rect

/**
 * Mirrors afvision.detect_yellow_zone: column projection of the yellow mask inside the bar,
 * run extraction, tiny-break merge, float-occlusion gap merge (red pixels / float x in the gap),
 * and boundary repair from the previous estimate when the float covers a zone edge.
 */
class YellowZoneDetector(private val p: Params, private val lay: Layout) {
    private val yellowR = p.range("hsv.barYellow")
    private val colFrac = p.f("detectors.yellowColFrac")
    private val breakMerge = p.i("detectors.yellowBreakMergePx")
    private val gapMerge = p.i("detectors.yellowGapMergePx")
    private val minWidth = Math.round(p.f("detectors.yellowMinWidthPx") * lay.sx)

    fun detect(hsv: Mat, bar: BarResult, floatX: Float?, floatW: Float = 60f, prev: YellowResult? = null): YellowResult {
        if (!bar.present) return YellowResult()
        val y0 = bar.top + 3
        val y1 = bar.bottom - 2
        val x0 = bar.left + 2
        val x1 = bar.right - 1
        if (y1 - y0 < 6 || x1 - x0 < 20) return YellowResult()
        val roiRect = Rect(x0, y0, x1 - x0, y1 - y0)
        val roi = hsv.submat(roiRect)
        val bh = roi.rows()
        val ym = Mat()
        HsvOps.inRange(roi, yellowR, ym)
        val need = Math.max(2, Math.round(colFrac * bh))
        val counts = HsvOps.colCounts(ym)
        val runsRaw = ArrayList<IntArray>()
        var start = -1; var prevC = -1
        for (c in counts.indices) {
            if (counts[c] >= need) {
                if (start < 0) start = c else if (c - prevC > 1) { runsRaw.add(intArrayOf(start, prevC)); start = c }
                prevC = c
            }
        }
        if (start >= 0) runsRaw.add(intArrayOf(start, prevC))
        if (runsRaw.isEmpty()) { ym.release(); return YellowResult() }
        // merge tiny breaks
        val merged = ArrayList<IntArray>()
        merged.add(intArrayOf(runsRaw[0][0], runsRaw[0][1]))
        for (i in 1 until runsRaw.size) {
            val r = runsRaw[i]
            if (r[0] - merged[merged.size - 1][1] <= breakMerge) merged[merged.size - 1][1] = r[1]
            else merged.add(intArrayOf(r[0], r[1]))
        }
        var runs = merged.filter { it[1] - it[0] >= 2 }.map { intArrayOf(it[0] + x0, it[1] + x0) }.toMutableList()
        if (runs.isEmpty()) { ym.release(); return YellowResult() }

        // red evidence inside the band (occlusion merge)
        val bandX0 = Math.max(0, bar.left - 2)
        val bandX1 = Math.min(hsv.cols(), bar.right + 2)
        val bandY0 = bar.top + 1
        val bandY1 = bar.bottom
        var redCols: IntArray? = null
        if (bandX1 > bandX0 && bandY1 > bandY0) {
            val band = hsv.submat(Rect(bandX0, bandY0, bandX1 - bandX0, bandY1 - bandY0))
            val rmx = Mat()
            HsvOps.redMask(band, p, rmx)
            val rc = HsvOps.colCounts(rmx)
            val th = Math.max(3, (0.15 * (bar.bottom - bar.top)).toInt())
            redCols = rc.indices.filter { rc[it] >= th }.map { it + bandX0 }.toIntArray()
            rmx.release()
        }

        fun gapHasFloat(gapL: Int, gapR: Int): Boolean {
            val rc = redCols
            if (rc != null && rc.isNotEmpty()) {
                var cnt = 0
                for (c in rc) if (c > gapL && c < gapR) cnt++
                if (cnt >= 6) return true
            }
            if (floatX != null && floatX >= gapL - 4 && floatX <= gapR + 4) return true
            return false
        }

        var mergedOcc = false
        var changed = true
        while (changed && runs.size > 1) {
            changed = false
            for (i in 0 until runs.size - 1) {
                val gapL = runs[i][1]; val gapR = runs[i + 1][0]
                val gap = gapR - gapL
                if (gap <= gapMerge && gapHasFloat(gapL, gapR)) {
                    runs[i][1] = runs[i + 1][1]
                    runs.removeAt(i + 1)
                    mergedOcc = true; changed = true
                    break
                }
            }
        }

        // edge repair from previous estimate when the float covers a boundary
        if (prev != null && prev.width >= minWidth && floatX != null) {
            val half = floatW * 0.5f + 8f
            val fx0 = floatX - half; val fx1 = floatX + half
            for (r in runs) {
                if (prev.left < r[0] && prev.left >= fx0 - 6 && r[0] <= fx1 + 6 && (r[0] - prev.left) <= floatW + 24) {
                    r[0] = prev.left; mergedOcc = true
                }
                if (prev.right > r[1] && prev.right <= fx1 + 6 && r[1] >= fx0 - 6 && (prev.right - r[1]) <= floatW + 24) {
                    r[1] = prev.right; mergedOcc = true
                }
            }
        }

        var best = runs[0]
        for (r in runs) if (r[1] - r[0] > best[1] - best[0]) best = r
        val L = best[0]; val R = best[1]
        val width = R - L
        val bandHTotal = Math.max(1, bar.bottom - bar.top - 3)
        // fill = yellow pixel count inside [L,R] / (bandH * width)
        val c0 = Math.max(0, L - x0); val c1 = Math.min(ym.cols(), R - x0 + 1)
        var ycount = 0
        if (c1 > c0) {
            val subM = ym.submat(Rect(c0, 0, c1 - c0, ym.rows()))
            ycount = Core.countNonZero(subM)
            subM.release()
        }
        ym.release()
        val fill = ycount.toFloat() / Math.max(1f, bandHTotal.toFloat() * Math.max(1, width))
        var conf = 0.35f * minOf(1f, width / (60f * lay.sx)) + 0.65f * minOf(1f, fill / 0.75f)
        if (width < minWidth) return YellowResult(L, R, (L + R) / 2, width, conf * 0.5f, mergedOcc, runs)
        return YellowResult(L, R, (L + R) / 2, width, minOf(1f, conf), mergedOcc, runs)
    }
}

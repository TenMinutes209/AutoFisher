package com.autofishing.vision

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Rect
import org.opencv.core.Scalar

/**
 * Mirrors afvision.detect_rewards (adaptive version):
 * - item reward: dim screen + adaptive yellow 奖励提示文字 text cluster found in a wide
 *   search band (position tolerant across devices/game versions) + bright item icon.
 * - fish reward: dim background + bright saturated horizontal panel band; strong band
 *   takes priority over the text cluster so fish settlements with gold text stay fish.
 * Old fixed ROI text metrics are kept only for diagnostics/telemetry.
 */
class RewardDetector(private val p: Params, private val lay: Layout) {
    private val yellowTextR = p.range("hsv.rewardTextYellow")
    private val dimMedianV = p.f("detectors.dimMedianV")
    private val bandMinV = p.f("detectors.fishBandMinV")
    private val bandMinS = p.f("detectors.fishBandMinS")
    private val bandMinFrac = p.f("detectors.fishBandMinFrac")
    private val bandMinVFade = p.f("detectors.fishBandMinVFade")
    private val bandMinSFade = p.f("detectors.fishBandMinSFade")
    private val bandFadeFrac = p.f("detectors.fishBandFadeFrac")
    private val textRoi = lay.itemTextRoi()
    private val searchRoi = lay.itemSearchRoi()
    private val iconRoi = lay.itemIconRoi()
    private val panelRoi = lay.fishPanelRoi()
    private val aboveRoi = lay.fishAboveRoi()

    // adaptive 奖励提示文字 cluster parameters
    private val itemMinPixels = p.i("detectors.itemTextMinPixels", 2500)
    private val itemStrongPixels = p.i("detectors.itemTextStrongPixels", 7000)
    private val itemDensityMin = p.f("detectors.itemTextDensityMin")
    private val itemWidthMin = p.i("detectors.itemTextWidthMinPx", 280)
    private val itemWidthMax = p.i("detectors.itemTextWidthMaxPx", 600)
    private val itemHeightMin = p.i("detectors.itemTextHeightMinPx", 40)
    private val itemHeightMax = p.i("detectors.itemTextHeightMaxPx", 180)
    private val itemCenterTol = p.f("detectors.itemTextCenterTolPx")
    private val rowMinPixelsFrac = p.f("detectors.itemRowMinPixelsFrac")

    fun detect(hsv: Mat): RewardResult {
        val medV = HsvOps.medianV(hsv)
        // above-area median V (background visible above reward), Python stride 4
        val aboveV: Float
        run {
            val sub = hsv.submat(aboveRoi)
            val v = Mat(); Core.extractChannel(sub, v, 2)
            val w = v.cols(); val h = v.rows()
            val vals = ArrayList<Int>()
            val buf = ByteArray(w)
            var y = 0
            while (y < h) {
                v.get(y, 0, buf)
                var x = 0
                while (x < w) { vals.add(buf[x].toInt() and 0xFF); x += 4 }
                y += 4
            }
            v.release()
            aboveV = median(vals)
        }
        val dim = 1f - minOf(1f, medV / 200f)

        // --- old fixed-ROI yellow fraction (telemetry only) ---
        val tsub = hsv.submat(textRoi)
        val tm = Mat(); HsvOps.inRange(tsub, yellowTextR, tm)
        val textFracOld = Core.countNonZero(tm).toFloat() / (tsub.rows() * tsub.cols()).coerceAtLeast(1)
        tm.release()

        // --- icon brightness ---
        val isub = hsv.submat(iconRoi)
        val iv = Mat(); Core.extractChannel(isub, iv, 2)
        val iconBright: Float
        run {
            val w = iv.cols(); val h = iv.rows()
            val step = Math.max(1, Math.min(w, h) / 60)
            val buf = ByteArray(w)
            var cnt = 0; var tot = 0
            var y = 0
            while (y < h) {
                iv.get(y, 0, buf)
                var x = 0
                while (x < w) { tot++; if ((buf[x].toInt() and 0xFF) > 150) cnt++; x += step }
                y += step
            }
            iconBright = if (tot > 0) cnt.toFloat() / tot else 0f
        }
        iv.release()

        // --- fish reward: bright saturated horizontal band in the panel ROI ---
        val band = hsv.submat(panelRoi)
        val bw = band.cols(); val bh = band.rows()
        val bstep = if (bh > 200) 4 else 1
        val nRows = bh / bstep
        val rowV = FloatArray(nRows)
        val rowS = FloatArray(nRows)
        val buf3 = ByteArray(bw * 3)
        var ri = 0
        while (ri < nRows) {
            val y = ri * bstep
            band.get(y, 0, buf3)
            val vs = ArrayList<Int>(); val ss = ArrayList<Int>()
            var x = 0
            while (x < bw) {
                ss.add(buf3[x * 3 + 1].toInt() and 0xFF)
                vs.add(buf3[x * 3 + 2].toInt() and 0xFF)
                x += bstep
            }
            rowV[ri] = median(vs); rowS[ri] = median(ss)
            ri++
        }
        var brightRows = 0; var midRows = 0
        for (k in 0 until ri) {
            if (rowV[k] >= bandMinV && rowS[k] >= bandMinS) brightRows++
            if (rowV[k] >= bandMinVFade && rowS[k] >= bandMinSFade) midRows++
        }
        val frac = if (ri > 0) brightRows.toFloat() / ri else 0f
        val fracFade = if (ri > 0) midRows.toFloat() / ri else 0f

        // --- adaptive 奖励提示文字 text cluster in a wide vertical band ---
        var bestN = 0
        var bestDens = 0f
        val sw = searchRoi.width; val sh = searchRoi.height
        if (sw > 10 && sh > 10) {
            val sSub = hsv.submat(searchRoi)
            val sm = Mat(); HsvOps.inRange(sSub, yellowTextR, sm)
            val rowCnt = HsvOps.rowCounts(sm)
            val rowTh = Math.max(4, (rowMinPixelsFrac * sw).toInt())
            val qrows = ArrayList<Int>()
            for (r in 0 until sh) if (rowCnt[r] > rowTh) qrows.add(r)
            var gi = 0
            while (gi < qrows.size) {
                var gj = gi
                while (gj + 1 < qrows.size && qrows[gj + 1] - qrows[gj] <= 4) gj++
                val a = qrows[gi]; val b = qrows[gj]; val ch = b - a + 1
                if (ch >= itemHeightMin && ch <= itemHeightMax) {
                    val subM = sm.submat(Rect(0, a, sw, ch))
                    val colCnt = HsvOps.colCounts(subM)
                    var bx0 = -1; var bx1 = -1; var n = 0
                    for (c in 0 until sw) {
                        val v = colCnt[c]
                        if (v > 0) { if (bx0 < 0) bx0 = c; bx1 = c; n += v }
                    }
                    subM.release()
                    if (bx0 >= 0) {
                        val cw = bx1 - bx0 + 1
                        val center = (bx0 + bx1) / 2.0 + searchRoi.x
                        val dens = n.toFloat() / (cw * ch).toFloat()
                        if (cw >= itemWidthMin && cw <= itemWidthMax &&
                            Math.abs(center - lay.W / 2.0) <= itemCenterTol &&
                            n >= itemMinPixels && dens >= itemDensityMin) {
                            if (n > bestN) { bestN = n; bestDens = dens }
                        }
                    }
                }
                gi = gj + 1
            }
            sm.release()
        }
        val textOk = bestN > 0
        val textHit = textOk && bestN >= itemStrongPixels
        val textSym = if (textOk) 1f else 0f

        // fish: a strong bright band wins over the text cluster; a fading band needs no text
        val fish = aboveV <= dimMedianV &&
            (frac >= bandMinFrac || (fracFade >= bandFadeFrac && !textOk))
        var fishConf = 0f
        if (fish) fishConf = minOf(1f, 0.45f + Math.max(frac, fracFade) * 0.55f)

        var item = ((medV <= dimMedianV && textOk) || (textHit && medV <= 200f)) && !fish
        var itemConf = 0f
        if (item) {
            itemConf = minOf(1f, 0.5f + bestDens / (itemDensityMin * 4f) * 0.3f + iconBright * 0.4f)
        }
        if (fish) { item = false; itemConf = 0f }
        return RewardResult(item, fish, dim, Math.max(itemConf, fishConf), medV, itemConf, fishConf,
            bestDens, textSym, frac, fracFade, aboveV, textFracOld, iconBright)
    }

    private fun median(list: ArrayList<Int>): Float {
        if (list.isEmpty()) return 0f
        val a = list.toIntArray(); java.util.Arrays.sort(a)
        val n = a.size
        return if (n % 2 == 1) a[n / 2].toFloat() else (a[n / 2 - 1] + a[n / 2]) * 0.5f
    }
}

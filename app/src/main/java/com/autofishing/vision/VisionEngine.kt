package com.autofishing.vision

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc

/**
 * Per-frame vision pipeline. Mirrors tools/afreplay.VisionPipeline: converts the RGBA
 * frame to HSV once, runs the detectors, keeps the round-local yellow-zone smoothing state.
 * All Mats are owned by the engine; call [release] when done.
 */
class VisionEngine(val p: Params, val W: Int, val H: Int) {
    val lay = Layout(W, H, p)
    private val idleButton = IdleButtonDetector(p, lay)
    private val promptDet = BitePromptDetector(p, lay)
    private val rewardDet = RewardDetector(p, lay)
    private val barDet = ReelingBarDetector(p, lay)
    private val floatDet = FloatDetector(p, lay)
    private val yellowDet = YellowZoneDetector(p, lay)
    val store: TemplateStore? = null
    private val multiplierDet: MultiplierDetector? = null

    // last button HSV fractions (diagnostics only)
    @Volatile var lastBtnGreen: Float = 0f; private set
    @Volatile var lastBtnGrey: Float = 0f; private set
    @Volatile var lastBtnPurple: Float = 0f; private set

    // reusable buffers
    private var hsv: Mat? = null
    private var rgb: Mat? = null
    private var mask: Mat? = null
    private var prevYellow: YellowResult? = null
    private var prevFloatX: Float? = null
    private var prevBarPresent = false
    private val minMedV = p.i("detectors.promptMinMedianV")

    /** frame: RGBA 8UC4 Mat at W x H (from ImageReader) */
    fun observeRgba(frameRgba: Mat, t: Double): FrameObservation {
        val hsvMat = ensureHsv(frameRgba)
        return observeHsv(hsvMat, t)
    }

    private fun ensureHsv(frameRgba: Mat): Mat {
        var rgbM = rgb
        if (rgbM == null || rgbM.rows() != H || rgbM.cols() != W) { rgbM?.release(); rgbM = Mat(H, W, org.opencv.core.CvType.CV_8UC3) }
        rgb = rgbM
        Imgproc.cvtColor(frameRgba, rgbM, Imgproc.COLOR_RGBA2RGB)
        var h = hsv
        if (h == null || h.rows() != H || h.cols() != W) { h?.release(); h = Mat(H, W, org.opencv.core.CvType.CV_8UC3) }
        hsv = h
        Imgproc.cvtColor(rgbM, h, Imgproc.COLOR_RGB2HSV)
        return h
    }

    fun resetRound() {
        prevYellow = null
        prevFloatX = null
    }

    fun observeHsv(hsvMat: Mat, t: Double): FrameObservation {
        val btn = idleButton.detect(hsvMat)
        lastBtnGreen = btn.green; lastBtnGrey = btn.grey; lastBtnPurple = btn.purple
        val pr = promptDet.detect(hsvMat, HsvOps.medianV(hsvMat))
        val rw = rewardDet.detect(hsvMat)
        val medV = rw.medV
        val bar = if (medV >= minMedV) barDet.detect(hsvMat) else BarResult(false)
        var flash = 0f
        val fl: FloatResult
        val yz: YellowResult
        if (bar.present) {
            flash = barFlashFrac(hsvMat)
            fl = floatDet.detect(hsvMat, bar, prevFloatX)
            val prev = if (prevBarPresent) prevYellow else null
            yz = yellowDet.detect(hsvMat, bar, if (fl.found) fl.x else null, prev = prev)
            if (yz.width >= Math.round(p.f("detectors.yellowMinWidthPx") * lay.sx)) {
                if (prev != null && Math.abs(yz.left - prev.left) <= 24 && Math.abs(yz.right - prev.right) <= 24) {
                    val l = Math.round(0.6f * prev.left + 0.4f * yz.left)
                    val r = Math.round(0.6f * prev.right + 0.4f * yz.right)
                    val sm = YellowResult(l, r, (l + r) / 2, r - l, yz.confidence, yz.mergedOcclusion, yz.runs)
                    prevYellow = sm
                } else {
                    prevYellow = yz
                }
            }
            prevBarPresent = true
        } else {
            fl = FloatResult()
            yz = YellowResult()
            prevBarPresent = false
            prevYellow = null
            prevFloatX = null
        }
        if (fl.found) prevFloatX = fl.x
        val yellowOk = yz.width > 0 && yz.confidence >= 0.5f
        return FrameObservation(
            t = t,
            btnState = btn.state, btnConf = btn.confidence,
            prompt = pr.present, promptConf = pr.confidence,
            bar = bar.present, barLeft = bar.left, barRight = bar.right,
            floatFound = fl.found, floatX = fl.x, floatConf = fl.confidence,
            yellowOk = yellowOk, yl = yz.left, yr = yz.right, yconf = yz.confidence,
            flash = flash, effectText = false,
            itemReward = rw.itemReward, itemConf = rw.itemConf,
            fishReward = rw.fishReward, fishConf = rw.fishConf,
            dim = medV < p.f("detectors.dimMedianV"), medV = medV,
            multiplier = null
        )
    }

    /** White fraction in the bar ROI: success effect flash (normal ~0.08, effect 0.25-0.52). */
    fun barFlashFrac(hsvMat: Mat): Float {
        val r = lay.barRoi()
        val sub = hsvMat.submat(r)
        val m = mask ?: Mat().also { mask = it }
        if (m.rows() != sub.rows() || m.cols() != sub.cols() || m.type() != org.opencv.core.CvType.CV_8UC1) {
            m.release(); m.create(sub.rows(), sub.cols(), org.opencv.core.CvType.CV_8UC1)
        }
        Core.inRange(sub, org.opencv.core.Scalar(0.0, 0.0, 190.0), org.opencv.core.Scalar(179.0, 60.0, 255.0), m)
        return Core.countNonZero(m).toFloat() / (sub.rows() * sub.cols()).toFloat()
    }

    fun release() {
        hsv?.release(); rgb?.release(); mask?.release()
        hsv = null; rgb = null; mask = null
    }
}

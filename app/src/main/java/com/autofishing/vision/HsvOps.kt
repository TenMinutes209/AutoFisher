package com.autofishing.vision

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Scalar

/** HSV helpers shared by all detectors (OpenCV H:0-179, S/V:0-255). */
object HsvOps {

    /**
     * Core.inRange with a range array in params order [hMin, hMax, sMin, sMax, vMin, vMax].
     * OpenCV Scalar order for 3-channel Mats is (B/G/R-like channel order) = (H, S, V) here:
     * Scalar(ch0, ch1, ch2) = Scalar(H, S, V).
     */
    fun inRange(hsv: Mat, r: IntArray, dst: Mat = Mat()) {
        Core.inRange(hsv, Scalar(r[0].toDouble(), r[2].toDouble(), r[4].toDouble()),
            Scalar(r[1].toDouble(), r[3].toDouble(), r[5].toDouble()), dst)
    }

    fun redMask(hsv: Mat, p: Params, dst: Mat = Mat()) {
        val a = Mat()
        val b = Mat()
        inRange(hsv, p.range("hsv.red1"), a)
        inRange(hsv, p.range("hsv.red2"), b)
        Core.bitwise_or(a, b, dst)
        a.release(); b.release()
    }

    /** Fraction of non-zero pixels in a mask. */
    fun frac(mask: Mat): Float = Core.countNonZero(mask).toFloat() / (mask.rows() * mask.cols()).coerceAtLeast(1)

    /**
     * Median V of a coarse sub-sampled grid of the HSV image. The Python reference uses
     * hsv[::step, ::step, 2] (every step-th row/col); we reproduce that with a ROI
     * submatrix built from an index grid via remap-free NEAREST resize on the V channel
     * only when the frame is large (median is stable either way).
     */
    fun medianV(hsv: Mat, stepOverride: Int = 0): Float {
        val H = hsv.rows()
        val step = if (stepOverride > 0) stepOverride else Math.max(1, H / 60)
        val rows = (H + step - 1) / step
        val cols = (hsv.cols() + step - 1) / step
        val v = Mat()
        Core.extractChannel(hsv, v, 2)
        val small = Mat()
        org.opencv.imgproc.Imgproc.resize(v, small, org.opencv.core.Size(cols.toDouble(), rows.toDouble()), 0.0, 0.0,
            org.opencv.imgproc.Imgproc.INTER_NEAREST)
        val n = small.rows() * small.cols()
        val buf = ByteArray(n)
        small.get(0, 0, buf)
        v.release(); small.release()
        val ints = IntArray(n) { buf[it].toInt() and 0xFF }
        java.util.Arrays.sort(ints)
        return if (n % 2 == 1) ints[n / 2].toFloat() else (ints[n / 2 - 1] + ints[n / 2]) * 0.5f
    }

    /**
     * Count of non-zero pixels per column of a CV_8U mask (0/255 values).
     * Core.reduce(REDUCE_SUM) sums pixel VALUES, so divide by 255 to get real counts
     * (matches Python numpy count_nonzero(axis=0)).
     */
    fun colCounts(mask: Mat): IntArray {
        val cols = mask.cols()
        val dst = Mat()
        Core.reduce(mask, dst, 0, Core.REDUCE_SUM, org.opencv.core.CvType.CV_32S)
        val out = IntArray(cols)
        dst.get(0, 0, out)
        dst.release()
        for (i in out.indices) out[i] = (out[i] + 127) / 255
        return out
    }

    fun rowCounts(mask: Mat): IntArray {
        val rows = mask.rows()
        val dst = Mat()
        Core.reduce(mask, dst, 1, Core.REDUCE_SUM, org.opencv.core.CvType.CV_32S)
        val out = IntArray(rows)
        dst.get(0, 0, out)
        dst.release()
        for (i in out.indices) out[i] = (out[i] + 127) / 255
        return out
    }
}

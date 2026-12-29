package com.autofishing.vision

import android.content.res.AssetManager
import org.json.JSONObject
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/** NCC template matching (TM_CCOEFF_NORMED) - mirrors afvision.match_template. */
object TemplateMatcher {
    fun match(roi: Mat, tmpl: Mat): Pair<Float, IntArray> {
        if (roi.empty() || tmpl.empty()) return Pair(0f, intArrayOf(0, 0))
        if (tmpl.rows() > roi.rows() || tmpl.cols() > roi.cols() || tmpl.rows() < 4 || tmpl.cols() < 4) return Pair(0f, intArrayOf(0, 0))
        val res = Mat()
        Imgproc.matchTemplate(roi, tmpl, res, Imgproc.TM_CCOEFF_NORMED)
        val mm = Core.minMaxLoc(res)
        res.release()
        return Pair(mm.maxVal.toFloat(), intArrayOf(mm.maxLoc.x.toInt(), mm.maxLoc.y.toInt()))
    }
}

/** Loads templates from assets/templates (index templates.json). Mirrors afvision.TemplateStore. */
class TemplateStore(private val assets: AssetManager, private val p: Params) {
    val templates = HashMap<String, Mat>()
    val meta: JSONObject? = try {
        val text = assets.open("templates/templates.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        JSONObject(text)
    } catch (e: Exception) {
        null
    }

    init {
        val arr = meta?.optJSONArray("templates")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val file = o.getString("file")
                val name = file.removeSuffix(".png")
                try {
                    val bmp = assets.open("templates/$file").use { android.graphics.BitmapFactory.decodeStream(it) }
                    if (bmp != null) {
                        val m = Mat()
                        Utils.bitmapToMat(bmp, m)
                        // Utils.bitmapToMat gives RGBA; convert to BGR to match the Python cv2.imread layout
                        val bgr = Mat()
                        Imgproc.cvtColor(m, bgr, Imgproc.COLOR_RGBA2BGR)
                        m.release()
                        templates[name] = bgr
                        bmp.recycle()
                    }
                } catch (e: Exception) {
                    // missing template: skip
                }
            }
        }
    }

    fun family(prefix: String): List<Pair<String, Mat>> =
        templates.filter { (k, _) -> k == prefix || k.startsWith(prefix + "_") }.map { Pair(it.key, it.value) }

    fun release() {
        for (m in templates.values) m.release()
        templates.clear()
    }
}

/** Mirrors afvision.detect_multiplier (template family "mult_x*"). Optional feature. */
class MultiplierDetector(private val p: Params, private val lay: Layout, private val store: TemplateStore) {
    fun detect(bgr: Mat): MultiplierResult {
        val r = lay.multiplierRoi()
        val ex = (0.02f * lay.W).toInt(); val ey = (0.012f * lay.H).toInt()
        val x0 = Math.max(0, r.x - ex); val y0 = Math.max(0, r.y - ey)
        val x1 = Math.min(lay.W, r.x + r.width + ex); val y1 = Math.min(lay.H, r.y + r.height + ey)
        val roi = bgr.submat(org.opencv.core.Rect(x0, y0, x1 - x0, y1 - y0))
        var bestName: String? = null; var bestScore = -1f
        for ((name, tmpl) in store.family("mult")) {
            val (sc, _) = TemplateMatcher.match(roi, tmpl)
            if (sc > bestScore) { bestScore = sc; bestName = name }
        }
        if (bestName == null) return MultiplierResult()
        val valStr = bestName.substringAfterLast("_x", "")
        val v = valStr.toIntOrNull()
        return MultiplierResult(v, bestScore)
    }
}

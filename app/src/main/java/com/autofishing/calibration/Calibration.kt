package com.autofishing.calibration

import com.autofishing.vision.HsvOps
import com.autofishing.vision.Params
import org.json.JSONObject
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Rect

/**
 * Calibration overrides stored as JSON in DataStore (KEY_CALIBRATION).
 * All coordinates are normalized [0,1] against the capture frame (reference 1080x2400).
 * - Auto calibration anchors the fishing button via its vivid green/purple colour.
 * - Manual calibration lets the user set button centre, multiplier centre and the
 *   reeling bar region numerically.
 */
object Calibration {

    data class Data(
        val buttonX: Double? = null,
        val buttonY: Double? = null,
        val multiplierX: Double? = null,
        val multiplierY: Double? = null,
        val barLeft: Double? = null,
        val barRight: Double? = null,
        val barTop: Double? = null,
        val barBottom: Double? = null,
        val auto: Boolean = false
    ) {
        fun isEmpty(): Boolean = buttonX == null && buttonY == null && multiplierX == null && multiplierY == null &&
            barLeft == null && barRight == null && barTop == null && barBottom == null

        fun summary(): String {
            val parts = ArrayList<String>()
            if (buttonX != null && buttonY != null) parts.add("按钮 (%.1f%%, %.1f%%)".format(buttonX * 100, buttonY * 100))
            if (multiplierX != null && multiplierY != null) parts.add("倍率 (%.1f%%, %.1f%%)".format(multiplierX * 100, multiplierY * 100))
            if (barLeft != null && barRight != null && barTop != null && barBottom != null) {
                parts.add("横条 [%.1f%%-%.1f%%, %.1f%%-%.1f%%]".format(barLeft * 100, barRight * 100, barTop * 100, barBottom * 100))
            }
            val src = if (auto) "自动校准" else "手动校准"
            return if (parts.isEmpty()) "未校准（使用默认参考布局）" else "$src: " + parts.joinToString("，")
        }
    }

    fun parse(json: String?): Data? {
        if (json.isNullOrBlank()) return null
        return try {
            val o = JSONObject(json)
            Data(
                buttonX = o.optDouble("buttonCenterX", Double.NaN).takeIf { !it.isNaN() },
                buttonY = o.optDouble("buttonCenterY", Double.NaN).takeIf { !it.isNaN() },
                multiplierX = o.optDouble("multiplierCenterX", Double.NaN).takeIf { !it.isNaN() },
                multiplierY = o.optDouble("multiplierCenterY", Double.NaN).takeIf { !it.isNaN() },
                barLeft = o.optDouble("barLeft", Double.NaN).takeIf { !it.isNaN() },
                barRight = o.optDouble("barRight", Double.NaN).takeIf { !it.isNaN() },
                barTop = o.optDouble("barTop", Double.NaN).takeIf { !it.isNaN() },
                barBottom = o.optDouble("barBottom", Double.NaN).takeIf { !it.isNaN() },
                auto = o.optBoolean("auto", false)
            ).takeIf { !it.isEmpty() }
        } catch (e: Exception) {
            null
        }
    }

    fun toJson(d: Data): String {
        val o = JSONObject()
        d.buttonX?.let { o.put("buttonCenterX", it) }
        d.buttonY?.let { o.put("buttonCenterY", it) }
        d.multiplierX?.let { o.put("multiplierCenterX", it) }
        d.multiplierY?.let { o.put("multiplierCenterY", it) }
        d.barLeft?.let { o.put("barLeft", it) }
        d.barRight?.let { o.put("barRight", it) }
        d.barTop?.let { o.put("barTop", it) }
        d.barBottom?.let { o.put("barBottom", it) }
        o.put("auto", d.auto)
        return o.toString()
    }

    /** Mutates the params JSONObject layout in place. For diagnostics/rebuild take care. */
    fun applyTo(p: Params, d: Data?) {
        if (d == null) return
        val layout = p.json.optJSONObject("layout") ?: return
        d.buttonX?.let { layout.put("buttonCenterX", it) }
        d.buttonY?.let { layout.put("buttonCenterY", it) }
        d.multiplierX?.let { layout.put("multiplierCenterX", it) }
        d.multiplierY?.let { layout.put("multiplierCenterY", it) }
        d.barLeft?.let { layout.put("barLeft", it) }
        d.barRight?.let { layout.put("barRight", it) }
        if (d.barTop != null) {
            layout.put("barTop", d.barTop)
            layout.put("barOuterTop", (d.barTop - 0.0075).coerceAtLeast(0.0))
        }
        if (d.barBottom != null) {
            layout.put("barBottom", d.barBottom)
            layout.put("barOuterBottom", (d.barBottom + 0.0075).coerceAtMost(1.0))
        }
        val top = d.barTop ?: layout.optDouble("barTop", 0.7292)
        val bottom = d.barBottom ?: layout.optDouble("barBottom", 0.7475)
        layout.put("barCenterY", (top + bottom) / 2.0)
    }

    /**
     * Auto calibration: locate the green/purple fishing button in the bottom band of the
     * frame via HSV colour masks and use its mask centroid as the calibrated centre.
     * Returns null when the button is not visible with sufficient confidence.
     */
    fun autoAnchorHsv(hsv: Mat, W: Int, H: Int, p: Params): Data? {
        val x0 = (0.25 * W).toInt().coerceIn(0, W)
        val x1 = (0.75 * W).toInt().coerceIn(x0, W)
        val y0 = (0.74 * H).toInt().coerceIn(0, H)
        val y1 = (0.94 * H).toInt().coerceIn(y0, H)
        if (x1 - x0 < 20 || y1 - y0 < 20) return null
        val roi = hsv.submat(Rect(x0, y0, x1 - x0, y1 - y0))
        val m = Mat()
        val a = Mat()
        val b = Mat()
        HsvOps.inRange(roi, p.range("hsv.greenButton"), a)
        HsvOps.inRange(roi, p.range("hsv.purple"), b)
        Core.bitwise_or(a, b, m)
        a.release(); b.release()
        val total = Core.countNonZero(m)
        val area = (roi.cols() * roi.rows()).toDouble()
        if (total < area * 0.012) {
            m.release(); return null
        }
        val cols = HsvOps.colCounts(m)
        val rows = HsvOps.rowCounts(m)
        m.release()
        // Ignore columns/rows with only a few mask pixels (suppresses noise)
        val colTh = Math.max(2, (0.03 * rows.size).toInt())
        val rowTh = Math.max(2, (0.03 * cols.size).toInt())
        var minC = -1; var maxC = -1; var minR = -1; var maxR = -1
        for (c in cols.indices) if (cols[c] >= colTh) { if (minC < 0) minC = c; maxC = c }
        for (r in rows.indices) if (rows[r] >= rowTh) { if (minR < 0) minR = r; maxR = r }
        if (minC < 0 || minR < 0) return null
        // exact 2D centroid from column/row marginal sums is enough for a circular button
        var sx = 0.0; var sy = 0.0; var s = 0.0
        for (c in minC..maxC) { val v = cols[c]; if (v >= colTh) { sx += v * c; s += v } }
        for (r in minR..maxR) { val v = rows[r]; if (v >= rowTh) { sy += v * r; s += v } }
        if (s <= 0.0) return null
        val cx = (sx / s + x0) / W
        val cy = (sy / s + y0) / H
        // Sanity bounds around the reference button centre (button must be bottom-centre)
        if (cx < 0.35 || cx > 0.65 || cy < 0.78 || cy > 0.92) return null
        val bw = (maxC - minC).toDouble() / W
        if (bw < 0.15 || bw > 0.42) return null
        return Data(buttonX = cx, buttonY = cy, auto = true)
    }
}

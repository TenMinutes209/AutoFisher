package com.autofishing.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.util.TypedValue
import android.view.View
import com.autofishing.automation.FishingController
import com.autofishing.core.DebugInfo
import com.autofishing.core.EngineBus

/**
 * Transparent full-screen diagnostic layer. Its window uses FLAG_SECURE so the
 * drawings are never included in the MediaProjection capture (no feedback loop).
 */
class DebugOverlayView(context: Context) : View(context) {

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }
    private val thin = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = sp(11f)
        typeface = android.graphics.Typeface.MONOSPACE
    }
    private val textBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(dp(6f), dp(4f)), 0f)
    }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private fun sx(rect: Rect, scale: Float): android.graphics.RectF =
        android.graphics.RectF(rect.left * scale, rect.top * scale, rect.right * scale, rect.bottom * scale)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val d: DebugInfo = EngineBus.lastDebug ?: return
        val fw = EngineBus.frameW.coerceAtLeast(1)
        val scale = width.toFloat() / fw

        // fishing button detection box
        d.buttonRect?.let {
            stroke.color = Color.argb(220, 120, 255, 140)
            canvas.drawRoundRect(sx(it, scale), dp(8f), dp(8f), stroke)
        }
        // prompt box
        d.promptRect?.let {
            stroke.color = Color.argb(230, 255, 100, 255)
            canvas.drawRoundRect(sx(it, scale), dp(6f), dp(6f), stroke)
            canvas.drawText("咬钩提示 conf=${"%.2f".format(d.promptConf)}", it.left * scale, it.top * scale - dp(4f), text)
        }
        // reeling bar
        d.barRect?.let {
            val r = sx(it, scale)
            stroke.color = Color.argb(230, 80, 220, 255)
            canvas.drawRoundRect(r, dp(8f), dp(8f), stroke)
            // center line
            thin.color = Color.argb(140, 80, 220, 255)
            val cy = (r.top + r.bottom) / 2f
            canvas.drawLine(r.left, cy, r.right, cy, thin)
        }
        // yellow target zone
        d.yellowRect?.let {
            val r = sx(it, scale)
            fill.color = Color.argb(70, 255, 235, 60)
            canvas.drawRect(r, fill)
            stroke.color = Color.argb(240, 255, 235, 60)
            canvas.drawRect(r, stroke)
        }
        // float and prediction markers
        d.barRect?.let { br ->
            val r = sx(br, scale)
            val cy = (r.top + r.bottom) / 2f
            if (d.floatFound) {
                val fx = d.floatX * scale
                thin.color = Color.RED
                canvas.drawLine(fx, r.top - dp(10f), fx, r.bottom + dp(10f), thin)
                fill.color = Color.RED
                canvas.drawCircle(fx, cy, dp(4f), fill)
            }
            val dec = d.predX
            if (d.reliable) {
                val px = (dec * scale).toFloat()
                dash.color = Color.argb(240, 0, 255, 200)
                canvas.drawLine(px, r.top - dp(14f), px, r.top - dp(2f), dash)
                canvas.drawCircle(px, cy, dp(5f), dash)
                // motion arrow from current float to predicted position
                if (d.floatFound) {
                    val fx = d.floatX * scale
                    val arrow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(240, 0, 255, 200); strokeWidth = dp(2f); style = Paint.Style.STROKE }
                    canvas.drawLine(fx, r.top - dp(7f), px, r.top - dp(7f), arrow)
                    val p = Path()
                    val dir = if (px >= fx) 1f else -1f
                    p.moveTo(px, r.top - dp(7f))
                    p.lineTo(px - dir * dp(6f), r.top - dp(10.5f))
                    p.lineTo(px - dir * dp(6f), r.top - dp(3.5f))
                    p.close()
                    arrow.style = Paint.Style.FILL
                    canvas.drawPath(p, arrow)
                }
            }
        }

        // text panel (bottom of the screen, away from the top overlay controls)
        val lines = ArrayList<String>()
        lines.add("状态 ${d.state} (${"%.2f".format(d.stateConf)}) ${if (d.observeOnly) "仅观察" else ""}")
        lines.add("按钮 ${d.btnState} ${"%.2f".format(d.btnConf)}  提示 ${if (d.prompt) "有" else "无"}  flash=${"%.2f".format(d.flash)}")
        lines.add("横条 ${if (d.bar) "有" else "无"}  浮漂 ${if (d.floatFound) "x=%.1f".format(d.floatX) else "丢失"}  速度 ${"%.0f".format(d.v)} px/s")
        lines.add("预测 x=${"%.1f".format(d.predX)}  conf=${"%.2f".format(d.conf)}  边距=${"%.1f".format(d.marg)}")
        lines.add("tau=${d.tauMs}ms  命中=${if (d.hit) "是" else "否"}  可靠=${if (d.reliable) "是" else "否"}  FPS=${"%.1f".format(d.fps)}")
        d.plannedClick?.let { lines.add("点击: ${it.kind} (${it.x},${it.y}) ${it.reason}") }
        val lineH = sp(14f)
        val pad = dp(8f)
        var maxW = 0f
        for (l in lines) maxW = maxOf(maxW, text.measureText(l))
        val boxH = lineH * lines.size + pad * 2
        val boxTop = height * 0.60f
        canvas.drawRoundRect(dp(8f), boxTop, dp(8f) + maxW + pad * 2, boxTop + boxH, dp(8f), dp(8f), textBg)
        text.color = Color.WHITE
        var y = boxTop + pad + text.textSize
        for (l in lines) {
            canvas.drawText(l, pad + dp(8f), y, text)
            y += lineH
        }
    }
}

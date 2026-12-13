package com.chesslens

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.OvershootInterpolator
import com.chesslens.core.BoardRect
import com.chesslens.core.MoveClass
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Full-screen, touch-transparent layer that draws over the real board: the suggested moves as arrows and
 * the rating of the last move (its squares tinted in the rating's colour, a badge on the destination square).
 * Everything stays inside the squares the service treats as covered, and the badge animation plays once and
 * is over within [ANIM_MS], so the screen watcher can take a stable reference picture afterwards.
 */
class ArrowView(ctx: Context) : View(ctx) {
    class Arrow(val fromCol: Int, val fromRow: Int, val toCol: Int, val toRow: Int, val color: Int)

    /** Rating of the last move; squares in screen columns / rows. */
    class Badge(val fromCol: Int, val fromRow: Int, val toCol: Int, val toRow: Int, val cls: MoveClass, val animate: Boolean)

    companion object { const val ANIM_MS = 550L }

    private var board: BoardRect? = null
    private var arrows: List<Arrow> = emptyList()
    private var badge: Badge? = null
    private var t = 1f
    private var anim: ValueAnimator? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD }
    private val path = Path()
    private val loc = IntArray(2)
    private val pop = OvershootInterpolator(2f)

    fun show(b: BoardRect?, list: List<Arrow>, badge: Badge? = null) {
        board = b; arrows = list; this.badge = badge
        anim?.cancel(); anim = null
        t = 1f
        if (b != null && badge != null && badge.animate) {
            t = 0f
            anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = ANIM_MS
                interpolator = LinearInterpolator()
                addUpdateListener { t = it.animatedValue as Float; invalidate() }
                start()
            }
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val b = board ?: return
        getLocationOnScreen(loc)
        canvas.translate(-loc[0].toFloat(), -loc[1].toFloat())
        badge?.let { drawTint(canvas, b, it) }
        drawArrows(canvas, b)
        badge?.let { drawBadge(canvas, b, it) }
    }

    private fun alpha(color: Int, a: Float) = (color and 0xFFFFFF) or ((a.coerceIn(0f, 1f) * 255).toInt() shl 24)

    /** The move's two squares in the rating's colour; the tint flashes brighter while the badge pops in. */
    private fun drawTint(canvas: Canvas, b: BoardRect, g: Badge) {
        val a = 0.38f + 0.3f * (1 - min(1f, t * 2f))
        paint.style = Paint.Style.FILL
        paint.color = alpha(g.cls.color, a)
        for ((c, r) in listOf(g.fromCol to g.fromRow, g.toCol to g.toRow)) {
            canvas.drawRect(b.x + c * b.cell, b.y + r * b.cell, b.x + (c + 1) * b.cell, b.y + (r + 1) * b.cell, paint)
        }
    }

    private fun drawArrows(canvas: Canvas, b: BoardRect) {
        // weakest suggestion first so the best move ends up on top
        for ((i, a) in arrows.withIndex().reversed()) {
            val x1 = b.x + (a.fromCol + 0.5f) * b.cell; val y1 = b.y + (a.fromRow + 0.5f) * b.cell
            val x2 = b.x + (a.toCol + 0.5f) * b.cell; val y2 = b.y + (a.toRow + 0.5f) * b.cell
            val len = hypot(x2 - x1, y2 - y1)
            if (len < 1f) continue
            val w = b.cell * (if (i == 0) 0.16f else 0.11f)
            val head = b.cell * 0.42f
            val ang = atan2(y2 - y1, x2 - x1)
            val ux = cos(ang); val uy = sin(ang)
            val bx = x2 - ux * head; val by = y2 - uy * head
            paint.color = a.color
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = w
            paint.strokeCap = Paint.Cap.ROUND
            canvas.drawLine(x1 + ux * b.cell * 0.2f, y1 + uy * b.cell * 0.2f, bx, by, paint)
            paint.style = Paint.Style.FILL
            path.reset()
            path.moveTo(x2, y2)
            path.lineTo(bx - uy * head * 0.5f, by + ux * head * 0.5f)
            path.lineTo(bx + uy * head * 0.5f, by - ux * head * 0.5f)
            path.close()
            canvas.drawPath(path, paint)
        }
    }

    /**
     * A round badge in the destination square's top-right corner. It pops in with an overshoot; good moves
     * send out sparkles, bad ones shake.
     */
    private fun drawBadge(canvas: Canvas, b: BoardRect, g: Badge) {
        val c = b.cell
        val left = b.x + g.toCol * c; val top = b.y + g.toRow * c
        canvas.save()
        canvas.clipRect(left, top, left + c, top + c)
        val r = 0.2f * c
        var cx = left + 0.72f * c
        val cy = top + 0.28f * c
        val cls = g.cls
        val scale = if (t >= 0.5f) 1f else pop.getInterpolation(t / 0.5f)
        val good = cls == MoveClass.BRILLIANT || cls == MoveClass.GREAT || cls == MoveClass.BEST
        val bad = cls == MoveClass.BLUNDER || cls == MoveClass.MISTAKE || cls == MoveClass.MISS
        if (bad && t in 0.45f..1f) cx += sin((t - 0.45f) * 6 * 2 * PI).toFloat() * 0.07f * c * (1 - t) / 0.55f
        if (good && t < 1f) {
            // an expanding ring and sparkles flying out of the badge
            val k = t
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 0.035f * c * (1 - k)
            paint.color = alpha(cls.color, 1 - k)
            canvas.drawCircle(cx, cy, r * (1 + 0.9f * k), paint)
            if (cls != MoveClass.BEST) {
                paint.style = Paint.Style.FILL
                paint.color = alpha(0xFFFFFFFF.toInt(), 1 - k)
                val n = if (cls == MoveClass.BRILLIANT) 10 else 6
                for (i in 0 until n) {
                    val ang = 2 * PI * i / n + 0.4
                    val d = r * (1.1f + 1.6f * k)
                    drawSparkle(canvas, cx + cos(ang).toFloat() * d, cy + sin(ang).toFloat() * d, 0.075f * c * (1 - 0.5f * k))
                }
            }
        }
        if (scale > 0.01f) {
            canvas.save()
            canvas.scale(scale, scale, cx, cy)
            paint.style = Paint.Style.FILL
            paint.color = 0x55000000
            canvas.drawCircle(cx + 0.02f * c, cy + 0.025f * c, r * 1.08f, paint)
            paint.color = 0xFFFFFFFF.toInt()
            canvas.drawCircle(cx, cy, r * 1.1f, paint)
            paint.color = cls.color
            canvas.drawCircle(cx, cy, r, paint)
            text.color = 0xFFFFFFFF.toInt()
            text.textSize = r * (if (cls.symbol.length > 1) 0.95f else 1.2f)
            canvas.drawText(cls.symbol, cx, cy + text.textSize * 0.36f, text)
            canvas.restore()
        }
        canvas.restore()
    }

    /** A small four-pointed star. */
    private fun drawSparkle(canvas: Canvas, x: Float, y: Float, s: Float) {
        path.reset()
        path.moveTo(x, y - s)
        path.quadTo(x, y, x + s, y)
        path.quadTo(x, y, x, y + s)
        path.quadTo(x, y, x - s, y)
        path.quadTo(x, y, x, y - s)
        path.close()
        canvas.drawPath(path, paint)
    }
}

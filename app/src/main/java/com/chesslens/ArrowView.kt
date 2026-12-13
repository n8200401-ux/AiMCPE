package com.chesslens

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import com.chesslens.core.BoardRect
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Full-screen, touch-transparent layer that draws the suggested moves over the real board. */
class ArrowView(ctx: Context) : View(ctx) {
    class Arrow(val fromCol: Int, val fromRow: Int, val toCol: Int, val toRow: Int, val color: Int)

    private var board: BoardRect? = null
    private var arrows: List<Arrow> = emptyList()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val loc = IntArray(2)

    fun show(b: BoardRect?, list: List<Arrow>) { board = b; arrows = list; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val b = board ?: return
        getLocationOnScreen(loc)
        canvas.translate(-loc[0].toFloat(), -loc[1].toFloat())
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
}

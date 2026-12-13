package com.chesslens.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Screen frame. Pixels are 0x??RRGGBB in any consistent channel order (all maths here is channel-symmetric). */
class Frame(val w: Int, val h: Int, val px: IntArray)

/** Board location in frame pixels: top-left corner and the size of one square. */
data class BoardRect(val x: Float, val y: Float, val cell: Float)

fun cdist(a: Int, b: Int): Int =
    abs((a shr 16 and 255) - (b shr 16 and 255)) + abs((a shr 8 and 255) - (b shr 8 and 255)) + abs((a and 255) - (b and 255))

private fun m3(a: Int, b: Int, c: Int): Int = max(min(a, b), min(max(a, b), c))

private fun med3(a: Int, b: Int, c: Int): Int =
    (m3(a shr 16 and 255, b shr 16 and 255, c shr 16 and 255) shl 16) or
        (m3(a shr 8 and 255, b shr 8 and 255, c shr 8 and 255) shl 8) or
        m3(a and 255, b and 255, c and 255)

fun medianColor(cols: IntArray, n: Int = cols.size): Int {
    if (n == 0) return 0
    val t = IntArray(n)
    var out = 0
    for (sh in intArrayOf(16, 8, 0)) {
        for (i in 0 until n) t[i] = cols[i] shr sh and 255
        t.sort()
        out = out or (t[n / 2] shl sh)
    }
    return out
}

object BoardDetector {
    private fun sample(f: Frame, x: Float, y: Float): Int {
        val xi = min(max(x.toInt(), 0), f.w - 1)
        val yi = min(max(y.toInt(), 0), f.h - 1)
        return f.px[yi * f.w + xi]
    }

    /** Mean colour of the (2r+1)² pixels around (x, y): evens out textured squares (wood grain, cracks). */
    private fun sampleBox(f: Frame, x: Float, y: Float, r: Int): Int {
        if (r <= 0) return sample(f, x, y)
        val cx = min(max(x.toInt(), r), f.w - 1 - r)
        val cy = min(max(y.toInt(), r), f.h - 1 - r)
        var rs = 0; var gs = 0; var bs = 0
        for (yy in cy - r..cy + r) {
            val row = yy * f.w
            for (xx in cx - r..cx + r) {
                val p = f.px[row + xx]
                rs += p shr 16 and 255; gs += p shr 8 and 255; bs += p and 255
            }
        }
        val n = (2 * r + 1) * (2 * r + 1)
        return (rs / n shl 16) or (gs / n shl 8) or (bs / n)
    }

    private fun downscale(f: Frame, k: Int): Frame {
        if (k <= 1) return f
        val w = f.w / k
        val h = f.h / k
        val out = IntArray(w * h)
        val n = k * k
        for (y in 0 until h) for (x in 0 until w) {
            var r = 0; var g = 0; var b = 0
            for (dy in 0 until k) {
                val row = (y * k + dy) * f.w + x * k
                for (dx in 0 until k) {
                    val p = f.px[row + dx]
                    r += p shr 16 and 255; g += p shr 8 and 255; b += p and 255
                }
            }
            out[y * w + x] = (r / n shl 16) or (g / n shl 8) or (b / n)
        }
        return Frame(w, h, out)
    }

    private val bufA = ThreadLocal.withInitial { IntArray(256) }
    private val bufL = ThreadLocal.withInitial { IntArray(32) }
    private val bufD = ThreadLocal.withInitial { IntArray(32) }
    private val bufN = ThreadLocal.withInitial { BooleanArray(64) }

    /** Best number of matching squares seen by the last [detect] call (diagnostics). */
    @Volatile var lastBest = 0

    /**
     * Matching squares (0..64) * 10000 - colour deviation, or 0 when the region is not a two-colour
     * checkerboard. Every square is probed near its four corners — pieces rarely reach them — and matches
     * when at least three probes have the colour of its parity; probing the corners also pins the grid
     * down to a fraction of a square. Squares touching [ig] (left, top, right, bottom — e.g. our own
     * floating panel) cannot be seen and are assumed to match as often as the visible ones.
     */
    private fun score(f: Frame, x0: Float, y0: Float, c: Float, inset: Float, ig: IntArray?, blur: Int = 0): Int {
        val cols = bufA.get(); val l = bufL.get(); val d = bufD.get(); val hidden = bufN.get()
        var nl = 0; var nd = 0
        for (j in 0 until 8) for (i in 0 until 8) {
            val left = x0 + i * c; val top = y0 + j * c
            val h = ig != null && left < ig[2] && left + c > ig[0] && top < ig[3] && top + c > ig[1]
            hidden[j * 8 + i] = h
            if (h) continue
            val light = (i + j) % 2 == 0
            for (q in 0 until 4) {
                val col = sampleBox(f, left + (if (q and 1 == 0) inset else 1 - inset) * c, top + (if (q < 2) inset else 1 - inset) * c, blur)
                cols[(j * 8 + i) * 4 + q] = col
            }
            // one probe per square is enough to estimate the two board colours
            if (light) l[nl++] = cols[(j * 8 + i) * 4] else d[nd++] = cols[(j * 8 + i) * 4]
        }
        if (nl < 12 || nd < 12) return 0
        val ml = medianColor(l, nl); val md = medianColor(d, nd)
        val contrast = cdist(ml, md)
        if (contrast < 30) return 0
        val tol = min(28, contrast / 3)
        var inl = 0; var dev = 0
        for (j in 0 until 8) for (i in 0 until 8) {
            if (hidden[j * 8 + i]) continue
            val m = if ((i + j) % 2 == 0) ml else md
            var ok = 0; var dsum = 0
            for (q in 0 until 4) { val dd = cdist(cols[(j * 8 + i) * 4 + q], m); if (dd <= tol) { ok++; dsum += dd } }
            if (ok >= 3) { inl++; dev += dsum / ok }
        }
        val visible = nl + nd
        return (inl * 64 / visible) * 10000 - dev * 64 / visible
    }

    /** Number of squares (0..64) that look like the expected checkerboard at [b]. */
    /**
     * Number of squares (0..64) that look like the expected checkerboard at [b]. Each probe averages a small
     * patch, so textured themes (cracked stone, wood grain) do not read as mismatching squares. Corners are
     * probed at two depths and the better count wins: a square's frame (bevel) may hide one of them.
     */
    fun check(f: Frame, b: BoardRect, ignore: IntArray? = null): Int {
        val blur = max(1, (b.cell / 50).toInt())
        return (max(score(f, b.x, b.y, b.cell, 0.1f, ignore, blur), score(f, b.x, b.y, b.cell, 0.17f, ignore, blur)) + 9999) / 10000
    }

    fun detect(f: Frame, ignore: IntArray? = null): BoardRect? {
        val k = max(1, min(f.w, f.h) / 250)
        val ig = ignore?.let { intArrayOf(it[0] / k, it[1] / k, (it[2] + k - 1) / k, (it[3] + k - 1) / k) }
        val s = downscale(f, k)
        val m = min(s.w, s.h)
        var best = 0
        var bx = 0; var by = 0; var bs = 0
        var size = m
        while (size >= m * 0.35f) {
            val c = size / 8f
            val off = 0.15f * c
            var y0 = 0
            while (y0 + size <= s.h) {
                var x0 = 0
                while (x0 + size <= s.w) {
                    if (prefilter(s, x0, y0, c, off, ig)) {
                        val sc = score(s, x0.toFloat(), y0.toFloat(), c, 0.15f, ig)
                        if (sc > best) { best = sc; bx = x0; by = y0; bs = size }
                    }
                    x0 += 2
                }
                y0 += 2
            }
            size -= 2
        }
        lastBest = (best + 9999) / 10000
        if (best < 50 * 10000) return null
        var r = BoardRect(bx * k.toFloat(), by * k.toFloat(), bs * k / 8f)
        repeat(2) { r = refine(f, r) ?: return null }
        return if (check(f, r, ignore) >= 50) r else null
    }

    /** Allocation-free version of [prefilter] for the common case without a hidden area. */
    private fun prefilterFast(s: Frame, x0: Int, y0: Int, c: Float, off: Float): Boolean {
        fun p(i: Int, j: Int): Int {
            val x = (x0 + (i + 0.5f) * c).toInt()
            val y = (y0 + j * c + off).toInt()
            return s.px[min(y, s.h - 1) * s.w + min(x, s.w - 1)]
        }
        val e0 = p(0, 0); val e1 = p(2, 2); val e2 = p(4, 4); val e3 = p(6, 6)
        val re = med3(e0, e1, e2)
        var n = 0
        if (cdist(e0, re) < 40) n++; if (cdist(e1, re) < 40) n++; if (cdist(e2, re) < 40) n++; if (cdist(e3, re) < 40) n++
        if (n < 3) return false
        val o0 = p(1, 0); val o1 = p(3, 2); val o2 = p(5, 4); val o3 = p(7, 6)
        val ro = med3(o0, o1, o2)
        if (cdist(re, ro) < 30) return false
        n = 0
        if (cdist(o0, ro) < 40) n++; if (cdist(o1, ro) < 40) n++; if (cdist(o2, ro) < 40) n++; if (cdist(o3, ro) < 40) n++
        return n >= 3
    }

    /** Cheap rejection test on eight probes; probes hidden by [ig] agree with anything. */
    private fun prefilter(s: Frame, x0: Int, y0: Int, c: Float, off: Float, ig: IntArray?): Boolean {
        if (ig == null || !(x0 < ig[2] && x0 + 8 * c > ig[0] && y0 < ig[3] && y0 + 8 * c > ig[1])) return prefilterFast(s, x0, y0, c, off)
        val ref = IntArray(2)
        for (parity in 0..1) {
            var n = 0; var hiddenN = 0
            val v = IntArray(4)
            for (t in 0 until 4) {
                val x = min((x0 + (2 * t + parity + 0.5f) * c).toInt(), s.w - 1)
                val y = min((y0 + 2 * t * c + off).toInt(), s.h - 1)
                if (ig != null && x >= ig[0] && x < ig[2] && y >= ig[1] && y < ig[3]) hiddenN++ else v[n++] = s.px[y * s.w + x]
            }
            if (n < 2) return true
            val r = if (n >= 3) med3(v[0], v[1], v[2]) else v[0]
            var agree = hiddenN
            for (t in 0 until n) if (cdist(v[t], r) < 40) agree++
            if (agree < 3) return false
            ref[parity] = r
        }
        return cdist(ref[0], ref[1]) >= 30
    }

    /** Snap the grid to the real square boundaries using the 7 inner colour transitions on each axis. */
    private fun refine(f: Frame, r: BoardRect): BoardRect? {
        val c = r.cell
        fun edge(horizontal: Boolean, k: Int, line: Int): Float? {
            // position of boundary k (1..7) measured along scan line `line` (0..7)
            val fixed = ((if (horizontal) r.y else r.x) + (line + 0.11f) * c).toInt()
            val center = (if (horizontal) r.x else r.y) + k * c
            val lo = (center - 0.3f * c).toInt(); val hi = (center + 0.3f * c).toInt()
            var gmax = 0; var first = 0; var last = 0
            for (t in lo..hi) {
                val a = if (horizontal) sample(f, t - 2f, fixed.toFloat()) else sample(f, fixed.toFloat(), t - 2f)
                val b = if (horizontal) sample(f, t + 1f, fixed.toFloat()) else sample(f, fixed.toFloat(), t + 1f)
                val g = cdist(a, b)
                if (g > gmax) { gmax = g; first = t; last = t } else if (g == gmax) last = t
            }
            return if (gmax >= 25) (first + last) / 2f else null
        }
        fun fit(horizontal: Boolean): Pair<Float, Float>? {
            val ks = ArrayList<Float>(); val vs = ArrayList<Float>()
            for (k in 1..7) {
                val e = (0 until 8).mapNotNull { edge(horizontal, k, it) }.sorted()
                if (e.size >= 4) { ks.add(k.toFloat()); vs.add(e[e.size / 2]) }
            }
            if (ks.size < 4) return null
            val mk = ks.average().toFloat(); val mv = vs.average().toFloat()
            var num = 0f; var den = 0f
            for (i in ks.indices) { num += (ks[i] - mk) * (vs[i] - mv); den += (ks[i] - mk) * (ks[i] - mk) }
            val slope = num / den
            return Pair(mv - slope * mk, slope)
        }
        val fx = fit(true) ?: return null
        val fy = fit(false) ?: return null
        if (abs(fx.second - fy.second) > 0.04f * c) return null
        return BoardRect(fx.first, fy.first, (fx.second + fy.second) / 2f)
    }
}

/** What one square looks like: filled piece silhouette + brightness inside it, normalised to N x N. */
class CellFeat(val sil: BooleanArray, val lum: FloatArray, val occupied: Boolean, val bg: Int, val meanLum: Float)

/** Piece templates in the order "PNBRQKpnbrqk". */
class TemplateSet(val sil: Array<FloatArray>, val lum: Array<FloatArray>) {
    fun write(out: DataOutputStream) {
        for (p in 0 until 12) {
            for (v in sil[p]) out.writeByte((v * 255f + 0.5f).toInt())
            for (v in lum[p]) out.writeByte((v * 255f + 0.5f).toInt())
        }
    }

    companion object {
        fun read(inp: DataInputStream): TemplateSet {
            val n = Vision.N * Vision.N
            val buf = ByteArray(n)
            fun arr(): FloatArray { inp.readFully(buf); return FloatArray(n) { (buf[it].toInt() and 255) / 255f } }
            val s = ArrayList<FloatArray>(); val l = ArrayList<FloatArray>()
            repeat(12) { s.add(arr()); l.add(arr()) }
            return TemplateSet(s.toTypedArray(), l.toTypedArray())
        }

        fun readAll(stream: InputStream): MutableList<TemplateSet> {
            val inp = DataInputStream(stream.buffered())
            val count = inp.readInt()
            require(count in 0..64)
            return MutableList(count) { read(inp) }
        }

        fun writeAll(sets: List<TemplateSet>, stream: OutputStream) {
            val out = DataOutputStream(stream.buffered())
            out.writeInt(sets.size)
            sets.forEach { it.write(out) }
            out.flush()
        }
    }
}

class Recognition(
    /** 64 chars in screen order (row 0 = top of the screen), ' ' for empty. */
    val grid: CharArray,
    val avgDist: Float,
    val maxDist: Float,
    val setIndex: Int,
)

object Vision {
    const val N = 32

    /**
     * True when the captured frame is (almost) entirely black outside [ignore] — what Android delivers in
     * place of windows that forbid screen capture (FLAG_SECURE). Status-bar icons may stay visible, hence
     * the small tolerance.
     */
    fun isBlank(f: Frame, ignore: IntArray? = null): Boolean {
        var lit = 0; var total = 0
        val g = 80
        for (j in 0 until g) for (i in 0 until g) {
            val x = (i + 0.5f) * f.w / g; val y = (j + 0.5f) * f.h / g
            if (ignore != null && x >= ignore[0] && x < ignore[2] && y >= ignore[1] && y < ignore[3]) continue
            val p = f.px[y.toInt() * f.w + x.toInt()]
            total++
            if ((p shr 16 and 255) > 24 || (p shr 8 and 255) > 24 || (p and 255) > 24) lit++
        }
        return total > 0 && lit * 100 < total * 3
    }
    const val PIECES = "PNBRQKpnbrqk"
    private const val MASK_TOL = 45

    /**
     * Features of all 64 squares. Some themes draw every square with a lighter or darker frame (a bevel), so
     * the colour next to the square's edge differs from the colour of its middle. The difference is measured
     * once per square colour over the whole board, and both colours then count as background.
     */
    fun extractAll(f: Frame, b: BoardRect): Array<CellFeat> {
        val px = Array(64) { cellPixels(f, b, it % 8, it / 8) }
        val outer = IntArray(64) { stripColor(px[it], 1) }
        val inner = IntArray(64) { stripColor(px[it], 5) }
        val delta = Array(2) { par ->
            val sq = (0 until 64).filter { (it % 8 + it / 8) % 2 == par }
            val o = medianColor(sq.map { outer[it] }.toIntArray()); val i = medianColor(sq.map { inner[it] }.toIntArray())
            if (cdist(o, i) < 15) null else intArrayOf((i shr 16 and 255) - (o shr 16 and 255), (i shr 8 and 255) - (o shr 8 and 255), (i and 255) - (o and 255))
        }
        return Array(64) { sq ->
            val bg = outer[sq]
            val d = delta[(sq % 8 + sq / 8) % 2]
            val bg2 = if (d == null) bg else
                ((bg shr 16 and 255) + d[0]).coerceIn(0, 255) shl 16 or (((bg shr 8 and 255) + d[1]).coerceIn(0, 255) shl 8) or ((bg and 255) + d[2]).coerceIn(0, 255)
            features(px[sq], bg, bg2)
        }
    }

    fun extract(f: Frame, b: BoardRect, col: Int, row: Int): CellFeat {
        val px = cellPixels(f, b, col, row)
        val bg = stripColor(px, 1)
        return features(px, bg, bg)
    }

    /** Median colour of two-pixel strips running along the top, left and right edges, [depth] pixels in. */
    private fun stripColor(px: IntArray, depth: Int): Int {
        val strip = IntArray(96)
        var n = 0
        for (t in 8 until 24) {
            strip[n++] = px[depth * N + t]; strip[n++] = px[(depth + 1) * N + t]
            strip[n++] = px[t * N + depth]; strip[n++] = px[t * N + depth + 1]
            strip[n++] = px[t * N + N - 1 - depth]; strip[n++] = px[t * N + N - 2 - depth]
        }
        return medianColor(strip, n)
    }

    /** The square resampled to N x N pixels. */
    private fun cellPixels(f: Frame, b: BoardRect, col: Int, row: Int): IntArray {
        val inset = 0.03f
        val x0 = b.x + (col + inset) * b.cell
        val y0 = b.y + (row + inset) * b.cell
        val step = b.cell * (1 - 2 * inset) / N
        // average about one sample per screen pixel of each output pixel: point samples make thin piece
        // outlines appear and vanish as the board position shifts by a fraction of a pixel
        val sub = max(2, ceil(step).toInt())
        val n = sub * sub
        val xs = IntArray(N * sub) { (x0 + (it + 0.5f) * step / sub).toInt().coerceIn(0, f.w - 1) }
        val ys = IntArray(N * sub) { (y0 + (it + 0.5f) * step / sub).toInt().coerceIn(0, f.h - 1) }
        val px = IntArray(N * N)
        for (y in 0 until N) for (x in 0 until N) {
            var r = 0; var g = 0; var bl = 0
            for (sy in y * sub until (y + 1) * sub) {
                val rowOff = ys[sy] * f.w
                for (sx in x * sub until (x + 1) * sub) {
                    val p = f.px[rowOff + xs[sx]]
                    r += p shr 16 and 255; g += p shr 8 and 255; bl += p and 255
                }
            }
            px[y * N + x] = (r / n shl 16) or (g / n shl 8) or (bl / n)
        }
        return px
    }

    /** Piece silhouette and brightness of a square whose background is [bg] (and also [bg2], see [extractAll]). */
    private fun features(px: IntArray, bg: Int, bg2: Int): CellFeat {
        val mask = BooleanArray(N * N)
        for (y in 1 until N - 1) for (x in 1 until N - 1) {
            val p = px[y * N + x]
            mask[y * N + x] = cdist(p, bg) > MASK_TOL && cdist(p, bg2) > MASK_TOL
        }
        // fill holes: everything not reachable from the border through background is piece
        val reach = BooleanArray(N * N)
        val stack = IntArray(N * N)
        var sp = 0
        for (i in 0 until N) for (idx in intArrayOf(i, (N - 1) * N + i, i * N, i * N + N - 1)) {
            if (!reach[idx]) { reach[idx] = true; stack[sp++] = idx }
        }
        while (sp > 0) {
            val idx = stack[--sp]
            val x = idx % N; val y = idx / N
            if (x > 0) { val j = idx - 1; if (!reach[j] && !mask[j]) { reach[j] = true; stack[sp++] = j } }
            if (x < N - 1) { val j = idx + 1; if (!reach[j] && !mask[j]) { reach[j] = true; stack[sp++] = j } }
            if (y > 0) { val j = idx - N; if (!reach[j] && !mask[j]) { reach[j] = true; stack[sp++] = j } }
            if (y < N - 1) { val j = idx + N; if (!reach[j] && !mask[j]) { reach[j] = true; stack[sp++] = j } }
        }
        // keep only blobs touching the centre (drops coordinate labels in the corners)
        val sil = BooleanArray(N * N)
        var central = 0
        for (y in 8 until 24) for (x in 8 until 24) {
            val idx = y * N + x
            if (!reach[idx]) { central++; if (!sil[idx]) { sil[idx] = true; stack[sp++] = idx } }
        }
        while (sp > 0) {
            val idx = stack[--sp]
            val x = idx % N; val y = idx / N
            for (dy in -1..1) for (dx in -1..1) {
                val xx = x + dx; val yy = y + dy
                if (xx < 0 || yy < 0 || xx >= N || yy >= N) continue
                val j = yy * N + xx
                if (!reach[j] && !sil[j]) { sil[j] = true; stack[sp++] = j }
            }
        }
        val occupied = central >= 77
        val lum = FloatArray(N * N)
        var sum = 0f; var cnt = 0
        for (i in 0 until N * N) if (sil[i]) {
            val p = px[i]
            val v = ((p shr 16 and 255) + (p shr 8 and 255) + (p and 255)) / 765f
            lum[i] = v; sum += v; cnt++
        }
        return CellFeat(sil, lum, occupied, bg, if (cnt > 0) sum / cnt else 0f)
    }

    /** Squares (screen index) whose background differs from the normal light/dark colour: last-move highlight. */
    fun highlights(feats: Array<CellFeat>): List<Int> {
        val l = IntArray(32); val d = IntArray(32)
        var nl = 0; var nd = 0
        for (i in 0 until 64) if ((i % 8 + i / 8) % 2 == 0) l[nl++] = feats[i].bg else d[nd++] = feats[i].bg
        val ml = medianColor(l); val md = medianColor(d)
        return (0 until 64).filter { cdist(feats[it].bg, if ((it % 8 + it / 8) % 2 == 0) ml else md) > 40 }
    }

    fun looksLikeStart(feats: Array<CellFeat>): Boolean =
        (0 until 64).all { feats[it].occupied == (it / 8 < 2 || it / 8 >= 6) }

    /** For a start-position occupancy: is black at the bottom of the screen? null when the two armies look alike. */
    fun startFlipped(feats: Array<CellFeat>): Boolean? {
        val top = (0 until 16).map { feats[it].meanLum }.average()
        val bottom = (48 until 64).map { feats[it].meanLum }.average()
        if (abs(top - bottom) < 0.15) return null
        return top > bottom
    }

    private const val BACK = "RNBQKBNR"

    /** Piece expected on a screen square in the initial position. */
    fun startPiece(screenIdx: Int, flipped: Boolean): Char {
        val row = screenIdx / 8; val col = screenIdx % 8
        val rank = if (flipped) row else 7 - row
        val file = if (flipped) 7 - col else col
        return when (rank) {
            0 -> BACK[file]
            1 -> 'P'
            6 -> 'p'
            7 -> BACK[file].lowercaseChar()
            else -> ' '
        }
    }

    fun learn(feats: Array<CellFeat>, flipped: Boolean): TemplateSet {
        val sil = Array(12) { FloatArray(N * N) }
        val lum = Array(12) { FloatArray(N * N) }
        val cnt = IntArray(12)
        for (i in 0 until 64) {
            val p = PIECES.indexOf(startPiece(i, flipped))
            if (p < 0) continue
            cnt[p]++
            for (k in 0 until N * N) { if (feats[i].sil[k]) sil[p][k] += 1f; lum[p][k] += feats[i].lum[k] }
        }
        for (p in 0 until 12) for (k in 0 until N * N) { sil[p][k] /= cnt[p]; lum[p][k] /= cnt[p] }
        return TemplateSet(sil, lum)
    }

    private fun dist(c: CellFeat, t: TemplateSet, p: Int): Float {
        val ts = t.sil[p]; val tl = t.lum[p]
        var d = 0f
        for (k in 0 until N * N) d += abs((if (c.sil[k]) 1f else 0f) - ts[k]) + abs(c.lum[k] - tl[k])
        return d / (N * N)
    }

    fun recognize(feats: Array<CellFeat>, sets: List<TemplateSet>): Recognition? {
        var best: Recognition? = null
        for ((si, set) in sets.withIndex()) {
            val grid = CharArray(64) { ' ' }
            var sum = 0f; var mx = 0f; var n = 0
            for (i in 0 until 64) {
                if (!feats[i].occupied) continue
                var bd = Float.MAX_VALUE; var bp = 0
                for (p in 0 until 12) { val d = dist(feats[i], set, p); if (d < bd) { bd = d; bp = p } }
                grid[i] = PIECES[bp]
                sum += bd; mx = max(mx, bd); n++
            }
            val avg = if (n > 0) sum / n else 0f
            if (best == null || avg < best.avgDist) best = Recognition(grid, avg, mx, si)
        }
        return best
    }

    /** Sparse colour samples over the board, used to notice that something on it changed. */
    fun signature(f: Frame, b: BoardRect): IntArray {
        val g = 5
        val out = IntArray(64 * g * g)
        var n = 0
        for (cell in 0 until 64) for (sy in 0 until g) for (sx in 0 until g) {
            val x = (b.x + (cell % 8 + (sx + 0.5f) / g) * b.cell).toInt().coerceIn(0, f.w - 1)
            val y = (b.y + (cell / 8 + (sy + 0.5f) / g) * b.cell).toInt().coerceIn(0, f.h - 1)
            out[n++] = f.px[y * f.w + x]
        }
        return out
    }

    /** True when the signatures differ on squares for which [cells] is true (null = all squares). */
    fun differs(a: IntArray, b: IntArray, cells: BooleanArray? = null, invert: Boolean = false): Boolean {
        if (a.size != b.size) return true
        val per = a.size / 64
        var n = 0
        for (i in a.indices) {
            if (cells != null && cells[i / per] == invert) continue
            if (cdist(a[i], b[i]) > 40 && ++n >= 3) return true
        }
        return false
    }
}

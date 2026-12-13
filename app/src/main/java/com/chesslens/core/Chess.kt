package com.chesslens.core

import kotlin.math.abs
import kotlin.math.max

/** Minimal chess rules: enough to validate a recognised position, build a FEN and print engine moves. */
object Chess {
    const val START = "RNBQKBNRPPPPPPPP                                pppppppprnbqkbnr"

    fun isWhite(p: Char) = p in 'A'..'Z'

    /** Does the piece on [from] attack [to] (board: a1 = 0, h8 = 63)? */
    fun attacks(b: CharArray, from: Int, to: Int): Boolean {
        if (from == to) return false
        val p = b[from]
        val df = to % 8 - from % 8
        val dr = to / 8 - from / 8
        return when (p.uppercaseChar()) {
            'P' -> abs(df) == 1 && dr == (if (isWhite(p)) 1 else -1)
            'N' -> (abs(df) == 1 && abs(dr) == 2) || (abs(df) == 2 && abs(dr) == 1)
            'K' -> max(abs(df), abs(dr)) == 1
            'B' -> abs(df) == abs(dr) && clear(b, from, to)
            'R' -> (df == 0 || dr == 0) && clear(b, from, to)
            'Q' -> (df == 0 || dr == 0 || abs(df) == abs(dr)) && clear(b, from, to)
            else -> false
        }
    }

    private fun clear(b: CharArray, from: Int, to: Int): Boolean {
        val sf = Integer.signum(to % 8 - from % 8)
        val sr = Integer.signum(to / 8 - from / 8)
        var s = from + sf + sr * 8
        while (s != to) { if (b[s] != ' ') return false; s += sf + sr * 8 }
        return true
    }

    fun inCheck(b: CharArray, white: Boolean): Boolean {
        val k = b.indexOf(if (white) 'K' else 'k')
        if (k < 0) return false
        return (0 until 64).any { b[it] != ' ' && isWhite(b[it]) != white && attacks(b, it, k) }
    }

    /** null when plausible, otherwise the reason (in Russian, shown to the user). */
    fun problem(b: CharArray): String? {
        if (b.count { it == 'K' } != 1 || b.count { it == 'k' } != 1) return "на доске должно быть по одному королю"
        if ((0 until 8).any { b[it].uppercaseChar() == 'P' || b[56 + it].uppercaseChar() == 'P' }) return "пешка на крайней горизонтали"
        if (b.count { it != ' ' && isWhite(it) } > 16 || b.count { it != ' ' && !isWhite(it) } > 16) return "слишком много фигур"
        if (attacks(b, b.indexOf('K'), b.indexOf('k'))) return "короли стоят рядом"
        return null
    }

    fun fen(b: CharArray, whiteToMove: Boolean, ep: Int = -1): String {
        val sb = StringBuilder()
        for (r in 7 downTo 0) {
            var e = 0
            for (f in 0 until 8) {
                val p = b[r * 8 + f]
                if (p == ' ') e++ else { if (e > 0) { sb.append(e); e = 0 }; sb.append(p) }
            }
            if (e > 0) sb.append(e)
            if (r > 0) sb.append('/')
        }
        sb.append(if (whiteToMove) " w " else " b ")
        var c = ""
        if (b[4] == 'K') { if (b[7] == 'R') c += "K"; if (b[0] == 'R') c += "Q" }
        if (b[60] == 'k') { if (b[63] == 'r') c += "k"; if (b[56] == 'r') c += "q" }
        sb.append(c.ifEmpty { "-" }).append(' ')
        sb.append(if (ep >= 0) sqName(ep) else "-").append(" 0 1")
        return sb.toString()
    }

    fun sqName(s: Int) = "${'a' + s % 8}${'1' + s / 8}"
    fun sq(name: String, at: Int = 0) = (name[at] - 'a') + (name[at + 1] - '1') * 8

    fun apply(b: CharArray, uci: String): CharArray {
        val n = b.copyOf()
        val from = sq(uci); val to = sq(uci, 2)
        val p = n[from]
        if (p.uppercaseChar() == 'K' && abs(to % 8 - from % 8) == 2) {
            val rf = if (to % 8 == 6) from + 3 else from - 4
            val rt = if (to % 8 == 6) from + 1 else from - 1
            n[rt] = n[rf]; n[rf] = ' '
        }
        if (p.uppercaseChar() == 'P' && to % 8 != from % 8 && n[to] == ' ') n[from / 8 * 8 + to % 8] = ' '
        n[to] = if (uci.length > 4) (if (isWhite(p)) uci[4].uppercaseChar() else uci[4].lowercaseChar()) else p
        n[from] = ' '
        return n
    }

    private const val FIG = "♙♘♗♖♕♔"

    /** Short algebraic notation with figurines (no legality-aware disambiguation — good enough for display). */
    fun san(b: CharArray, uci: String): String {
        if (uci.length < 4) return uci
        val from = sq(uci); val to = sq(uci, 2)
        val p = b[from]
        if (p == ' ') return uci
        val t = p.uppercaseChar()
        val sb = StringBuilder()
        if (t == 'K' && abs(to % 8 - from % 8) == 2) {
            sb.append(if (to % 8 == 6) "O-O" else "O-O-O")
        } else if (t == 'P') {
            if (to % 8 != from % 8) sb.append('a' + from % 8).append('x')
            sb.append(sqName(to))
            if (uci.length > 4) sb.append('=').append(FIG["PNBRQK".indexOf(uci[4].uppercaseChar())])
        } else {
            sb.append(FIG["PNBRQK".indexOf(t)])
            val rivals = (0 until 64).filter { it != from && b[it] == p && attacks(b, it, to) }
            if (rivals.isNotEmpty()) {
                if (rivals.none { it % 8 == from % 8 }) sb.append('a' + from % 8) else sb.append('1' + from / 8)
            }
            if (b[to] != ' ') sb.append('x')
            sb.append(sqName(to))
        }
        if (inCheck(apply(b, uci), !isWhite(p))) sb.append('+')
        return sb.toString()
    }

    fun sanLine(b: CharArray, pv: List<String>, plies: Int): String {
        var cur = b
        val out = ArrayList<String>()
        for (m in pv.take(plies)) {
            if (m.length < 4 || cur[sq(m)] == ' ') break
            out.add(san(cur, m)); cur = apply(cur, m)
        }
        return out.joinToString(" ")
    }
}

class Position(val board: CharArray, val whiteToMove: Boolean, val ep: Int, val flipped: Boolean) {
    val fen: String get() = Chess.fen(board, whiteToMove, ep)
}

/**
 * Turns successive recognised grids into full positions: board orientation, side to move, en passant.
 * Side to move comes from (1) the last-move highlight, (2) the difference to the previous position,
 * (3) a guess that it is the turn of the player at the bottom; a king left in check always corrects it.
 */
class PositionTracker {
    private var prev: CharArray? = null
    private var prevWhiteToMove = true
    private var fixedFlip: Boolean? = null

    /** True when the last [update] saw the initial position (its orientation is then certain). */
    var sawStart = false; private set

    /** Fixes the orientation (true = black at the bottom); null = work it out from the pieces. */
    fun setFixedFlip(v: Boolean?) {
        if (fixedFlip == v) return
        fixedFlip = v; prev = null; manualStm = null
    }
    private var manualStm: Boolean? = null
    var flipped = false; private set
    var problem: String? = null; private set

    fun toggleSide() { manualStm = !prevWhiteToMove }

    private fun toBoard(grid: CharArray, fl: Boolean) = CharArray(64) {
        val rank = it / 8; val file = it % 8
        grid[(if (fl) rank else 7 - rank) * 8 + (if (fl) 7 - file else file)]
    }

    private fun toSquare(screenIdx: Int, fl: Boolean): Int {
        val row = screenIdx / 8; val col = screenIdx % 8
        return (if (fl) row else 7 - row) * 8 + (if (fl) 7 - col else col)
    }

    private fun guessFlipped(grid: CharArray): Boolean {
        val b = toBoard(grid, false)
        var s = 0f
        fun avgRank(p: Char): Float? = (0 until 64).filter { b[it] == p }.map { it / 8 }.let { if (it.isEmpty()) null else it.average().toFloat() }
        val wp = avgRank('P'); val bp = avgRank('p')
        if (wp != null && bp != null) s += bp - wp
        val wk = avgRank('K'); val bk = avgRank('k')
        if (wk != null && bk != null) s += (bk - wk) * 0.5f
        if ((0 until 8).any { b[it] == 'p' } || (56 until 64).any { b[it] == 'P' }) s -= 10f
        return s < 0
    }

    fun update(grid: CharArray, highlights: List<Int>): Position? {
        val startW = String(toBoard(grid, false)) == Chess.START
        val startB = String(toBoard(grid, true)) == Chess.START
        sawStart = startW || startB
        flipped = if (startW) false else if (startB) true else fixedFlip ?: guessFlipped(grid)
        val b = toBoard(grid, flipped)
        problem = Chess.problem(b)
        if (problem != null) return null

        val changed = prev == null || !prev.contentEquals(b)
        if (changed) manualStm = null
        var white: Boolean? = null
        var ep = -1
        if (startW || startB) white = true
        if (white == null && highlights.size == 2) {
            val a = toSquare(highlights[0], flipped); val c = toSquare(highlights[1], flipped)
            val to = if (b[a] == ' ' && b[c] != ' ') c else if (b[c] == ' ' && b[a] != ' ') a else -1
            if (to >= 0) {
                val from = if (to == a) c else a
                white = !Chess.isWhite(b[to])
                if (b[to].uppercaseChar() == 'P' && from % 8 == to % 8 && abs(from / 8 - to / 8) == 2) {
                    val enemy = if (Chess.isWhite(b[to])) 'p' else 'P'
                    if ((to % 8 > 0 && b[to - 1] == enemy) || (to % 8 < 7 && b[to + 1] == enemy)) ep = (from + to) / 2
                }
            }
        }
        val p = prev
        if (white == null && p != null) {
            if (!changed) white = prevWhiteToMove
            else {
                val movers = (0 until 64).filter { b[it] != ' ' && b[it] != p[it] }.map { Chess.isWhite(b[it]) }.distinct()
                if (movers.size == 1) white = !movers[0]
            }
        }
        if (white == null) white = !flipped
        manualStm?.let { white = it }
        val wCheck = Chess.inCheck(b, true); val bCheck = Chess.inCheck(b, false)
        if (wCheck && bCheck) { problem = "оба короля под шахом"; return null }
        if (wCheck) white = true
        if (bCheck) white = false
        prev = b
        prevWhiteToMove = white!!
        return Position(b, white!!, ep, flipped)
    }
}

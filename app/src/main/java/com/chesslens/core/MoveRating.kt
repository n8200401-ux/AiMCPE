package com.chesslens.core

import kotlin.math.exp
import kotlin.math.max

/** Engine score from the point of view of one side: centipawns, or moves to mate (negative = getting mated). */
class Score(val mate: Boolean, val value: Int) {
    fun negate() = Score(mate, -value)

    /** Chances to win, 0..100, for the side this score belongs to. */
    val win: Double
        get() = if (mate) (if (value > 0) 100.0 else if (value < 0) 0.0 else 50.0)
        else 50 + 50 * (2 / (1 + exp(-0.00368208 * value)) - 1)

    override fun toString() = if (mate) "M$value" else "%+.2f".format(value / 100.0)
}

/** Move quality, best first. [color] is ARGB. */
enum class MoveClass(val title: String, val symbol: String, val color: Int) {
    BRILLIANT("Бриллиант", "!!", 0xFF19B4A6.toInt()),
    GREAT("Отличный ход", "!", 0xFF4A8BDD.toInt()),
    BEST("Лучший ход", "★", 0xFF6FB23E.toInt()),
    EXCELLENT("Превосходно", "✓", 0xFF8DBB4F.toInt()),
    GOOD("Хороший ход", "✓", 0xFF8C9C80.toInt()),
    INACCURACY("Неточность", "?!", 0xFFF0B32E.toInt()),
    MISTAKE("Ошибка", "?", 0xFFEE8131.toInt()),
    MISS("Упущено", "✗", 0xFFE0625A.toInt()),
    BLUNDER("Зевок", "??", 0xFFD9352E.toInt()),
}

/** A rated move: [lossPct] is how much the mover's winning chances dropped compared with the best move. */
class Rating(
    val move: String,
    val cls: MoveClass,
    val lossPct: Double,
    val best: String,
    /** Scores before (best line) and after the move, both from the mover's point of view. */
    val before: Score,
    val after: Score,
)

/**
 * Rates a move from engine analyses of the positions before and after it, by the loss of winning chances
 * (centipawns mapped to 0..100 %): under 2 % excellent, 5 % good, 10 % inaccuracy, 20 % mistake, more is a
 * blunder — or a miss when the mover was clearly better and still is not worse. The best move becomes
 * "great" when every alternative is much worse, and "brilliant" when it also gives up material.
 */
object MoveRating {
    /** The first move of one engine line and its score, from the point of view of the side to move. */
    class Line(val move: String, val score: Score)

    fun value(p: Char) = when (p.uppercaseChar()) { 'P' -> 1; 'N', 'B' -> 3; 'R' -> 5; 'Q' -> 9; else -> 0 }

    /**
     * [board] is the position before [move]; [before] the engine lines there (best first); [after] the best
     * score in the position after the move, for the side to move there (the opponent), or null when not known.
     */
    fun classify(board: CharArray, move: String, before: List<Line>, after: Score?): Rating? {
        if (before.isEmpty()) return null
        val best = before[0]
        // a line of the same search compares best with played on equal terms; otherwise take the new analysis
        val played = before.firstOrNull { it.move == move }?.score ?: after?.negate() ?: return null
        val winBest = best.score.win
        val winPlayed = played.win
        val loss = max(0.0, winBest - winPlayed)
        val cls = when {
            loss < 2 && winPlayed >= 40 && winBest < 97 && isSacrifice(board, move) -> MoveClass.BRILLIANT
            move == best.move || loss < 0.5 -> {
                val second = before.getOrNull(1)?.score?.win
                if (move == best.move && second != null && winBest - second >= 15 && winBest >= 35 && second <= 85) MoveClass.GREAT
                else MoveClass.BEST
            }
            loss < 2 -> MoveClass.EXCELLENT
            loss < 5 -> MoveClass.GOOD
            winBest >= 70 && winPlayed >= 40 && loss >= 10 -> MoveClass.MISS
            loss < 10 -> MoveClass.INACCURACY
            loss < 20 -> MoveClass.MISTAKE
            else -> MoveClass.BLUNDER
        }
        return Rating(move, cls, loss, best.move, best.score, played)
    }

    /**
     * True when [move] puts a piece where the opponent can take it and come out at least two points of
     * material ahead (counting what the move itself captured).
     */
    fun isSacrifice(b: CharArray, move: String): Boolean {
        if (move.length != 4) return false
        val from = Chess.sq(move); val to = Chess.sq(move, 2)
        val p = b[from]
        if (p == ' ' || p.uppercaseChar() == 'P' || p.uppercaseChar() == 'K') return false
        val white = Chess.isWhite(p)
        val taken = value(b[to])
        val a = Chess.apply(b, move)
        val takers = (0 until 64).filter { s ->
            a[s] != ' ' && Chess.isWhite(a[s]) != white && Chess.attacks(a, s, to) &&
                !Chess.inCheck(Chess.apply(a, Chess.sqName(s) + Chess.sqName(to)), !white)
        }
        if (takers.isEmpty()) return false
        val defended = (0 until 64).any { s -> s != to && a[s] != ' ' && Chess.isWhite(a[s]) == white && Chess.attacks(a, s, to) }
        val gain = if (defended) value(p) - takers.minOf { value(a[it]) } else value(p)
        return gain - taken >= 2
    }

    /** The move that turns [a] into [b], or null when the two boards are not one move apart. */
    fun findMove(a: CharArray, b: CharArray): String? {
        for (from in 0 until 64) {
            val p = a[from]
            if (p == ' ' || b[from] != ' ') continue
            for (to in 0 until 64) {
                val q = b[to]
                if (to == from || q == ' ' || q == a[to] || Chess.isWhite(q) != Chess.isWhite(p)) continue
                val promo = if (p.uppercaseChar() == 'P' && q.uppercaseChar() != 'P') q.lowercaseChar().toString() else ""
                val uci = Chess.sqName(from) + Chess.sqName(to) + promo
                if (Chess.apply(a, uci).contentEquals(b)) return uci
            }
        }
        return null
    }
}

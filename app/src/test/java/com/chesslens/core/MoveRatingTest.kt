package com.chesslens.core

import org.junit.Assert.*
import org.junit.Test

class MoveRatingTest {
    private fun boardOf(fen: String): CharArray {
        val b = CharArray(64) { ' ' }
        fen.substringBefore(' ').split('/').forEachIndexed { i, row ->
            var file = 0
            for (ch in row) if (ch.isDigit()) file += ch - '0' else b[(7 - i) * 8 + file++] = ch
        }
        return b
    }

    private fun cp(v: Int) = Score(false, v)
    private fun lines(vararg l: Pair<String, Score>) = l.map { MoveRating.Line(it.first, it.second) }

    @Test fun winChances() {
        assertEquals(50.0, cp(0).win, 1e-9)
        assertTrue(cp(100).win in 58.0..60.0)
        assertTrue(cp(-300).win < 26)
        assertEquals(100.0, Score(true, 3).win, 1e-9)
        assertEquals(0.0, Score(true, -2).win, 1e-9)
        assertEquals(cp(250).win, 100 - cp(-250).win, 1e-9)
    }

    @Test fun findsPlayedMoves() {
        val s = Chess.START.toCharArray()
        assertEquals("e2e4", MoveRating.findMove(s, Chess.apply(s, "e2e4")))
        assertEquals("g1f3", MoveRating.findMove(s, Chess.apply(s, "g1f3")))
        assertNull(MoveRating.findMove(s, s))
        assertNull(MoveRating.findMove(s, Chess.apply(Chess.apply(s, "e2e4"), "e7e5")))
        val castle = boardOf("r3k2r/8/8/8/8/8/8/R3K2R")
        assertEquals("e1g1", MoveRating.findMove(castle, Chess.apply(castle, "e1g1")))
        assertEquals("e8c8", MoveRating.findMove(castle, Chess.apply(castle, "e8c8")))
        val ep = boardOf("4k3/8/8/3pP3/8/8/8/4K3")
        assertEquals("e5d6", MoveRating.findMove(ep, Chess.apply(ep, "e5d6")))
        val promo = boardOf("4k3/1P6/8/8/8/8/8/4K3")
        assertEquals("b7b8q", MoveRating.findMove(promo, Chess.apply(promo, "b7b8q")))
        assertEquals("b7b8n", MoveRating.findMove(promo, Chess.apply(promo, "b7b8n")))
    }

    @Test fun sacrifices() {
        // Greek gift: the bishop takes h7 with check and the king can take it back
        val greek = boardOf("rnbq1rk1/pppn1ppp/4p3/3pP3/1b1P4/2NB1N2/PPP2PPP/R1BQK2R")
        assertTrue(MoveRating.isSacrifice(greek, "d3h7"))
        // an even trade is not a sacrifice
        val trade = boardOf("4k3/8/2n5/8/8/2N5/8/4K3")
        assertFalse(MoveRating.isSacrifice(trade, "c3d5"))
        // queen to a square only a pawn covers
        val q = boardOf("4k3/8/5p2/8/8/8/8/3QK3")
        assertTrue(MoveRating.isSacrifice(q, "d1e5"))
        assertFalse(MoveRating.isSacrifice(q, "d1d4"))
        // the only taker is pinned to its king: not a real offer
        assertFalse(MoveRating.isSacrifice(boardOf("4k3/8/4p3/8/3N4/8/8/4R1K1"), "d4f5"))
        assertTrue(MoveRating.isSacrifice(boardOf("4k3/8/4p3/8/3N4/8/8/6K1"), "d4f5"))
        assertFalse(MoveRating.isSacrifice(boardOf("4k3/8/8/8/8/8/8/R3K3"), "a1a8"))
    }

    @Test fun classesByLoss() {
        val b = Chess.START.toCharArray()
        val ls = lines("e2e4" to cp(30), "d2d4" to cp(25), "g1f3" to cp(20))
        assertEquals(MoveClass.BEST, MoveRating.classify(b, "e2e4", ls, null)!!.cls)
        assertEquals(MoveClass.BEST, MoveRating.classify(b, "d2d4", ls, null)!!.cls)
        assertEquals(MoveClass.EXCELLENT, MoveRating.classify(b, "c2c4", ls, cp(-12))!!.cls)
        assertEquals(MoveClass.GOOD, MoveRating.classify(b, "b1c3", ls, cp(20))!!.cls)
        assertEquals(MoveClass.INACCURACY, MoveRating.classify(b, "a2a3", ls, cp(60))!!.cls)
        assertEquals(MoveClass.MISTAKE, MoveRating.classify(b, "g2g4", ls, cp(150))!!.cls)
        assertEquals(MoveClass.BLUNDER, MoveRating.classify(b, "f2f3", ls, cp(400))!!.cls)
        assertEquals(MoveClass.BLUNDER, MoveRating.classify(b, "f2f3", ls, Score(true, 2))!!.cls)
        // no analysis of the new position and the move is not among the lines: no rating
        assertNull(MoveRating.classify(b, "h2h4", ls, null))
        assertNull(MoveRating.classify(b, "e2e4", emptyList(), cp(0)))
    }

    @Test fun greatMissAndBrilliant() {
        val b = Chess.START.toCharArray()
        // the only move that keeps the balance
        val only = lines("e2e4" to cp(0), "d2d4" to cp(-250), "g1f3" to cp(-300))
        assertEquals(MoveClass.GREAT, MoveRating.classify(b, "e2e4", only, null)!!.cls)
        // winning, the move keeps only a draw-ish position: a missed chance, not a blunder
        val winning = lines("e2e4" to cp(450), "d2d4" to cp(400))
        val miss = MoveRating.classify(b, "a2a3", winning, cp(-20))!!
        assertEquals(MoveClass.MISS, miss.cls)
        assertEquals("e2e4", miss.best)
        // ...but losing it all is a blunder
        assertEquals(MoveClass.BLUNDER, MoveRating.classify(b, "a2a3", winning, cp(300))!!.cls)
        // the best move giving up a piece
        val greek = boardOf("rnbq1rk1/pppn1ppp/4p3/3pP3/1b1P4/2NB1N2/PPP2PPP/R1BQK2R")
        val sac = lines("d3h7" to cp(180), "e1g1" to cp(40))
        assertEquals(MoveClass.BRILLIANT, MoveRating.classify(greek, "d3h7", sac, null)!!.cls)
        // giving up a piece that loses is just a blunder
        assertEquals(MoveClass.BLUNDER, MoveRating.classify(greek, "d3h7", lines("e1g1" to cp(40)), cp(500))!!.cls)
    }
}

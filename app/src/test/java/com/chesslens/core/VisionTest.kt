package com.chesslens.core

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import kotlin.math.abs

class VisionTest {
    /** javax.imageio is not on the Android compile classpath, so reach it reflectively (tests run on the JVM). */
    private fun load(name: String): Frame {
        val img = Class.forName("javax.imageio.ImageIO").getMethod("read", java.io.InputStream::class.java)
            .invoke(null, javaClass.getResourceAsStream("/$name.png"))!!
        val c = img.javaClass
        val w = c.getMethod("getWidth").invoke(img) as Int
        val h = c.getMethod("getHeight").invoke(img) as Int
        val t = Int::class.javaPrimitiveType
        val px = c.getMethod("getRGB", t, t, t, t, IntArray::class.java, t, t).invoke(img, 0, 0, w, h, null, 0, w) as IntArray
        return Frame(w, h, px)
    }

    private fun board(f: Frame, theme: String): BoardRect {
        val t0 = System.currentTimeMillis()
        val b = BoardDetector.detect(f)
        println("detect $theme: $b in ${System.currentTimeMillis() - t0} ms")
        assertNotNull(b); b!!
        val (x, y, c) = when (theme) {
            "lichess" -> Triple(0f, 650f, 135f)
            "chesscom" -> Triple(0f, 774f, 135f)
            else -> Triple(11f, 472f, 132.25f)
        }
        assertTrue("x ${b.x}", abs(b.x - x) < 1.5f); assertTrue("y ${b.y}", abs(b.y - y) < 1.5f)
        assertTrue("cell ${b.cell}", abs(b.cell - c) < 0.3f)
        return b
    }

    private fun feats(name: String): Array<CellFeat> {
        val f = load(name)
        return Vision.extractAll(f, board(f, name.substringBefore('_')))
    }

    private fun learn(name: String): TemplateSet {
        val ft = feats(name)
        assertTrue(Vision.looksLikeStart(ft))
        val fl = Vision.startFlipped(ft)
        assertEquals(name.endsWith("_b"), fl)
        return Vision.learn(ft, fl!!)
    }

    private val expected = mapOf(
        "start" to "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1",
        "ruy" to "r1bqkbnr/1ppp1ppp/p1n5/1B2p3/4P3/5N2/PPPP1PPP/RNBQK2R w KQkq - 0 1",
        "mid" to "2kr3r/ppp2ppp/2n1bn2/2b1p3/4P1q1/2NP1NP1/PPP2PBP/R1BQ1RK1 b - - 0 1",
        "end" to "8/5pk1/6p1/3Q4/8/6P1/5PK1/3r4 w - - 0 1",
    )

    private fun checkAll(sets: List<TemplateSet>, theme: String, expectSet: Int) {
        val names = (if (theme == "lichess") listOf("start_w", "start_b", "ruy_w", "ruy_b", "mid_b", "end_w")
        else listOf("start_w", "start_b", "ruy_w", "mid_b", "end_w")).map { "${theme}_$it" }
        for (n in names) {
            val ft = feats(n)
            val r = Vision.recognize(ft, sets)!!
            val pos = PositionTracker().update(r.grid, Vision.highlights(ft))
            println("$n: set=${r.setIndex} avg=${r.avgDist} max=${r.maxDist} hl=${Vision.highlights(ft)} fen=${pos?.fen}")
            assertEquals(n, expected[n.split('_')[1]], pos?.fen)
            assertEquals(n, n.endsWith("_b"), pos!!.flipped)
            assertEquals(expectSet, r.setIndex)
            assertTrue(r.avgDist < 0.05f)
        }
    }

    @Test fun lichessFromWhiteCalibration() = checkAll(listOf(learn("lichess_start_w")), "lichess", 0)
    @Test fun lichessFromBlackCalibration() = checkAll(listOf(learn("lichess_start_b")), "lichess", 0)
    @Test fun greenTheme() = checkAll(listOf(learn("green_start_b")), "green", 0)

    // ---- chess.com with a textured ("cracked stone") board and a themed piece set. chesscom_start_w is a real
    // 1080×2400 phone screenshot of the start position (the ChessLens panel included); other positions are put
    // together from its squares.

    private fun boardOf(fen: String): CharArray {
        val b = CharArray(64) { ' ' }
        fen.substringBefore(' ').split('/').forEachIndexed { i, row ->
            var file = 0
            for (ch in row) if (ch.isDigit()) file += ch - '0' else b[(7 - i) * 8 + file++] = ch
        }
        return b
    }

    /** Screen grid (row 0 = top of the screen) of a board indexed a1 = 0. */
    private fun screenGrid(board: CharArray, flipped: Boolean) =
        CharArray(64) { if (flipped) board[(it / 8) * 8 + 7 - it % 8] else board[(7 - it / 8) * 8 + it % 8] }

    /**
     * Draws [board] over the start-position screenshot [f] (board at [r], white at the bottom) by copying
     * squares. A piece comes from where it stands in the start position, from a square of the same colour when
     * there is one; otherwise it is cut out along its outline and laid onto the other square colour.
     */
    private fun render(f: Frame, r: BoardRect, board: CharArray, flipped: Boolean): Frame {
        val cs = r.cell.toInt()
        fun tile(sq: Int): IntArray {
            val x0 = Math.round(r.x + sq % 8 * r.cell); val y0 = Math.round(r.y + (7 - sq / 8) * r.cell)
            return IntArray(cs * cs) { f.px[(y0 + it / cs) * f.w + x0 + it % cs] }
        }
        fun parity(sq: Int) = (sq % 8 + sq / 8) % 2
        val empties = Array(2) { par -> (16 until 48).filter { parity(it) == par }.map { tile(it) } }
        val used = IntArray(2)
        val out = Frame(f.w, f.h, f.px.copyOf())
        for (sq in 0 until 64) {
            val par = parity(sq)
            val p = board[sq]
            val t = if (p == ' ') empties[par][used[par]++ % empties[par].size] else {
                val srcs = (0 until 64).filter { Chess.START[it] == p }
                val same = srcs.firstOrNull { parity(it) == par }
                if (same != null) tile(same) else {
                    // the piece is everything inside its outline: pixels unlike the empty square, holes filled
                    val piece = tile(srcs.first()); val from = empties[1 - par][0]; val to = empties[par][0]
                    val outside = BooleanArray(cs * cs)
                    val stack = ArrayDeque<Int>()
                    for (k in 0 until cs) for (e in intArrayOf(k, (cs - 1) * cs + k, k * cs, k * cs + cs - 1)) {
                        if (!outside[e]) { outside[e] = true; stack.add(e) }
                    }
                    while (stack.isNotEmpty()) {
                        val e = stack.removeLast()
                        for (nb in intArrayOf(e - 1, e + 1, e - cs, e + cs)) {
                            if (nb < 0 || nb >= cs * cs || (nb % cs - e % cs).let { it > 1 || it < -1 }) continue
                            if (!outside[nb] && cdist(piece[nb], from[nb]) <= 40) { outside[nb] = true; stack.add(nb) }
                        }
                    }
                    // keep only the largest blob — the piece; specks of the old square's texture go
                    val comp = IntArray(cs * cs) { -1 }
                    var best = -1; var bestSize = 0; var id = 0
                    for (st in 0 until cs * cs) if (!outside[st] && comp[st] < 0) {
                        var size = 0
                        comp[st] = id; stack.add(st)
                        while (stack.isNotEmpty()) {
                            val e = stack.removeLast(); size++
                            for (nb in intArrayOf(e - 1, e + 1, e - cs, e + cs)) {
                                if (nb < 0 || nb >= cs * cs || (nb % cs - e % cs).let { it > 1 || it < -1 }) continue
                                if (!outside[nb] && comp[nb] < 0) { comp[nb] = id; stack.add(nb) }
                            }
                        }
                        if (size > bestSize) { bestSize = size; best = id }
                        id++
                    }
                    IntArray(cs * cs) { if (comp[it] == best) piece[it] else to[it] }
                }
            }
            val col = if (flipped) 7 - sq % 8 else sq % 8
            val row = if (flipped) sq / 8 else 7 - sq / 8
            val x0 = Math.round(r.x + col * r.cell); val y0 = Math.round(r.y + row * r.cell)
            for (k in 0 until cs * cs) out.px[(y0 + k / cs) * f.w + x0 + k % cs] = t[k]
        }
        return out
    }

    private val chesscomPositions = listOf(
        "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR",
        "rnbqkb1r/1p2pppp/p2p1n2/8/3NP3/2N5/PPP2PPP/R1BQKB1R",
        "r1b2rk1/pp1nqppp/2pbpn2/3p4/2PP4/2NBPN2/PPQ2PPP/R1B2RK1",
        "8/5pk1/6p1/3Q4/8/6P1/5PK1/3r4",
    )

    /** Exact board geometry in chesscom_start_w (squares are cut along it, so no seams appear). */
    private val chesscomBoard = BoardRect(0f, 774f, 135f)

    private fun checkChesscom(sets: List<TemplateSet>, expectSet: Int) {
        val f = load("chesscom_start_w")
        val r = board(f, "chesscom")
        for (flipped in listOf(false, true)) for (fen in chesscomPositions) {
            val g = render(f, chesscomBoard, boardOf(fen), flipped)
            val b = BoardDetector.detect(g)
            val what = "$fen ${if (flipped) "black" else "white"} at the bottom"
            assertTrue("$what: $b", b != null && abs(b.x - r.x) < 1.5f && abs(b.y - r.y) < 1.5f && abs(b.cell - r.cell) < 0.3f)
            val rec = Vision.recognize(Vision.extractAll(g, b!!), sets)!!
            println("chesscom $what: set=${rec.setIndex} avg=${rec.avgDist} max=${rec.maxDist} at $b")
            assertEquals(what, String(screenGrid(boardOf(fen), flipped)), String(rec.grid))
            assertEquals(what, expectSet, rec.setIndex)
            assertTrue(what, rec.avgDist < 0.05f)
        }
    }

    @Test fun chesscomTexturedTheme() {
        val f = load("chesscom_start_w")
        val r = board(f, "chesscom")
        assertEquals(64, BoardDetector.check(f, r))
        checkChesscom(listOf(learn("chesscom_start_w")), 0)
        // calibrating on a game played as black works as well
        val ft = Vision.extractAll(render(f, chesscomBoard, boardOf(chesscomPositions[0]), true), r)
        assertTrue(Vision.looksLikeStart(ft))
        assertEquals(true, Vision.startFlipped(ft))
        checkChesscom(listOf(Vision.learn(ft, true)), 0)
    }

    @Test fun picksMatchingSetAndWritesDefaults() {
        val sets = listOf(learn("lichess_start_w"), learn("green_start_w"), learn("chesscom_start_w"))
        checkAll(sets, "lichess", 0)
        checkAll(sets, "green", 1)
        checkChesscom(sets, 2)
        // wrong theme only: must look clearly worse than the right one
        val r = Vision.recognize(feats("green_mid_b"), sets.take(1))!!
        println("cross-theme avg=${r.avgDist} max=${r.maxDist}")
        System.getProperty("chesslens.defaultsOut")?.let { path ->
            File(path).outputStream().use { TemplateSet.writeAll(sets, it) }
            val back = File(path).inputStream().use { TemplateSet.readAll(it) }
            checkAll(back, "green", 1)
            checkChesscom(back, 2)
        }
    }

    @Test fun signatureNoticesMoves() {
        val f1 = load("lichess_start_w"); val f2 = load("lichess_ruy_w")
        val b = board(f1, "lichess")
        assertFalse(Vision.differs(Vision.signature(f1, b), Vision.signature(f1, b)))
        assertTrue(Vision.differs(Vision.signature(f1, b), Vision.signature(f2, b)))
        assertEquals(64, BoardDetector.check(f1, b))
        assertNull(BoardDetector.detect(Frame(f1.w, 600, f1.px.copyOf(f1.w * 600))))
    }

    @Test fun trackerFollowsMovesWithoutHighlights() {
        fun grid(b: String) = CharArray(64) { b[(7 - it / 8) * 8 + it % 8] }
        val t = PositionTracker()
        assertTrue(t.update(grid(Chess.START), emptyList())!!.whiteToMove)
        val b1 = Chess.apply(Chess.START.toCharArray(), "e2e4")
        assertFalse(t.update(grid(String(b1)), emptyList())!!.whiteToMove)
        val b2 = Chess.apply(b1, "c7c5")
        val p = t.update(grid(String(b2)), emptyList())!!
        assertTrue(p.whiteToMove)
        assertEquals("rnbqkbnr/pp1ppppp/8/2p5/4P3/8/PPPP1PPP/RNBQKBNR w KQkq - 0 1", p.fen)
        t.toggleSide()
        assertFalse(t.update(grid(String(b2)), emptyList())!!.whiteToMove)
    }

    @Test fun san() {
        val b = Chess.START.toCharArray()
        assertEquals("e4", Chess.san(b, "e2e4"))
        assertEquals("♘f3", Chess.san(b, "g1f3"))
        assertEquals("e4 e5 ♘f3", Chess.sanLine(b, listOf("e2e4", "e7e5", "g1f3", "b8c6"), 3))
        val c = CharArray(64) { ' ' }
        c[4] = 'K'; c[7] = 'R'; c[0] = 'R'; c[60] = 'k'; c[52] = 'P'; c[59] = 'r'
        assertEquals("O-O", Chess.san(c, "e1g1"))
        assertEquals("♖d1", Chess.san(c, "a1d1"))
        assertEquals("♖hf1", Chess.san(c.copyOf().also { it[4] = ' '; it[12] = 'K' }, "h1f1"))
        assertEquals("exd8=♕+", Chess.san(c, "e7d8q"))
    }

    /** Our own floating panel lying over a corner of the board must not stop the board from being found. */
    @Test fun boardFoundUnderPanel() {
        for (name in listOf("lichess_ruy_b", "green_mid_b", "lichess_start_w", "chesscom_start_w")) {
            val f = load(name)
            val clean = board(f, name.substringBefore('_'))
            val panel = intArrayOf(20, (clean.y - 150).toInt(), 650, (clean.y + 330).toInt())
            for (y in panel[1] until panel[3]) for (x in panel[0] until panel[2]) f.px[y * f.w + x] = 0x1B1F1D
            val b = BoardDetector.detect(f, panel)
            println("$name under panel: $b best=${BoardDetector.lastBest} (without mask: ${BoardDetector.detect(f)})")
            assertNotNull(b)
            assertTrue(abs(b!!.x - clean.x) < 1.5f && abs(b.y - clean.y) < 1.5f && abs(b.cell - clean.cell) < 0.3f)
            assertTrue(BoardDetector.check(f, b, panel) >= 60)
        }
    }

    @Test fun fixedOrientationFollowsChosenColour() {
        // lone kings + pawns arranged so that the automatic guess would call the board "white at the bottom"
        val screen = CharArray(64) { ' ' }
        screen[4] = 'K'; screen[60] = 'k'; screen[12] = 'P'; screen[52] = 'p'
        val t = PositionTracker()
        assertTrue(t.update(screen, emptyList())!!.flipped)   // white king at the top of the screen
        t.setFixedFlip(false)
        val p = t.update(screen, emptyList())!!
        assertFalse(p.flipped)
        assertEquals('K', p.board[60])
        // the initial position always wins over the fixed orientation
        val start = CharArray(64) { Chess.START[it / 8 * 8 + 7 - it % 8] }        // black at the bottom of the screen
        assertTrue(t.update(start, emptyList())!!.flipped)
        assertTrue(t.sawStart)
    }

    @Test fun blankFrameIsRecognised() {
        val f = Frame(1080, 2000, IntArray(1080 * 2000))
        // status bar icons stay visible above a protected window
        for (y in 10 until 50) for (x in 900 until 1060) f.px[y * f.w + x] = 0xFFFFFF
        assertTrue(Vision.isBlank(f))
        // our own panel must not make a black frame look alive
        for (y in 100 until 500) for (x in 20 until 600) f.px[y * f.w + x] = 0xE0E0E0
        assertFalse(Vision.isBlank(f))
        assertTrue(Vision.isBlank(f, intArrayOf(20, 100, 600, 500)))
        for (n in listOf("green_mid_b", "lichess_end_w", "chesscom_start_w")) assertFalse(n, Vision.isBlank(load(n)))
    }
}

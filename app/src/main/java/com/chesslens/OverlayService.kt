package com.chesslens

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.chesslens.core.BoardDetector
import com.chesslens.core.BoardRect
import com.chesslens.core.Chess
import com.chesslens.core.Frame
import com.chesslens.core.MoveClass
import com.chesslens.core.MoveRating
import com.chesslens.core.Position
import com.chesslens.core.PositionTracker
import com.chesslens.core.Rating
import com.chesslens.core.Score
import com.chesslens.core.TemplateSet
import com.chesslens.core.Vision
import java.io.File
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Captures the screen, finds the chess board, recognises the position and shows Stockfish's three best
 * moves as arrows on the board plus a small draggable panel. Every position is analysed, so each move
 * (of either side) gets a rating — a badge on the board and a line in the panel.
 *
 * Threads: UI work on the main thread; capture + recognition on [work]. Fields marked "work" are only
 * touched from the work thread.
 */
class OverlayService : Service() {
    companion object {
        @Volatile var running = false
        private const val TAG = "ChessLens"
        private const val TICK_MS = 300L
        /** Average template distance below which a recognition is trusted. */
        private const val GOOD = 0.08f
        private val COLORS = intArrayOf(0xFF2EBD59.toInt(), 0xFF3D8BFD.toInt(), 0xFFFF9F1C.toInt())
    }

    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private lateinit var workThread: HandlerThread
    private lateinit var work: Handler
    private val prefs by lazy { getSharedPreferences("cfg", Context.MODE_PRIVATE) }

    private var projection: MediaProjection? = null
    private var vdisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null

    // main-thread UI
    private var arrowView: ArrowView? = null
    private var panel: LinearLayout? = null
    private var engine: Engine? = null
    private lateinit var header: TextView
    private lateinit var status: TextView
    private lateinit var ratingView: TextView
    private val lineViews = ArrayList<TextView>()
    private var panelLp: WindowManager.LayoutParams? = null
    private var dragging = false

    /** Screen rectangle (left, top, right, bottom) of the floating panel; recognition must not look there. */
    @Volatile private var panelRect: IntArray? = null
    private var frames = 0
    private var colorButton: TextView? = null

    /** work: side the user plays — 0 white, 1 black, 2 both (hints for either side). Mirrors the "myColor" pref. */
    private var myColor = -1

    // work-thread state
    private var px = IntArray(0)
    private var frame: Frame? = null
    private var board: BoardRect? = null
    private var lastDetectAt = 0L
    private var arrowsEnabled = true
    private var overlayShown = false
    private var shownAt = 0L
    /** How long after showing the overlay the picture under it may still change (badge animation). */
    private var settleMs = 600L
    private var shownKey = ""
    private var hiddenAt = 0L
    private var cover = BooleanArray(64)
    private var sigRef: IntArray? = null
    private var lastSig: IntArray? = null
    private var lastSigAt = 0L
    private var analyzedSig: IntArray? = null
    private var curPos: Position? = null
    private var curFen: String? = null
    private var curResult: EngineResult? = null
    private var reqId = 0
    private val tracker = PositionTracker()

    /** A move seen on the board that still waits for the analyses needed to rate it. */
    private class Pending(val board: CharArray, val fromFen: String, val move: String, val toFen: String, val white: Boolean, val san: String)
    private class Rated(val p: Pending, val r: Rating, val bestSan: String, val seq: Int) { var animated = false }

    /** work: engine analyses by FEN (the deepest one seen), so that earlier positions can be used to rate moves. */
    private val results = object : LinkedHashMap<String, EngineResult>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, EngineResult>) = size > 40
    }
    private var prevPos: Position? = null
    private var pending: Pending? = null
    /** Last rated move of white [0] and black [1]. */
    private val rated = arrayOfNulls<Rated>(2)
    private var rateSeq = 0
    /** work: the position the engine is working on. */
    private var analyzingFen: String? = null
    private val learned = ArrayList<TemplateSet>()
    private val defaults = ArrayList<TemplateSet>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (projection != null) return START_NOT_STICKY
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        startInForeground()
        try {
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val p = mpm.getMediaProjection(intent.getIntExtra("code", 0), data)!!
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            }, main)
            projection = p
            wm = getSystemService(WINDOW_SERVICE) as WindowManager
            workThread = HandlerThread("chesslens-work").also { it.start() }
            work = Handler(workThread.looper)
            loadTemplates()
            setupCapture()
            setupOverlay()
            running = true
            work.post(tick)
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("run", "Анализ экрана", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "run")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("ChessLens работает")
            .setContentText("Нажмите, чтобы открыть и остановить")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    // ---------------------------------------------------------------- capture

    private fun screenSize(): Point {
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            return Point(b.width(), b.height())
        }
        val p = Point()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealSize(p)
        return p
    }

    @Synchronized
    private fun setupCapture() {
        val size = screenSize()
        val dpi = resources.displayMetrics.densityDpi
        val r = ImageReader.newInstance(size.x, size.y, PixelFormat.RGBA_8888, 2)
        val vd = vdisplay
        if (vd == null) {
            vdisplay = projection!!.createVirtualDisplay(
                "ChessLens", size.x, size.y, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null,
            )
        } else {
            vd.resize(size.x, size.y, dpi)
            vd.surface = r.surface
        }
        reader?.close()
        reader = r
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!running) return
        work.post {
            val s = screenSize()
            val r = reader
            if (r == null || r.width != s.x || r.height != s.y) {
                try { setupCapture() } catch (e: Exception) { Log.e(TAG, "resize failed", e) }
                frame = null; board = null
                hideArrows()
            }
        }
    }

    /** work: pulls the newest screen frame into [frame]. */
    @Synchronized
    private fun grab() {
        val img = try { reader?.acquireLatestImage() } catch (e: Exception) { null } ?: return
        try {
            val w = img.width; val h = img.height
            val plane = img.planes[0]
            val stride = plane.rowStride / 4
            val buf = plane.buffer.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            if (px.size != w * h) px = IntArray(w * h)
            for (y in 0 until h) { buf.position(y * stride); buf.get(px, y * w, w) }
            frame = Frame(w, h, px)
            frames++
        } catch (e: Exception) {
            Log.w(TAG, "grab failed", e)
        } finally {
            img.close()
        }
    }

    // ---------------------------------------------------------------- main loop (work thread)

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            try { step() } catch (e: Exception) { Log.e(TAG, "tick failed", e) }
            work.postDelayed(this, TICK_MS)
        }
    }

    private fun step() {
        grab()
        val f = frame ?: return
        val now = SystemClock.uptimeMillis()
        var b = board
        val pr = panelRect
        // right after hiding the arrows the frame may still contain them — do not judge the board by it
        if (now - hiddenAt < 300) return
        if (Vision.isBlank(f, pr)) {
            board = null; hideArrows()
            curFen = null; curPos = null; curResult = null
            showStatus(
                "Экран приходит чёрным: приложение на экране запрещает запись экрана " +
                    "(так делают, например, банки и некоторые шахматные приложения во время партии). " +
                    "Такие окна ChessLens не видит.\n" +
                    "Если чёрный экран и в других приложениях — остановите ChessLens и запустите заново.",
                clearLines = true,
            )
            return
        }
        if (b != null && !overlayShown && BoardDetector.check(f, b, pr) < 44) { b = null; board = null }
        if (b == null) {
            hideArrows()
            if (now - lastDetectAt < 2000) return
            lastDetectAt = now
            b = BoardDetector.detect(f, pr)
            board = b
            lastSig = null; analyzedSig = null
            if (b == null) {
                curFen = null; curPos = null; curResult = null
                showStatus(
                    "Ищу шахматную доску на экране…\n(кадр ${f.w}×${f.h} №$frames, совпало клеток ${BoardDetector.lastBest}/64)",
                    clearLines = true,
                )
                return
            }
        }
        val sig = Vision.signature(f, b)
        if (overlayShown) {
            // Squares free of arrows are compared with the clean board; squares under arrows with a
            // reference taken once the arrows are on screen. Any difference means the board changed.
            val clean = analyzedSig
            val ref = sigRef
            val changed = when {
                clean == null || Vision.differs(sig, clean, cover, invert = true) -> true
                now - shownAt < settleMs -> { sigRef = sig; false }
                else -> ref != null && Vision.differs(sig, ref, cover, invert = false)
            }
            if (changed) { hideArrows(); lastSig = null }
            return
        }
        val last = lastSig
        if (last == null || Vision.differs(sig, last)) { lastSig = sig; lastSigAt = now; return }
        if (now - lastSigAt < 350) return
        val done = analyzedSig
        if (done != null && !Vision.differs(sig, done)) { refreshOverlay(); return }
        analyzedSig = sig
        recognize(f, b)
    }

    /** If the panel lies over the board, moves it to free space next to the board. Returns true when moved. */
    private fun movePanelOffBoard(f: Frame, b: BoardRect): Boolean {
        val pr = panelRect ?: return false
        if (dragging) return false
        val size = 8 * b.cell
        if (!(pr[0] < b.x + size && pr[2] > b.x && pr[1] < b.y + size && pr[3] > b.y)) return false
        val m = dp(8f)
        val pw = pr[2] - pr[0]
        val ph = pr[3] - pr[1] + dp(110f)   // the panel grows when the three lines and the ratings appear
        var x = pr[0]; var y = pr[1]
        when {
            b.y + size + m + ph <= f.h - dp(48f) -> y = (b.y + size).toInt() + m
            b.y - m - ph >= dp(24f) -> y = b.y.toInt() - m - ph
            b.x + size + m + pw <= f.w -> x = (b.x + size).toInt() + m
            b.x - m - pw >= 0 -> x = b.x.toInt() - m - pw
            else -> return false
        }
        val dx = x - pr[0]; val dy = y - pr[1]
        panelRect = intArrayOf(x, y, x + pw, y + pr[3] - pr[1])
        main.post {
            val p = panel ?: return@post
            val lp = panelLp ?: return@post
            lp.x += dx; lp.y += dy
            try { wm.updateViewLayout(p, lp) } catch (_: Exception) {}
        }
        return true
    }

    private fun recognize(f: Frame, b: BoardRect) {
        if (movePanelOffBoard(f, b)) {
            // look again once the panel has gone from the captured picture
            analyzedSig = null; lastSig = null
            hiddenAt = SystemClock.uptimeMillis() + 300
            return
        }
        val feats = Vision.extractAll(f, b)
        if (Vision.looksLikeStart(feats)) {
            val fl = Vision.startFlipped(feats)
            val r0 = Vision.recognize(feats, learned + defaults)
            if (fl != null && (r0 == null || r0.avgDist >= GOOD)) {
                // unknown piece set shown in the initial position: remember what each piece looks like
                learned.add(0, Vision.learn(feats, fl))
                while (learned.size > 8) learned.removeAt(learned.size - 1)
                saveTemplates()
            }
        }
        val r = Vision.recognize(feats, learned + defaults)
        if (r == null || r.avgDist >= GOOD) {
            curFen = null; curPos = null; curResult = null
            showStatus("Не узнаю этот набор фигур. Откройте начальную позицию — я запомню, как они выглядят.", clearLines = true)
            return
        }
        applyColor(prefs.getInt("myColor", 0))
        val pos = tracker.update(r.grid, Vision.highlights(feats))
        if (tracker.sawStart && myColor != 2 && (myColor == 1) != tracker.flipped) {
            // a new game with the other colour at the bottom: follow it
            val c = if (tracker.flipped) 1 else 0
            prefs.edit().putInt("myColor", c).apply()
            applyColor(c)
            toast(if (c == 1) "Новая партия: вы играете чёрными" else "Новая партия: вы играете белыми")
        }
        if (pos == null) {
            curFen = null; curPos = null; curResult = null
            showStatus("Позиция не распознана: ${tracker.problem}. Уберите панель с доски.", clearLines = true)
            return
        }
        val fen = pos.fen
        val same = fen == curFen
        curPos = pos; curFen = fen
        if (!same) curResult = null
        noteMove(pos)
        val known = results[fen]
        if (known != null && known.done) {
            // analysed before (the same position again, or one seen earlier in the game)
            if (curResult == null) { curResult = known; showResult(pos, known) }
            refreshOverlay()
            return
        }
        if (same && analyzingFen == fen) { refreshOverlay(); return }   // still being analysed
        curResult = null
        val id = ++reqId
        val ms = prefs.getInt("thinkMs", 1500)
        analyzingFen = fen
        // the opponent's positions are analysed too (to rate their moves), but get no hints
        if (hintsFor(pos)) showStatus("Анализирую…", clearLines = false)
        else showStatus("Ход соперника — жду вашего хода.\nЕсли сейчас ваш ход, нажмите ◐", clearLines = true)
        main.post { engine?.analyze(id, fen, ms) }
        refreshOverlay()
    }

    /** work: true when hints are shown for the side to move in [pos]. */
    private fun hintsFor(pos: Position) = myColor == 2 || pos.whiteToMove == (myColor == 0)

    /** work: notices the move that led from the previous position to [pos] and tries to rate it. */
    private fun noteMove(pos: Position) {
        val prev = prevPos
        prevPos = pos
        if (prev != null && prev.board.contentEquals(pos.board)) return
        pending?.let { rate(it, final = true) }
        pending = null
        if (String(pos.board) == Chess.START) {
            // a new game: forget the ratings of the old one
            rated.fill(null)
            showRatings(pop = false)
            return
        }
        if (prev == null) return
        val mv = MoveRating.findMove(prev.board, pos.board) ?: return
        val white = Chess.isWhite(prev.board[Chess.sq(mv)])
        if (white == pos.whiteToMove) return   // contradicts the recognised side to move
        val fromFen = if (prev.whiteToMove == white) prev.fen else Chess.fen(prev.board, white)
        val p = Pending(prev.board, fromFen, mv, pos.fen, white, Chess.san(prev.board, mv))
        pending = p
        rate(p, final = false)
    }

    /**
     * work: rates the pending move once enough is known. A move that is one of the engine's lines in the
     * position before it is rated at once; any other move needs the analysis of the position after it.
     * [final] = a newer move arrived, so use whatever analysis there is.
     */
    private fun rate(p: Pending, final: Boolean) {
        val before = results[p.fromFen]?.takeIf { it.lines.isNotEmpty() && it.lines[0].depth >= 8 } ?: return
        val lines = before.lines.mapNotNull { l -> l.pv.firstOrNull()?.let { MoveRating.Line(it, Score(l.mate, l.value)) } }
        var after: Score? = null
        if (lines.none { it.move == p.move }) {
            val a = results[p.toFen] ?: return
            after = when {
                a.lines.isEmpty() -> if (!a.done) return
                    else if (Chess.inCheck(Chess.apply(p.board, p.move), !p.white)) Score(true, -1) else Score(false, 0)
                a.done || a.lines[0].depth >= 12 || (final && a.lines[0].depth >= 6) -> Score(a.lines[0].mate, a.lines[0].value)
                else -> return
            }
        }
        val r = MoveRating.classify(p.board, p.move, lines, after) ?: return
        if (pending === p) pending = null
        rated[if (p.white) 0 else 1] = Rated(p, r, Chess.san(p.board, r.best), ++rateSeq)
        showRatings(pop = true)
        if (p.toFen == curFen) refreshOverlay()
    }

    /** work: the rated move that led to the position on screen, if ratings are on. */
    private fun shownRating(): Rated? {
        if (!prefs.getBoolean("rateMoves", true)) return null
        val last = rated.filterNotNull().maxByOrNull { it.seq } ?: return null
        return if (last.p.toFen == curFen) last else null
    }

    private fun onEngineResult(res: EngineResult) {
        if (res.lines.isNotEmpty() || res.done) {
            val old = results[res.fen]
            fun depth(r: EngineResult) = r.lines.firstOrNull()?.depth ?: 0
            if (old == null || (res.done && !old.done) || (res.done == old.done && depth(res) >= depth(old))) results[res.fen] = res
        }
        if (res.done && res.fen == analyzingFen) analyzingFen = null
        pending?.let { if (res.fen == it.toFen || res.fen == it.fromFen) rate(it, final = false) }
        val pos = curPos ?: return
        if (res.fen != curFen) return
        if (res.lines.isEmpty() && !res.done) return
        showResult(pos, res)
        if (res.done) { curResult = res; refreshOverlay() }
    }

    private fun showResult(pos: Position, res: EngineResult) {
        if (res.lines.isEmpty()) {
            showStatus(if (Chess.inCheck(pos.board, pos.whiteToMove)) "Мат — партия окончена" else "Пат — ничья", clearLines = true)
        } else showLines(pos, res)
    }

    /**
     * work: puts on the board what belongs to the current position — the hint arrows (on the user's turn,
     * once the analysis is done) and the rating badge of the move that led here — or updates what is shown.
     */
    private fun refreshOverlay() {
        val pos = curPos ?: return
        val b = board ?: return
        if (!overlayShown) {
            // only over the board that was recognised, not one that is changing right now
            val seen = lastSig; val clean = analyzedSig
            if (seen == null || clean == null || Vision.differs(seen, clean)) return
        }
        fun col(s: Int) = if (pos.flipped) 7 - s % 8 else s % 8
        fun row(s: Int) = if (pos.flipped) s / 8 else 7 - s / 8
        val arrows = ArrayList<ArrowView.Arrow>()
        val c = BooleanArray(64)
        val res = curResult
        val lines = if (arrowsEnabled && res != null && hintsFor(pos)) res.lines else emptyList()
        for ((i, line) in lines.withIndex().take(3)) {
            val m = line.pv.firstOrNull() ?: continue
            if (m.length < 4) continue
            val from = Chess.sq(m); val to = Chess.sq(m, 2)
            val a = ArrowView.Arrow(col(from), row(from), col(to), row(to), COLORS[i])
            arrows.add(a)
            for (t in 0..24) {
                val x = a.fromCol + 0.5f + (a.toCol - a.fromCol) * t / 24f
                val y = a.fromRow + 0.5f + (a.toRow - a.fromRow) * t / 24f
                for (dx in -1..1) for (dy in -1..1) {
                    val cx = Math.floor((x + dx * 0.3f).toDouble()).toInt(); val cy = Math.floor((y + dy * 0.3f).toDouble()).toInt()
                    if (cx in 0..7 && cy in 0..7) c[cy * 8 + cx] = true
                }
            }
        }
        val rm = shownRating()
        var badge: ArrowView.Badge? = null
        if (rm != null) {
            val from = Chess.sq(rm.p.move); val to = Chess.sq(rm.p.move, 2)
            badge = ArrowView.Badge(col(from), row(from), col(to), row(to), rm.r.cls, animate = !rm.animated)
            c[row(from) * 8 + col(from)] = true
            c[row(to) * 8 + col(to)] = true
        }
        if (arrows.isEmpty() && badge == null) { hideArrows(); return }
        val key = arrows.joinToString { "${it.fromCol}${it.fromRow}${it.toCol}${it.toRow}" } + "|" + (rm?.seq ?: 0)
        if (overlayShown && key == shownKey) return
        // the previous drawing can stay in the captured picture for a moment: keep its squares covered too
        if (overlayShown) for (i in 0 until 64) c[i] = c[i] || cover[i]
        rm?.animated = true
        cover = c
        sigRef = null
        overlayShown = true
        shownKey = key
        shownAt = SystemClock.uptimeMillis()
        settleMs = if (badge?.animate == true) ArrowView.ANIM_MS + 700 else 600L
        main.post { arrowView?.show(b, arrows, badge) }
    }

    private fun hideArrows() {
        if (!overlayShown) return
        overlayShown = false
        hiddenAt = SystemClock.uptimeMillis()
        shownKey = ""
        main.post { arrowView?.show(null, emptyList()) }
    }

    private fun applyColor(c: Int) {
        if (c == myColor) return
        myColor = c
        tracker.setFixedFlip(if (c == 2) null else c == 1)
        val label = when (c) { 0 -> "♔ Белые"; 1 -> "♚ Чёрные"; else -> "♔♚ Оба" }
        main.post { colorButton?.text = label }
        showRatings(pop = false)
    }

    /** Forces the current screen to be recognised again (after the user corrected orientation / side). */
    private fun reanalyze() {
        hideArrows()
        hiddenAt = SystemClock.uptimeMillis()
        analyzedSig = null
        curFen = null; curResult = null
    }

    // ---------------------------------------------------------------- templates

    private val templateFile by lazy { File(filesDir, "templates.bin") }

    private fun loadTemplates() {
        try { assets.open("default_templates.bin").use { defaults.addAll(TemplateSet.readAll(it)) } } catch (e: Exception) { Log.w(TAG, "no default templates", e) }
        try { if (templateFile.exists()) templateFile.inputStream().use { learned.addAll(TemplateSet.readAll(it)) } } catch (e: Exception) { Log.w(TAG, "bad templates file", e) }
    }

    private fun saveTemplates() {
        try { templateFile.outputStream().use { TemplateSet.writeAll(learned, it) } } catch (e: Exception) { Log.w(TAG, "save failed", e) }
    }

    // ---------------------------------------------------------------- overlay UI

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()

    private fun setupOverlay() {
        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val passive = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        val av = ArrowView(this)
        val alp = WindowManager.LayoutParams(MATCH_PARENT, MATCH_PARENT, type, passive, PixelFormat.TRANSLUCENT)
        alp.gravity = Gravity.TOP or Gravity.START
        // Android 12+ only lets touches pass through overlays that are at most 80 % opaque
        alp.alpha = 0.8f
        if (Build.VERSION.SDK_INT >= 28) {
            alp.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (Build.VERSION.SDK_INT >= 30) alp.fitInsetsTypes = 0
        wm.addView(av, alp)
        arrowView = av

        val eng = Engine(
            this,
            onReady = {},
            onResult = { r -> if (running) work.post { onEngineResult(r) } },
            onError = { msg -> Log.e(TAG, "engine: $msg"); if (running) work.post { showStatus("Ошибка движка: $msg", clearLines = true) } },
        )
        // the engine's WebView must be attached to a window, otherwise the system throttles its timers
        val elp = WindowManager.LayoutParams(1, 1, type, passive, PixelFormat.TRANSLUCENT)
        elp.gravity = Gravity.TOP or Gravity.START
        elp.alpha = 0.01f
        wm.addView(eng.view, elp)
        engine = eng

        val p = LinearLayout(this)
        p.orientation = LinearLayout.VERTICAL
        p.setPadding(dp(10f), dp(8f), dp(10f), dp(6f))
        p.background = GradientDrawable().apply { setColor(0xE61B1F1D.toInt()); cornerRadius = dp(12f).toFloat(); setStroke(dp(1f), 0x55FFFFFF) }
        header = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f; setTypeface(typeface, Typeface.BOLD); text = "♞ ChessLens" }
        p.addView(header, WRAP_CONTENT, WRAP_CONTENT)
        ratingView = TextView(this).apply { setTextColor(0xFFDDE3E0.toInt()); textSize = 13f; maxWidth = dp(260f); visibility = View.GONE; setPadding(0, dp(2f), 0, dp(2f)) }
        p.addView(ratingView, WRAP_CONTENT, WRAP_CONTENT)
        repeat(3) {
            val tv = TextView(this).apply { setTextColor(0xFFB8C0BC.toInt()); textSize = 14f; maxLines = 1; visibility = View.GONE }
            lineViews.add(tv)
            p.addView(tv, WRAP_CONTENT, WRAP_CONTENT)
        }
        status = TextView(this).apply { setTextColor(0xFFB8C0BC.toInt()); textSize = 12f; maxWidth = dp(230f); text = "Запуск движка…" }
        p.addView(status, WRAP_CONTENT, WRAP_CONTENT)
        val buttons = LinearLayout(this)
        fun button(label: String, onClick: () -> Unit) {
            val t = TextView(this).apply {
                text = label; textSize = 18f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
                setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
                setOnClickListener { onClick() }
            }
            buttons.addView(t, WRAP_CONTENT, WRAP_CONTENT)
        }
        colorButton = TextView(this).apply {
            textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
            background = GradientDrawable().apply { setColor(0x33FFFFFF); cornerRadius = dp(8f).toFloat() }
            text = when (prefs.getInt("myColor", 0)) { 0 -> "♔ Белые"; 1 -> "♚ Чёрные"; else -> "♔♚ Оба" }
            setOnClickListener {
                prefs.edit().putInt("myColor", (prefs.getInt("myColor", 0) + 1) % 3).apply()
                work.post { reanalyze() }
            }
        }
        buttons.gravity = Gravity.CENTER_VERTICAL
        buttons.addView(colorButton, WRAP_CONTENT, WRAP_CONTENT)
        button("◐") { work.post { tracker.toggleSide(); reanalyze() } }
        button("➤") { work.post { arrowsEnabled = !arrowsEnabled; refreshOverlay() } }
        button("📷") { work.post { saveDebugShot() } }
        button("✕") { stopSelf() }
        p.addView(buttons, WRAP_CONTENT, WRAP_CONTENT)

        val plp = WindowManager.LayoutParams(
            WRAP_CONTENT, WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT,
        )
        plp.gravity = Gravity.TOP or Gravity.START
        plp.x = dp(8f); plp.y = dp(36f)
        panelLp = plp
        val loc = IntArray(2)
        p.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            v.getLocationOnScreen(loc)
            panelRect = intArrayOf(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
        }
        p.viewTreeObserver.addOnGlobalLayoutListener {
            p.getLocationOnScreen(loc)
            panelRect = intArrayOf(loc[0], loc[1], loc[0] + p.width, loc[1] + p.height)
        }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        p.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = plp.x; startY = plp.y; dragging = true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    p.getLocationOnScreen(loc)
                    panelRect = intArrayOf(loc[0], loc[1], loc[0] + p.width, loc[1] + p.height)
                    work.post { analyzedSig = null }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(e.rawX - downX) + abs(e.rawY - downY) > dp(4f)) {
                        plp.x = startX + (e.rawX - downX).toInt(); plp.y = startY + (e.rawY - downY).toInt()
                        wm.updateViewLayout(p, plp)
                        p.getLocationOnScreen(loc)
                        panelRect = intArrayOf(loc[0], loc[1], loc[0] + p.width, loc[1] + p.height)
                    }
                }
            }
            true
        }
        wm.addView(p, plp)
        panel = p
    }

    /** Saves exactly what the app sees (with the detected board outlined) to the gallery, for troubleshooting. */
    private fun saveDebugShot() {
        val f = frame
        if (f == null) { toast("Кадр с экрана ещё не получен"); return }
        try {
            val out = IntArray(f.w * f.h) { val p = f.px[it]; (0xFF shl 24) or (p and 0xFF shl 16) or (p and 0xFF00) or (p shr 16 and 0xFF) }
            val bmp = Bitmap.createBitmap(out, f.w, f.h, Bitmap.Config.ARGB_8888).copy(Bitmap.Config.ARGB_8888, true)
            board?.let { b ->
                val paint = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 4f; color = Color.RED }
                val c = Canvas(bmp)
                for (i in 0..8) {
                    c.drawLine(b.x + i * b.cell, b.y, b.x + i * b.cell, b.y + 8 * b.cell, paint)
                    c.drawLine(b.x, b.y + i * b.cell, b.x + 8 * b.cell, b.y + i * b.cell, paint)
                }
            }
            val name = "chesslens_${System.currentTimeMillis()}.png"
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ChessLens")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
                contentResolver.openOutputStream(uri)!!.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                toast("Снимок сохранён: Галерея → Pictures/ChessLens")
            } else {
                val file = File(getExternalFilesDir(null), name)
                file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                toast("Снимок сохранён: $file")
            }
        } catch (e: Exception) {
            Log.e(TAG, "debug shot failed", e)
            toast("Не удалось сохранить снимок: ${e.message}")
        }
    }

    private fun toast(text: String) = main.post { Toast.makeText(this, text, Toast.LENGTH_LONG).show() }

    private fun showStatus(text: String, clearLines: Boolean) = main.post {
        if (panel == null) return@post
        status.text = text
        status.visibility = View.VISIBLE
        if (clearLines) { header.text = "♞ ChessLens"; lineViews.forEach { it.visibility = View.GONE } }
    }

    private fun evalText(line: EngineLine, whiteToMove: Boolean): String {
        val v = if (whiteToMove) line.value else -line.value
        return if (line.mate) (if (v > 0) "+M" else "−M") + abs(v)
        else (if (v >= 0) "+" else "−") + "%.2f".format(abs(v) / 100f)
    }

    private fun showLines(pos: Position, res: EngineResult) {
        val hints = hintsFor(pos)
        val side = if (!hints) "Ход соперника" else if (pos.whiteToMove) "Ход белых" else "Ход чёрных"
        val head = "$side · ${evalText(res.lines[0], pos.whiteToMove)} · гл. ${res.lines[0].depth}"
        val rows = (if (hints) res.lines.take(3) else emptyList()).mapIndexed { i, l ->
            val sb = SpannableStringBuilder()
            val first = "${i + 1}. ${Chess.san(pos.board, l.pv.first())}"
            sb.append(first)
            sb.setSpan(ForegroundColorSpan(COLORS[i]), 0, first.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), 0, first.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append("  ").append(evalText(l, pos.whiteToMove))
            if (l.pv.size > 1) sb.append("  ").append(Chess.sanLine(Chess.apply(pos.board, l.pv.first()), l.pv.drop(1), 2))
            sb
        }
        main.post {
            if (panel == null) return@post
            header.text = head
            status.visibility = if (res.done || !hints) View.GONE else View.VISIBLE
            for ((i, tv) in lineViews.withIndex()) {
                if (i < rows.size) { tv.text = rows[i]; tv.visibility = View.VISIBLE } else tv.visibility = View.GONE
            }
        }
    }

    /** Panel lines with the ratings of the last move of each side, newest first; [pop] animates a new one in. */
    private fun showRatings(pop: Boolean) {
        val list = if (prefs.getBoolean("rateMoves", true)) rated.filterNotNull().sortedByDescending { it.seq } else emptyList()
        val text = SpannableStringBuilder()
        for ((i, m) in list.withIndex()) {
            if (i > 0) text.append('\n')
            val cls = m.r.cls
            val who = when {
                myColor == 2 -> if (m.p.white) "белые" else "чёрные"
                (myColor == 0) == m.p.white -> "вы"
                else -> "соперник"
            }
            val s0 = text.length
            text.append(" ").append(cls.symbol).append(" ")
            text.setSpan(BackgroundColorSpan(cls.color), s0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.setSpan(ForegroundColorSpan(Color.WHITE), s0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.setSpan(StyleSpan(Typeface.BOLD), s0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.append(" ")
            val s1 = text.length
            text.append(cls.title)
            text.setSpan(ForegroundColorSpan(cls.color), s1, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.setSpan(StyleSpan(Typeface.BOLD), s1, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.append(" · ").append(who).append(": ").append(m.p.san)
            if (cls.ordinal >= MoveClass.INACCURACY.ordinal) text.append(" (лучше ").append(m.bestSan).append(")")
        }
        main.post {
            if (panel == null) return@post
            if (text.isEmpty()) { ratingView.visibility = View.GONE; return@post }
            ratingView.text = text
            ratingView.visibility = View.VISIBLE
            if (pop) {
                ratingView.animate().cancel()
                ratingView.pivotX = 0f
                ratingView.pivotY = 0f
                ratingView.scaleX = 0.6f; ratingView.scaleY = 0.6f; ratingView.alpha = 0.2f
                ratingView.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(380).setInterpolator(OvershootInterpolator(2.5f)).start()
            }
        }
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacksAndMessages(null)
        try { arrowView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { panel?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { engine?.let { wm.removeView(it.view); it.destroy() } } catch (_: Exception) {}
        arrowView = null; panel = null; engine = null; colorButton = null
        if (::workThread.isInitialized) workThread.quitSafely()
        try { vdisplay?.release() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        synchronized(this) { try { reader?.close() } catch (_: Exception) {}; reader = null }
        projection = null
        super.onDestroy()
    }
}

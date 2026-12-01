// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Neo-Desktop
package org.dmodem.app.android.terminal

import org.dmodem.app.terminal.Key
import org.dmodem.app.terminal.Line
import org.dmodem.app.terminal.LineSize
import org.dmodem.app.terminal.Style
import org.dmodem.app.terminal.TermImage
import org.dmodem.app.terminal.TermTheme
import org.dmodem.app.terminal.TerminalEmulator
import org.dmodem.app.terminal.UrlFinder
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import androidx.core.net.toUri
import android.text.InputType
import android.util.AttributeSet
import android.util.TypedValue
import android.view.ActionMode
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.OverScroller
import org.dmodem.app.android.settings.CursorShape
import org.dmodem.app.android.settings.TerminalSettings
import org.dmodem.app.android.settings.VolumeKeys
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * The terminal's screen: draws the session's emulator, takes the keys
 * (the soft keyboard's and a hardware keyboard's) to it, scrolls back,
 * zooms with a pinch, selects and copies text, and opens links.
 */
class TerminalView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var session: TerminalSession? = null
        set(v) {
            field?.onChange = null
            field?.onClipboard = null
            field = v
            v?.onChange = { postRedraw() }
            v?.onClipboard = { text -> post { remoteCopy(text) } }
            syncEmulator()
            resizeEmulator()
            invalidate()
        }

    /** the emulator told what it reports: the cell's size in pixels, the colours shown */
    private fun syncEmulator() {
        val e = session?.emulator ?: return
        val t = theme
        synchronized(e) {
            e.setCellPixels(kotlin.math.round(cellW).toInt(), kotlin.math.round(cellH).toInt())
            e.defaultColor = { i ->
                when (i) {
                    256 -> t.fgArgb
                    257 -> t.bgArgb
                    258 -> t.cursorArgb
                    else -> t.argb(i, true)
                }
            }
        }
    }

    var settings = TerminalSettings()
        private set
    private var theme = TermTheme.VGA

    /** the user pinched: the new size (sp), to keep (fixed columns are turned off by it) */
    var onFontSizeChanged: ((Float) -> Unit)? = null

    // the text's metrics
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.MONOSPACE }
    // (shapes on whole pixels, not anti-aliased: no seams between cells)
    private val fillPaint = Paint().apply { isAntiAlias = false }
    private var fontPx = 0f
    private var cellW = 1f
    private var cellH = 1f
    private var ascent = 0f

    /** the rows scrolled back into the history (0: the live screen) */
    private var scrollRows = 0
    private var scrollRemainder = 0f
    private val scroller = OverScroller(context)

    // blinking
    private var blinkOn = true
    private val blink = object : Runnable {
        /** the blink's phase flipped and the screen redrawn, again in [BLINK_MS] */
        override fun run() {
            blinkOn = !blinkOn
            invalidate()
            postDelayed(this, BLINK_MS)
        }
    }

    // the selection: rows as the emulator's line() has them
    private var selecting = false
    private var selStartRow = 0
    private var selStartCol = 0
    private var selEndRow = 0
    private var selEndCol = 0
    private var actionMode: ActionMode? = null
    private var linkAtPress: String? = null
    /** the question shown now (a clipboard write or a link): one at a time, the others ignored */
    private var question: android.app.AlertDialog? = null

    @Volatile
    private var redrawPosted = false

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        contentDescription = "Terminal"
        applySettings(settings)
    }

    private var regularFace: Typeface = Typeface.MONOSPACE
    private var boldFace: Typeface? = null

    /** the settings applied: the font, theme and the modem session's keys and echo, the cells measured and the emulator resized */
    fun applySettings(s: TerminalSettings) {
        val fontChanged = s.font != settings.font || s.ligatures != settings.ligatures || boldFace == null
        val sizeChanged = fontChanged || s.fontSize != settings.fontSize || s.fixedColumns != settings.fixedColumns
        settings = s
        if (fontChanged) {
            regularFace = FontCache.typeface(context, s.font, false)
            boldFace = if (s.font.hasBold) FontCache.typeface(context, s.font, true) else null
            textPaint.typeface = regularFace
            // (ligatures off: one glyph per cell, as a terminal has it)
            textPaint.fontFeatureSettings = if (s.ligatures) null else "'liga' 0, 'calt' 0, 'clig' 0, 'dlig' 0"
        }
        theme = TermTheme.byId(s.themeId)
        keepScreenOn = s.keepScreenOn
        session?.let {
            // (the keys and the echo are the modem session's from the settings; a
            // connection has its entry's)
            if (it.kind == TerminalSession.Kind.MODEM) {
                it.keys.backspace = s.backspace
                it.keys.enter = s.enter
                it.localEcho = s.localEcho
            }
            it.zmodemZstd = s.zmodemZstd
            synchronized(it.emulator) {
                it.emulator.historyMax = s.scrollback
                it.emulator.answerback = s.answerback
                if (it.emulator.addLineFeeds != s.addLineFeeds) it.emulator.addLineFeeds = s.addLineFeeds
                it.emulator.sevenBit = s.sevenBit
                it.emulator.wrapLines = s.wrapLines
            }
        }
        if (sizeChanged || fontPx == 0f) measureFont()
        syncEmulator()
        resizeEmulator()
        restartBlink()
        invalidate()
    }

    // ------------------------------------------------------------------
    // size

    /** the font's size (from the settings, or to fit the fixed columns in the width) and the cell's from it */
    private fun measureFont() {
        val w = width
        // (the remote's DECCOLM, 80 or 132, over the settings')
        val fixed = fittedColumns.takeIf { it > 0 } ?: settings.fixedColumns
        fontPx = if (fixed > 0 && w > 0) {
            // the size whose cells fit the columns in the width
            textPaint.textSize = 100f
            val per = textPaint.measureText("M") / 100f
            w / (fixed * per)
        } else {
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, settings.fontSize, resources.displayMetrics)
        }
        fontPx = fontPx.coerceIn(4f, 200f)
        textPaint.textSize = fontPx
        cellW = textPaint.measureText("M")
        // the font's ascent and descent, or its glyphs' ink where that goes beyond them
        // (some fonts declare less than they draw: OpenDyslexic)
        val fm = textPaint.fontMetrics
        val ink = Rect()
        textPaint.getTextBounds(METRIC_SAMPLE, 0, METRIC_SAMPLE.length, ink)
        val up = max(-fm.ascent, -ink.top.toFloat())
        val down = max(fm.descent, ink.bottom.toFloat())
        cellH = floor(up + down + 0.5f).coerceAtLeast(1f)
        ascent = up
        // (a machine's bitmap glyphs in cells of their shape, square for 8x8, twice as tall for a VGA's 8x16; the font's text centred in them)
        if (fittedGlyphs > 0) {
            cellH = floor(cellW * fittedGlyphs / 8 + 0.5f).coerceAtLeast(1f)
            ascent = (cellH - (up + down)) / 2 + up
        }
    }

    /** the cells measured again and the emulator fitted to the new size */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        measureFont()
        syncEmulator()
        resizeEmulator()
    }

    /** the emulator (and the far end) told the columns and rows that fit the view */
    private fun resizeEmulator() {
        val s = session ?: return
        if (width <= 0 || height <= 0) return
        val cols = max(1, (width / cellW).toInt())
        val fit = max(1, (height / cellH).toInt())
        // (no more than the machine's screen had: a Commodore's 25)
        val asked = synchronized(s.emulator) { s.emulator.requestedRows }
        val rows = if (asked > 0) min(fit, asked) else fit
        s.resize(cols, rows)
        scrollRows = scrollRows.coerceIn(0, historySize())
    }

    /** the scrollback's rows, 0 without a session */
    private fun historySize(): Int = session?.let { synchronized(it.emulator) { it.emulator.historySize } } ?: 0

    // ------------------------------------------------------------------
    // drawing

    /** a redraw on the next frame, at most one waiting (any thread) */
    private fun postRedraw() {
        if (redrawPosted) return
        redrawPosted = true
        postOnAnimation {
            redrawPosted = false
            fitRequestedColumns()
            invalidate()
        }
    }

    /** the columns the remote asked for (DECCOLM) that the font is fitted to, 0 for none */
    private var fittedColumns = 0

    /** the bitmap glyphs' height the cells are fitted to (8 wide), 0 for none */
    private var fittedGlyphs = 0
    /** the rows the screen was fitted to at most, 0 for none */
    private var fittedRows = 0

    /** the font fitted again if the remote asked for other columns (DECCOLM), or the profile for its own size and glyphs */
    private fun fitRequestedColumns() {
        val e = session?.emulator ?: return
        val (asked, glyphs, rows) = synchronized(e) { Triple(e.requestedColumns, e.glyphs?.height ?: 0, e.requestedRows) }
        if (asked == fittedColumns && glyphs == fittedGlyphs && rows == fittedRows) return
        fittedColumns = asked
        fittedGlyphs = glyphs
        fittedRows = rows
        measureFont()
        syncEmulator()
        resizeEmulator()
    }

    /** the background, then the visible rows (scrolled back or live) and the cursor if it shows */
    override fun onDraw(canvas: Canvas) {
        val s = session
        val e = s?.emulator
        drawing = e
        // (the view's own bounds: drawColor() would fill whatever clip it was given)
        fillPaint.color = if (reverse()) color(Style.DEFAULT_FG, true) else color(Style.DEFAULT_BG, false)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fillPaint)
        if (e == null) return
        synchronized(e) {
            scrollRows = scrollRows.coerceIn(0, e.historySize)
            val rev = e.reverseVideo
            for (r in 0 until e.rows) {
                val row = r - scrollRows
                if (row < -e.historySize) continue
                drawLine(canvas, e.line(row), row, r * cellH, rev)
            }
            if (scrollRows == 0 && e.cursorVisible && (blinkOn || !settings.cursorBlink || !hasFocus())) {
                drawCursor(canvas, e)
            }
        }
    }

    /** whether the remote turned on reverse video (DECSCNM) */
    private fun reverse(): Boolean = session?.let { synchronized(it.emulator) { it.emulator.reverseVideo } } ?: false

    /** the emulator being drawn: its own colours (OSC 4, 10, 11) over the theme's */
    private var drawing: TerminalEmulator? = null

    /** a colour as shown: the remote's for it if it set one, else the theme's */
    private fun color(c: Int, isFg: Boolean): Int {
        val e = drawing
        if (e != null) {
            val i = when {
                c == Style.DEFAULT_FG -> 256
                c == Style.DEFAULT_BG -> 257
                c and Style.RGB == 0 && c in 0..255 -> c
                else -> -1
            }
            if (i >= 0) {
                val o = e.colorOverride(i)
                if (o != TerminalEmulator.NO_COLOR) return o
            }
        }
        return theme.argb(c, isFg)
    }

    private val runText = StringBuilder()

    /**
     * A line: its cells, or for one of double width or height its first
     * half's, drawn twice the size (only the top or bottom half of a
     * double-height one shows on its row).
     */
    private fun drawLine(c: Canvas, line: Line, row: Int, y: Float, rev: Boolean) {
        val size = line.size
        if (size == LineSize.SINGLE) {
            drawCells(c, line, row, y, rev, min(line.cols, (width / cellW).toInt() + 1))
            return
        }
        c.save()
        c.clipRect(0f, y, width.toFloat(), y + cellH)
        // (the line's y drawn at its own row, its bottom half's a row higher)
        c.translate(0f, if (size == LineSize.DOUBLE_BOTTOM) y - cellH else y)
        c.scale(2f, if (size == LineSize.DOUBLE_WIDTH) 1f else 2f)
        c.translate(0f, -y)
        drawCells(c, line, row, y, rev, min(line.cols / 2, (width / cellW / 2).toInt() + 1))
        c.restore()
    }

    /** a line's first [cols] cells in runs of one look: background, then text, then any images */
    private fun drawCells(c: Canvas, line: Line, row: Int, y: Float, rev: Boolean, cols: Int) {
        var x = 0
        while (x < cols) {
            val st = line.styles[x]
            val sel = isSelected(row, x)
            resolve(st, rev xor sel)
            val fg = resolvedFg
            // a run of the same look
            var end = x + 1
            while (end < cols && line.styles[end] == st && isSelected(row, end) == sel) end++
            fillPaint.color = resolvedBg
            c.drawRect(px(x), y, px(end), y + cellH, fillPaint)
            drawText(c, line, x, end, y, st, fg)
            x = end
        }
        if (line.extras != null) drawImages(c, line, cols, y)
    }

    /** the images' tiles in a line's cells, each scaled from the cell size it was placed at to this one */
    private fun drawImages(c: Canvas, line: Line, cols: Int, y: Float) {
        for (x in 0 until cols) {
            val t = line.extra(x)?.image ?: continue
            val img = t.image
            val bmp = bitmapOf(img) ?: continue
            val sx = t.tx * img.cellWidth
            val sy = t.ty * img.cellHeight
            if (sx >= img.width || sy >= img.height) continue
            val sw = min(img.cellWidth, img.width - sx)
            val sh = min(img.cellHeight, img.height - sy)
            srcRect.set(sx, sy, sx + sw, sy + sh)
            val left = px(x)
            dstRect.set(left, y, left + (px(x + 1) - left) * sw / img.cellWidth, y + cellH * sh / img.cellHeight)
            c.drawBitmap(bmp, srcRect, dstRect, imagePaint)
        }
    }

    private val srcRect = Rect()
    private val dstRect = android.graphics.RectF()
    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    /** the images' bitmaps, made once each (gone with their images) */
    private val bitmaps = java.util.WeakHashMap<TermImage, android.graphics.Bitmap>()

    /** [img]'s bitmap, made the first time; null if it can't be */
    private fun bitmapOf(img: TermImage): android.graphics.Bitmap? =
        bitmaps[img] ?: runCatching {
            android.graphics.Bitmap.createBitmap(img.pixels, img.width, img.height, android.graphics.Bitmap.Config.ARGB_8888)
        }.getOrNull()?.also { bitmaps[img] = it }

    /** iCE colours: the user's setting, or the remote's request (SyncTERM's CSI ? 33 h) */
    private fun ice(): Boolean = settings.iceColors || drawing?.iceColors == true

    private var resolvedFg = 0
    private var resolvedBg = 0

    /** a cell's colours (ARGB) into resolvedFg and resolvedBg: bold as bright, iCE colours, inverse */
    private fun resolve(st: Long, invert: Boolean) {
        val a = Style.attrs(st)
        var fg = Style.fg(st)
        var bg = Style.bg(st)
        if (a and Style.BOLD != 0 && settings.boldBright && fg in 0..7) fg += 8
        if (ice() && a and Style.BLINK != 0 && bg in 0..7) bg += 8
        var f = color(fg, true)
        var b = color(bg, false)
        if ((a and Style.INVERSE != 0) != invert) {
            val t = f; f = b; b = t
        }
        if (a and Style.FAINT != 0) f = (f and 0x00ffffff) or (0x99 shl 24)
        resolvedFg = f
        resolvedBg = b
    }

    /** a run's text in [fg] with its attributes: bold, italic, box drawing, wide characters, the underlines, overline and strike */
    private fun drawText(c: Canvas, line: Line, from: Int, to: Int, y: Float, st: Long, fg: Int) {
        val a = Style.attrs(st)
        if (a and Style.INVISIBLE != 0) return
        if (a and Style.BLINK != 0 && !ice() && !blinkOn) return
        textPaint.color = fg
        fillPaint.color = fg
        // bold glyphs (not only bright colours): the font's bold face, or the paint's
        val heavy = a and Style.BOLD != 0 && !(settings.boldBright && Style.fg(st) in 0..7)
        val bf = boldFace
        textPaint.typeface = if (heavy && bf != null) bf else regularFace
        textPaint.isFakeBoldText = heavy && bf == null
        textPaint.textSkewX = if (a and Style.ITALIC != 0) -0.2f else 0f
        runText.setLength(0)
        var runStart = from
        var runCells = 0
        // the text gathered so far drawn, and a new run from at
        fun flush(at: Int) {
            if (runText.isNotEmpty()) drawRun(c, runText, runStart, runCells, y)
            runText.setLength(0)
            runCells = 0
            runStart = at
        }
        for (x in from until to) {
            val cp = line.chars[x]
            if (cp == 0 || cp == ' '.code || cp == Line.WIDE_TAIL) {
                flush(x + 1)
                continue
            }
            val g = drawing?.glyphFor(cp)
            if (g != null) {
                flush(x + 1)
                drawGlyph(c, g, cp, px(x), y, px(x + 1) - px(x))
                continue
            }
            if (settings.drawBoxes && BoxDrawing.handles(cp)) {
                flush(x + 1)
                BoxDrawing.draw(c, cp, px(x), y, px(x + 1) - px(x), cellH, fillPaint)
                continue
            }
            // a wide character, or one with combining marks: on its own, in its cells
            val marks = line.extra(x)?.combining
            val wide = x + 1 < line.cols && line.chars[x + 1] == Line.WIDE_TAIL
            if (wide || marks != null) {
                flush(x + 1)
                cluster.setLength(0)
                cluster.appendCodePoint(cp)
                marks?.forEach { cluster.appendCodePoint(it) }
                drawCluster(c, cluster, x, if (wide) 2 else 1, y)
                continue
            }
            if (runText.isEmpty()) runStart = x
            runText.appendCodePoint(cp)
            runCells++
        }
        flush(to)
        textPaint.typeface = regularFace
        textPaint.isFakeBoldText = false
        val thin = max(1f, floor(cellH / 14f))
        when {
            a and Style.DOUBLE_UNDERLINE != 0 -> {
                c.drawRect(px(from), y + cellH - thin, px(to), y + cellH, fillPaint)
                c.drawRect(px(from), y + cellH - 3 * thin, px(to), y + cellH - 2 * thin, fillPaint)
            }
            a and Style.CURLY_UNDERLINE != 0 -> drawCurly(c, px(from), px(to), y + cellH - 2 * thin, thin)
            a and Style.UNDERLINE != 0 -> c.drawRect(px(from), y + cellH - thin, px(to), y + cellH, fillPaint)
        }
        if (a and Style.OVERLINE != 0) {
            c.drawRect(px(from), y, px(to), y + thin, fillPaint)
        }
        if (a and Style.STRIKE != 0) {
            c.drawRect(px(from), floor(y + cellH / 2), px(to), floor(y + cellH / 2) + thin, fillPaint)
        }
    }

    /** [cp]'s bitmap glyph in [g] filling the cell at ([left], [y]), [w] wide, in fillPaint's colour: each row's runs of pixels as one rectangle */
    private fun drawGlyph(c: Canvas, g: org.dmodem.app.terminal.BitmapFont, cp: Int, left: Float, y: Float, w: Float) {
        val h = g.height
        val gw = g.width
        val high = 1 shl (gw - 1)
        for (r in 0 until h) {
            val bits = g.row(cp, r)
            if (bits == 0) continue
            val top = y + floor(r * cellH / h)
            val bottom = y + floor((r + 1) * cellH / h)
            var col = 0
            while (col < gw) {
                if (bits and (high ushr col) == 0) { col++; continue }
                val start = col
                while (col < gw && bits and (high ushr col) != 0) col++
                c.drawRect(left + floor(start * w / gw), top, left + floor(col * w / gw), bottom, fillPaint)
            }
        }
    }

    private val cluster = StringBuilder()
    private val wave = android.graphics.Path()

    /** a curly underline: a wave a cell's width long each period */
    private fun drawCurly(c: Canvas, left: Float, right: Float, mid: Float, thin: Float) {
        wave.reset()
        val amp = max(1f, thin * 1.5f)
        val step = cellW / 2
        wave.moveTo(left, mid)
        var x = left
        var up = true
        while (x < right) {
            val nx = min(x + step, right)
            wave.quadTo((x + nx) / 2, mid + if (up) -amp * 2 else amp * 2, nx, mid)
            x = nx
            up = !up
        }
        fillPaint.style = Paint.Style.STROKE
        fillPaint.strokeWidth = thin
        fillPaint.isAntiAlias = true
        c.drawPath(wave, fillPaint)
        fillPaint.isAntiAlias = false
        fillPaint.style = Paint.Style.FILL
    }

    /** a character with its marks (or a wide one), centred in its [cells], narrowed to them if need be */
    private fun drawCluster(c: Canvas, text: CharSequence, col: Int, cells: Int, y: Float) {
        val room = px(col + cells) - px(col)
        val gw = textPaint.measureText(text, 0, text.length)
        val scale = if (gw > room) room / gw else 1f
        textPaint.textScaleX = scale
        c.drawText(text, 0, text.length, px(col) + (room - gw * scale) / 2, y + ascent, textPaint)
        textPaint.textScaleX = 1f
    }

    /**
     * cells' text from a column: as one run when its glyphs are the cells'
     * width (the font's own), else each glyph in its cell (a fallback
     * font's, wider or narrower), narrowed to fit it if need be
     */
    private fun drawRun(c: Canvas, text: CharSequence, col: Int, cells: Int, y: Float) {
        val w = textPaint.measureText(text, 0, text.length)
        if (abs(w - cells * cellW) < 0.5f) {
            c.drawText(text, 0, text.length, col * cellW, y + ascent, textPaint)
            return
        }
        var i = 0
        var x = col
        while (i < text.length) {
            val n = Character.charCount(Character.codePointAt(text, i))
            val gw = textPaint.measureText(text, i, i + n)
            val scale = if (gw > cellW) cellW / gw else 1f
            textPaint.textScaleX = scale
            val left = x * cellW + (cellW - gw * scale) / 2
            c.drawText(text, i, i + n, left, y + ascent, textPaint)
            textPaint.textScaleX = 1f
            i += n
            x++
        }
    }

    /** a column's left edge, on a whole pixel */
    private fun px(col: Int): Float = kotlin.math.round(col * cellW)

    /** the cursor in the remote's shape (DECSCUSR) or the user's; a block hollow without focus */
    private fun drawCursor(c: Canvas, e: TerminalEmulator) {
        if (e.line(e.cursorY).size.doubleWidth) {
            // (a cell twice as wide: drawn scaled about the row's start)
            c.save()
            c.scale(2f, 1f)
            drawCursorCell(c, e)
            c.restore()
            return
        }
        drawCursorCell(c, e)
    }

    /** the cursor's cell, in the scale it is drawn at */
    private fun drawCursorCell(c: Canvas, e: TerminalEmulator) {
        val col = min(e.cursorX, e.cols - 1)
        val x = px(col)
        val cw = px(col + 1) - x
        val y = e.cursorY * cellH
        val cursorColor = e.colorOverride(258).takeIf { it != TerminalEmulator.NO_COLOR } ?: theme.cursorArgb
        fillPaint.color = cursorColor
        // the remote's shape (DECSCUSR), else the user's
        val shape = when (e.cursorStyle) {
            1, 2 -> CursorShape.BLOCK
            3, 4 -> CursorShape.UNDERLINE
            5, 6 -> CursorShape.BAR
            else -> settings.cursor
        }
        // (a wide character's cursor covers both its cells)
        val cwFull = if (col + 1 < e.cols && e.line(e.cursorY).chars[col + 1] == Line.WIDE_TAIL) px(col + 2) - x else cw
        when (shape) {
            CursorShape.BLOCK -> {
                if (hasFocus()) {
                    c.drawRect(x, y, x + cwFull, y + cellH, fillPaint)
                    val l = e.line(e.cursorY)
                    val cp = l.chars[min(e.cursorX, e.cols - 1)]
                    if (cp > 0 && cp != ' '.code) {
                        textPaint.color = theme.bgArgb
                        textPaint.isFakeBoldText = false
                        textPaint.textSkewX = 0f
                        val g = e.glyphFor(cp)
                        if (g != null) {
                            fillPaint.color = theme.bgArgb
                            drawGlyph(c, g, cp, x, y, cw)
                        } else if (settings.drawBoxes && BoxDrawing.handles(cp)) {
                            fillPaint.color = theme.bgArgb
                            BoxDrawing.draw(c, cp, x, y, cw, cellH, fillPaint)
                        } else {
                            c.drawText(String(Character.toChars(cp)), x, y + ascent, textPaint)
                        }
                    }
                } else {
                    fillPaint.style = Paint.Style.STROKE
                    fillPaint.strokeWidth = max(1f, floor(cw / 10f))
                    c.drawRect(x, y, x + cw, y + cellH, fillPaint)
                    fillPaint.style = Paint.Style.FILL
                }
            }
            CursorShape.UNDERLINE -> c.drawRect(x, y + cellH - max(2f, cellH / 8f), x + cw, y + cellH, fillPaint)
            CursorShape.BAR -> c.drawRect(x, y, x + max(2f, floor(cw / 6f)), y + cellH, fillPaint)
        }
    }

    /** the blink started over, on */
    private fun restartBlink() {
        removeCallbacks(blink)
        blinkOn = true
        if (isAttachedToWindow) postDelayed(blink, BLINK_MS)
    }

    /** the blink started */
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        restartBlink()
    }

    /** the blink stopped, and a question that shows closed */
    override fun onDetachedFromWindow() {
        removeCallbacks(blink)
        question?.dismiss()
        question = null
        super.onDetachedFromWindow()
    }

    /** the cursor redrawn and the remote told (if it asked) of the focus */
    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        reportFocus(gainFocus)
        invalidate()
    }

    /** the remote told (if it asked) the window's focus */
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        reportFocus(hasWindowFocus && hasFocus())
    }

    private var focusReported: Boolean? = null

    /** focus in or out, to a remote that asked to be told (once per change) */
    private fun reportFocus(focused: Boolean) {
        if (focusReported == focused) return
        focusReported = focused
        val s = session ?: return
        val b = synchronized(s.emulator) { s.emulator.focusReport(focused) } ?: return
        s.sendBytes(b)
    }

    // ------------------------------------------------------------------
    // the mouse, as the remote asked for it (a tap a click, a drag the wheel)

    /** how the remote asked for the mouse, NONE without a session */
    private fun mouseMode(): TerminalEmulator.MouseMode =
        session?.let { synchronized(it.emulator) { it.emulator.mouseMode } } ?: TerminalEmulator.MouseMode.NONE

    /** a click at a point: press and release, reported; false when the remote doesn't want them */
    private fun mouseClick(x: Float, y: Float): Boolean {
        val s = session ?: return false
        val (row, col) = cellAt(x, y)
        if (row < 0) return false
        val e = s.emulator
        // (a terminal that takes taps itself: a RIP button's text)
        val taken = synchronized(e) { e.tap(x / (cellW * e.cols).toDouble(), y / (cellH * e.rows).toDouble()) }
        if (taken != null) {
            s.sendTerminal(taken)
            return true
        }
        val (down, up) = synchronized(e) {
            e.mouseEvent(0, col, row, press = true) to e.mouseEvent(0, col, row, press = false)
        }
        if (down == null) return false
        s.sendBytes(down)
        up?.let { s.sendBytes(it) }
        return true
    }

    private var wheelRemainder = 0f

    /**
     * a drag as the wheel (the remote asked for the mouse), or as the
     * arrow keys (a full-screen program on the alternate screen without
     * it, as less and man are); false when it should scroll back
     */
    private fun scrollRemote(x: Float, y: Float, dy: Float): Boolean {
        val s = session ?: return false
        val e = s.emulator
        val (mouse, alt) = synchronized(e) { (e.mouseMode != TerminalEmulator.MouseMode.NONE) to e.altScreen }
        if (!mouse && !alt) return false
        wheelRemainder += dy / cellH
        val n = wheelRemainder.toInt()
        if (n == 0) return true
        wheelRemainder -= n
        val (row, col) = cellAt(x, y)
        repeat(abs(n).coerceAtMost(10)) {
            if (mouse) {
                // a drag up (dy > 0) shows what is further on: the wheel down
                val b = synchronized(e) { e.mouseEvent(if (n > 0) 65 else 64, col, row.coerceAtLeast(0), press = true) }
                b?.let { s.sendBytes(it) }
            } else {
                s.sendKey(if (n > 0) Key.DOWN else Key.UP)
            }
        }
        return true
    }

    /** the hyperlink (OSC 8) in the cell at a point, if any */
    private fun hyperlinkAt(x: Float, y: Float): String? {
        val s = session ?: return null
        val (row, col) = cellAt(x, y)
        return synchronized(s.emulator) {
            if (row < -s.emulator.historySize) null else s.emulator.line(row).extra(col)?.link
        }
    }

    // ------------------------------------------------------------------
    // touch: tap shows the keyboard, drag scrolls back, pinch zooms, long press selects

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        /** a fling stopped by a touch */
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            return true
        }

        /** a tap: the selection ended, or a link opened, or a click to the remote; the keyboard up */
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (actionMode != null) {
                actionMode?.finish()
                return true
            }
            hyperlinkAt(e.x, e.y)?.let { askOpenLink(it); return true }
            // (a click to a program that asked for the mouse; the keyboard comes up either way)
            if (scrollRows == 0) mouseClick(e.x, e.y)
            performClick()
            return true
        }

        /** a drag: the selection's, else the remote's (wheel, arrows), else the scrollback scrolled */
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (selecting) return true
            if (scrollRows == 0 && scrollRemote(e2.x, e2.y, dy)) return true
            scrollBy(dy)
            return true
        }

        /** a fling through the scrollback, unless selecting or the remote takes the drags */
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (selecting) return true
            if (scrollRows == 0 && (mouseMode() != TerminalEmulator.MouseMode.NONE || session?.emulator?.let { synchronized(it) { it.altScreen } } == true)) return true
            val max = historySize() * cellH
            scroller.fling(0, (scrollRows * cellH).toInt(), 0, vy.toInt(), 0, 0, 0, max.toInt())
            postInvalidateOnAnimation()
            return true
        }

        /** a long press: the word under it selected */
        override fun onLongPress(e: MotionEvent) {
            if (scale.isInProgress) return
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            startSelection(e.x, e.y)
        }
    })

    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var startSp = 0f
        /** the font size the pinch starts from (sp) kept */
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            startSp = fontPx / resources.displayMetrics.scaledDensity()
            return true
        }

        /** the font resized with the pinch, fixed columns off */
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val sp = (fontPx / resources.displayMetrics.scaledDensity() * detector.scaleFactor).coerceIn(MIN_SP, MAX_SP)
            settings = settings.copy(fontSize = sp, fixedColumns = 0)
            measureFont()
            resizeEmulator()
            invalidate()
            return true
        }

        /** the pinched size to [onFontSizeChanged] if it changed */
        override fun onScaleEnd(detector: ScaleGestureDetector) {
            if (startSp != settings.fontSize) onFontSizeChanged?.invoke(settings.fontSize)
        }
    })

    /** the pixels of 1 sp */
    private fun android.util.DisplayMetrics.scaledDensity(): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 1f, this)

    // (a tap's performClick() is the gesture detector's onSingleTapUp)
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scale.onTouchEvent(event)
        if (selecting && event.actionMasked == MotionEvent.ACTION_MOVE && !scale.isInProgress) {
            val (row, col) = cellAt(event.x, event.y)
            selEndRow = row
            selEndCol = col
            invalidate()
            return true
        }
        if (selecting && event.actionMasked == MotionEvent.ACTION_UP) {
            selecting = false
            actionMode?.invalidateContentRect()
            actionMode?.invalidate()
        }
        if (!scale.isInProgress) gestures.onTouchEvent(event)
        return true
    }

    /** a click (a tap, or an accessibility service's): the keyboard up */
    override fun performClick(): Boolean {
        super.performClick()
        requestFocus()
        showKeyboard()
        return true
    }

    /** the fling's next step: the rows scrolled back to where it is */
    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            val rows = (scroller.currY / cellH).toInt().coerceIn(0, historySize())
            if (rows != scrollRows) {
                scrollRows = rows
                invalidate()
            }
            postInvalidateOnAnimation()
        }
    }

    /** the scrollback moved by a drag of [dy] pixels, in whole rows */
    private fun scrollBy(dy: Float) {
        scrollRemainder += -dy / cellH
        val n = scrollRemainder.toInt()
        if (n != 0) {
            scrollRemainder -= n
            scrollRows = (scrollRows + n).coerceIn(0, historySize())
            invalidate()
        }
    }

    /** back to the live screen */
    fun scrollToBottom() {
        if (scrollRows != 0) {
            scrollRows = 0
            invalidate()
        }
    }

    /** the cell at a point: (row as line() has it, col) */
    private fun cellAt(x: Float, y: Float): Pair<Int, Int> {
        val s = session ?: return 0 to 0
        val e = s.emulator
        synchronized(e) {
            val r = (y / cellH).toInt().coerceIn(0, e.rows - 1) - scrollRows
            val c = (x / cellW).toInt().coerceIn(0, e.cols - 1)
            return r to c
        }
    }

    // ------------------------------------------------------------------
    // the selection

    /** whether the cell is in the selection (while there is one) */
    private fun isSelected(row: Int, col: Int): Boolean {
        if (actionMode == null && !selecting) return false
        val startFirst = selStartRow < selEndRow || (selStartRow == selEndRow && selStartCol <= selEndCol)
        val r1 = if (startFirst) selStartRow else selEndRow
        val c1 = if (startFirst) selStartCol else selEndCol
        val r2 = if (startFirst) selEndRow else selStartRow
        val c2 = if (startFirst) selEndCol else selStartCol
        if (row < r1 || row > r2) return false
        if (row == r1 && col < c1) return false
        if (row == r2 && col > c2) return false
        return true
    }

    /** the selection's ends in order: start row, start col, end row, end col */
    private fun ordered(): List<Int> =
        if (selStartRow < selEndRow || (selStartRow == selEndRow && selStartCol <= selEndCol)) {
            listOf(selStartRow, selStartCol, selEndRow, selEndCol)
        } else {
            listOf(selEndRow, selEndCol, selStartRow, selStartCol)
        }

    /** the word at the point selected and the selection's menu up, the link there kept */
    private fun startSelection(x: Float, y: Float) {
        val s = session ?: return
        val (row, col) = cellAt(x, y)
        // the word under the finger
        synchronized(s.emulator) {
            val l = s.emulator.line(row)
            var a = col
            var b = col
            // whether the cell at i is part of a word (not empty or a space)
            fun word(i: Int) = l.chars[i] != 0 && l.chars[i] != ' '.code
            if (word(col)) {
                while (a > 0 && word(a - 1)) a--
                while (b < l.cols - 1 && word(b + 1)) b++
            }
            selStartRow = row; selStartCol = a
            selEndRow = row; selEndCol = b
            linkAtPress = UrlFinder.at(l.text(), col)
        }
        selecting = true
        actionMode = startActionMode(selectionCallback, ActionMode.TYPE_FLOATING)
        invalidate()
    }

    /** the selection's text, its lines joined */
    private fun selectedText(): String {
        val s = session ?: return ""
        val (r1, c1, r2, c2) = ordered()
        return synchronized(s.emulator) { s.emulator.text(r1, c1, r2, c2) }
    }

    private val selectionCallback = object : ActionMode.Callback2() {
        /** the menu: copy, paste, select all, open link, share */
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.add(0, ID_COPY, 0, "Copy")
            menu.add(0, ID_PASTE, 1, "Paste")
            menu.add(0, ID_ALL, 2, "Select all")
            menu.add(0, ID_LINK, 3, "Open link")
            menu.add(0, ID_SHARE, 4, "Share")
            return true
        }

        /** "Open link" shown only if there is one at the press or in the selection */
        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
            val link = linkAtPress ?: UrlFinder.all(selectedText()).firstOrNull()
            menu.findItem(ID_LINK)?.isVisible = link != null
            return true
        }

        /** the menu's item done: copy, paste, select all, open the link, share */
        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            when (item.itemId) {
                ID_COPY -> {
                    copy(selectedText())
                    mode.finish()
                }
                ID_PASTE -> {
                    pasteClipboard()
                    mode.finish()
                }
                ID_ALL -> {
                    session?.let { s ->
                        synchronized(s.emulator) {
                            selStartRow = -s.emulator.historySize; selStartCol = 0
                            selEndRow = s.emulator.rows - 1; selEndCol = s.emulator.cols - 1
                        }
                    }
                    invalidate()
                    mode.invalidate()
                }
                ID_LINK -> {
                    val link = linkAtPress ?: UrlFinder.all(selectedText()).firstOrNull()
                    if (link != null) openLink(link)
                    mode.finish()
                }
                ID_SHARE -> {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, selectedText())
                    context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    mode.finish()
                }
            }
            return true
        }

        /** the selection gone */
        override fun onDestroyActionMode(mode: ActionMode) {
            actionMode = null
            selecting = false
            linkAtPress = null
            invalidate()
        }

        /** the selection's rows, for the menu to float by */
        override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
            val (r1, _, r2, _) = ordered()
            val top = ((r1 + scrollRows) * cellH).toInt()
            val bottom = ((r2 + scrollRows + 1) * cellH).toInt()
            outRect.set(0, top.coerceAtLeast(0), width, bottom.coerceAtMost(height))
        }
    }

    /** [text] on the clipboard */
    private fun copy(text: String) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("terminal", text))
    }

    /** the clipboard's text to the remote */
    fun pasteClipboard() {
        val cm = context.getSystemService(ClipboardManager::class.java)
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
        if (!text.isNullOrEmpty()) {
            scrollToBottom()
            session?.paste(text)
        }
    }

    /**
     * The remote's text (OSC 52) put on the clipboard. If the setting
     * "copy without asking" is off, the user is asked first, and is shown
     * the start of the text. While a question shows, other writes are ignored.
     */
    private fun remoteCopy(text: String) {
        /** the text put on the clipboard, and a toast that tells the user */
        fun done() {
            copy(text)
            android.widget.Toast.makeText(context, "Copied from the terminal", android.widget.Toast.LENGTH_SHORT).show()
        }
        if (settings.clipboardWrites) {
            done()
            return
        }
        val shown = text.take(QUESTION_TEXT_MAX).map { if (it.code < 0x20 && it != '\n') ' ' else it }.joinToString("") +
            if (text.length > QUESTION_TEXT_MAX) "\u2026" else ""
        ask(
            "Copy to the clipboard?",
            "The remote wants to put this text (${text.length} characters) on the clipboard:\n\n$shown",
            "Copy",
        ) { done() }
    }

    /**
     * A link from the remote (OSC 8) opened after the user agrees. The real
     * address is shown first. Only http, https and mailto links are opened.
     */
    private fun askOpenLink(url: String) {
        if (!org.dmodem.app.terminal.Hyperlinks.openable(url)) {
            android.widget.Toast.makeText(context, "Only http, https and mailto links can be opened", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        ask("Open this link?", url, "Open") { openLink(url) }
    }

    /**
     * A question with [title] and [message], and the buttons [yes] and
     * Cancel. [onYes] runs if the user taps [yes]. Nothing is shown if a
     * question already shows.
     */
    private fun ask(title: String, message: String, yes: String, onYes: () -> Unit) {
        if (question?.isShowing == true) return
        question = runCatching {
            android.app.AlertDialog.Builder(context)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(yes) { _, _ -> onYes() }
                .setNegativeButton("Cancel", null)
                .setOnDismissListener { question = null }
                .show()
        }.getOrNull()
    }

    /** [url] opened in an app for it, if there is one */
    private fun openLink(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: android.content.ActivityNotFoundException) {
        }
    }

    // ------------------------------------------------------------------
    // the keyboard

    /** the soft keyboard up, the view focused */
    fun showKeyboard() {
        requestFocus()
        context.getSystemService(InputMethodManager::class.java).showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    /** the soft keyboard down */
    fun hideKeyboard() {
        context.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
    }

    /** the soft keyboard down if it shows, else up */
    fun toggleKeyboard() {
        val imm = context.getSystemService(InputMethodManager::class.java)
        val insets = rootWindowInsets
        val visible = insets != null && android.os.Build.VERSION.SDK_INT >= 30 &&
            insets.isVisible(android.view.WindowInsets.Type.ime())
        if (visible) imm.hideSoftInputFromWindow(windowToken, 0) else showKeyboard()
    }

    /** a text editor: the soft keyboard is for it */
    override fun onCheckIsTextEditor(): Boolean = true

    /** keys straight through: no suggestions, corrections or full screen editor; the typed text sent as it comes */
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // no suggestions, no corrections, no full screen editor: keys straight through
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, true) {
            /** the text committed sent */
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                super.commitText(text, newCursorPosition)
                flush()
                return true
            }

            /** the composing text sent */
            override fun finishComposingText(): Boolean {
                super.finishComposingText()
                flush()
                return true
            }

            /** a backspace to the remote for each character deleted once the editor is empty */
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                val ed = editable
                if (ed == null || ed.isEmpty()) {
                    // what was typed is the remote's now: a backspace for each
                    repeat(max(1, beforeLength)) { typed(Key.BACKSPACE) }
                    return true
                }
                return super.deleteSurroundingText(beforeLength, afterLength)
            }

            /** a key from the keyboard as if pressed */
            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) onKeyDown(event.keyCode, event)
                return true
            }

            /** the editor's text sent (typed) and cleared */
            private fun flush() {
                val ed = editable ?: return
                val text = ed.toString()
                ed.clear()
                if (text.isNotEmpty()) {
                    scrollToBottom()
                    session?.sendTyped(text)
                }
            }
        }
    }

    /** [k] sent with its modifiers, back on the live screen */
    private fun typed(k: Key, shift: Boolean = false, alt: Boolean = false, ctrl: Boolean = false) {
        scrollToBottom()
        session?.sendKey(k, shift, alt, ctrl)
    }

    /** a key: the volume keys as set (font size, Ctrl/Alt), Shift+PgUp/PgDn the scrollback, the rest to the remote */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val s = session ?: return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> {
                val up = keyCode == KeyEvent.KEYCODE_VOLUME_UP
                return when (settings.volumeKeys) {
                    VolumeKeys.SYSTEM -> super.onKeyDown(keyCode, event)
                    VolumeKeys.FONT_SIZE -> {
                        val sp = ((fontPx / resources.displayMetrics.scaledDensity()) + if (up) 1f else -1f).coerceIn(MIN_SP, MAX_SP)
                        settings = settings.copy(fontSize = sp, fixedColumns = 0)
                        measureFont(); resizeEmulator(); invalidate()
                        onFontSizeChanged?.invoke(sp)
                        true
                    }
                    VolumeKeys.CTRL_ALT -> {
                        if (up) s.alt.value = !s.alt.value else s.ctrl.value = !s.ctrl.value
                        true
                    }
                }
            }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_HOME -> return super.onKeyDown(keyCode, event)
        }
        val shift = event.isShiftPressed
        val alt = event.isAltPressed
        val ctrl = event.isCtrlPressed
        val key = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> Key.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> Key.DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> Key.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> Key.RIGHT
            KeyEvent.KEYCODE_MOVE_HOME -> Key.HOME
            KeyEvent.KEYCODE_MOVE_END -> Key.END
            KeyEvent.KEYCODE_PAGE_UP -> Key.PAGE_UP
            KeyEvent.KEYCODE_PAGE_DOWN -> Key.PAGE_DOWN
            KeyEvent.KEYCODE_INSERT -> Key.INSERT
            KeyEvent.KEYCODE_FORWARD_DEL -> Key.DELETE
            KeyEvent.KEYCODE_DEL -> Key.BACKSPACE
            KeyEvent.KEYCODE_ENTER -> Key.ENTER
            // the keypad as the DEC one (NumLock / * as PF1-PF3, + as its comma)
            KeyEvent.KEYCODE_NUMPAD_ENTER -> Key.KP_ENTER
            KeyEvent.KEYCODE_NUM_LOCK -> Key.PF1
            KeyEvent.KEYCODE_NUMPAD_DIVIDE -> Key.PF2
            KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> Key.PF3
            KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> Key.KP_MINUS
            KeyEvent.KEYCODE_NUMPAD_ADD, KeyEvent.KEYCODE_NUMPAD_COMMA -> Key.KP_COMMA
            in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 ->
                if (event.isNumLockOn) Key.entries[Key.KP_0.ordinal + keyCode - KeyEvent.KEYCODE_NUMPAD_0] else null
            KeyEvent.KEYCODE_NUMPAD_DOT -> if (event.isNumLockOn) Key.KP_PERIOD else null
            KeyEvent.KEYCODE_TAB -> Key.TAB
            KeyEvent.KEYCODE_ESCAPE -> Key.ESCAPE
            in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> Key.entries[Key.F1.ordinal + keyCode - KeyEvent.KEYCODE_F1]
            else -> null
        }
        if (key != null) {
            // Shift+PgUp/PgDn scroll the screen back, as in xterm
            if (shift && (key == Key.PAGE_UP || key == Key.PAGE_DOWN)) {
                val e = s.emulator
                val page = synchronized(e) { e.rows }
                scrollRows = (scrollRows + if (key == Key.PAGE_UP) page else -page).coerceIn(0, historySize())
                invalidate()
                return true
            }
            typed(key, shift, alt, ctrl)
            return true
        }
        val meta = event.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK).inv()
        val cp = event.getUnicodeChar(meta)
        if (cp > 0 && cp and KeyCharacterMap_COMBINING == 0) {
            scrollToBottom()
            s.sendChar(cp, alt, ctrl)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    /** a flash of the screen (the bell) */
    fun flash() {
        flashing = true
        invalidate()
        postDelayed({ flashing = false; invalidate() }, FLASH_MS)
    }

    private var flashing = false

    /** the view, and the bell's flash over it */
    override fun draw(canvas: Canvas) {
        super.draw(canvas)
        if (flashing) {
            fillPaint.color = 0x55ffffff
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fillPaint)
        }
    }

    companion object {
        /** glyphs whose ink the cells' height must hold */
        private const val METRIC_SAMPLE = "MHWgjpqy|_[]{}()"
        private const val BLINK_MS = 530L
        /** the characters of a clipboard write shown in its question */
        private const val QUESTION_TEXT_MAX = 500
        private const val FLASH_MS = 120L
        const val MIN_SP = 5f
        const val MAX_SP = 40f
        private const val ID_COPY = 1
        private const val ID_PASTE = 2
        private const val ID_ALL = 3
        private const val ID_LINK = 4
        private const val ID_SHARE = 5
        private const val KeyCharacterMap_COMBINING = 0x80000000.toInt()
    }
}

package net.shadowscope.bbsterm.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.text.InputType
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import net.shadowscope.bbsterm.net.Session
import net.shadowscope.bbsterm.terminal.AnsiParser
import net.shadowscope.bbsterm.terminal.BitmapFont
import net.shadowscope.bbsterm.terminal.KImage
import net.shadowscope.bbsterm.terminal.Placement
import net.shadowscope.bbsterm.terminal.Screen
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/**
 * Draws a [Session]'s screen and takes keyboard input.
 *
 * The BBS screen (80x25 by default) is drawn pixel-exact into an off-screen
 * bitmap using a CP437 bitmap font.  That bitmap is then shown through a
 * viewport: [viewColumns] of the screen's columns fill the width of the
 * phone (40 = big readable text, 80 = whole screen), and the viewport pans
 * sideways and up/down to follow the cursor ([followCursor]) or by dragging.
 *
 * The view's height is whatever is left above the on-screen keyboard (the
 * Compose layout pads by the IME insets), so the number of rows shown
 * adjusts itself whenever the keyboard appears, changes size or goes away.
 */
class TerminalView(context: Context) : View(context) {

    var session: Session? = null
        set(v) {
            field?.onChange = {}
            field = v
            v?.onChange = { requestRedraw() }
            frame = null
            requestRedraw()
        }

    /** Columns of the BBS screen that fit across the view (zoom). */
    var viewColumns = 40f
    /** The readable "pan" size a double-tap goes back to from the whole-width view. */
    var panColumns = 40f
        set(v) { field = v; requestRedraw() }

    var followCursor = true
        set(v) { field = v; requestRedraw() }

    var smoothScaling = false
        set(v) { field = v; paint.isFilterBitmap = v; requestRedraw() }

    var preferredFont = "IBM VGA 8x16"

    /** Ctrl from the key bar: the next typed letter becomes a control code. */
    var ctrlLatched = false

    /** Tells the UI when the user's panning or pinching changed these. */
    var onViewStateChanged: (followCursor: Boolean, viewColumns: Float) -> Unit = { _, _ -> }
    var onCtrlConsumed: () -> Unit = {}

    // ---- drawing state -------------------------------------------------
    private val paint = Paint().apply { isFilterBitmap = false; isAntiAlias = false }
    private val cursorPaint = Paint()
    private var font: BitmapFont? = null
    private var frame: Bitmap? = null
    private var pixels = IntArray(0)
    private var frameCols = 0
    private var frameRows = 0
    private var rowHasBlink = BooleanArray(0)
    private var renderedBlinkPhase = true
    private var renderedIce = false

    private var offX = 0f      // left edge of the viewport, in columns
    private var offY = 0f      // top edge of the viewport, in rows

    private val redrawPending = AtomicBoolean(false)
    private val fontCache = HashMap<String, BitmapFont>()

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setBackgroundColor(Color.BLACK)
    }

    fun requestRedraw() {
        if (redrawPending.compareAndSet(false, true)) postInvalidateOnAnimation()
    }

    private fun loadFont(name: String): BitmapFont = fontCache.getOrPut(name) {
        val (file, h) = BitmapFont.BUILT_IN[name] ?: BitmapFont.BUILT_IN.values.first()
        BitmapFont(name, h, context.assets.open(file).use { it.readBytes() })
    }

    private val blinkOn: Boolean
        get() = (SystemClock.uptimeMillis() / 500) % 2 == 0L

    private val blinkTick = object : Runnable {
        override fun run() {
            requestRedraw()
            postDelayed(this, 250)
        }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); post(blinkTick) }
    override fun onDetachedFromWindow() { removeCallbacks(blinkTick); super.onDetachedFromWindow() }

    // ---- rendering -----------------------------------------------------

    /** Bring the off-screen bitmap up to date with the screen.  Holds the screen lock. */
    private fun renderFrame(s: Screen) {
        val wantFont = if (s.rows > 30) "IBM EGA 8x8" else preferredFont
        if (font?.name != wantFont) { font = loadFont(wantFont); frame = null }
        val f = font!!
        if (frame == null || frameCols != s.cols || frameRows != s.rows) {
            frameCols = s.cols; frameRows = s.rows
            frame = Bitmap.createBitmap(s.cols * f.width, s.rows * f.height, Bitmap.Config.ARGB_8888)
            pixels = IntArray(s.cols * f.width * s.rows * f.height)
            rowHasBlink = BooleanArray(s.rows)
            s.markAllDirty()
        }
        val phase = blinkOn
        if (phase != renderedBlinkPhase || s.iceColors != renderedIce) {
            for (y in 0 until s.rows) if (rowHasBlink[y]) s.dirty[y] = true
            if (s.iceColors != renderedIce) s.markAllDirty()
            renderedBlinkPhase = phase; renderedIce = s.iceColors
        }
        val w = s.cols * f.width
        val bmp = frame!!
        for (y in 0 until s.rows) {
            if (!s.dirty[y]) continue
            s.dirty[y] = false
            var blinkSeen = false
            for (x in 0 until s.cols) {
                val a = s.attrAt(x, y)
                var fg = Screen.fgOf(a)
                var bg = Screen.bgOf(a)
                if (Screen.blinkOf(a)) {
                    if (s.iceColors) bg = bg or 8
                    else { blinkSeen = true; if (!phase) fg = bg }
                }
                val fc = PAL[fg]; val bc = PAL[bg]
                val g = s.glyphAt(x, y)
                var base = (y * f.height) * w + x * f.width
                for (line in 0 until f.height) {
                    val bits = f.row(g, line)
                    for (px in 0 until 8) pixels[base + px] = if (bits and (0x80 ushr px) != 0) fc else bc
                    base += w
                }
            }
            rowHasBlink[y] = blinkSeen
            bmp.setPixels(pixels, y * f.height * w, w, 0, y * f.height, w, f.height)
        }
    }

    // ---- Kitty graphics pictures -------------------------------------------

    private val pictureCache = java.util.WeakHashMap<KImage, Pair<Int, Bitmap>>()
    private val srcRect = android.graphics.Rect()
    private val dstRect = android.graphics.RectF()

    /** The placements to draw, lowest z first, each with an Android copy of its picture.  Screen locked. */
    private fun kittyBitmaps(s: Screen): List<Pair<Placement, Bitmap>> {
        val ps = s.kitty.placements
        if (ps.isEmpty()) { if (pictureCache.isNotEmpty()) pictureCache.clear(); return emptyList() }
        val out = ArrayList<Pair<Placement, Bitmap>>(ps.size)
        for (p in ps.sortedBy { it.z }) {
            val img = p.image
            val cached = pictureCache[img]
            val bmp = if (cached != null && cached.first == img.version) cached.second else {
                val b = try { Bitmap.createBitmap(img.pixels, img.width, img.height, Bitmap.Config.ARGB_8888) }
                        catch (_: Throwable) { null } ?: continue
                pictureCache[img] = img.version to b
                b
            }
            out += p to bmp
        }
        return out
    }

    /** Draws one placement in font pixels (picture pixels are font pixels). */
    private fun drawPicture(canvas: Canvas, p: Placement, bmp: Bitmap, cw: Int, ch: Int) {
        val x = (p.col * cw + p.offX).toFloat(); val y = (p.row * ch + p.offY).toFloat()
        var w = p.srcW.toFloat(); var h = p.srcH.toFloat()
        when (p.fit) {
            Placement.Fit.BOX -> { w = (p.cols * cw - p.offX).toFloat(); h = (p.rows * ch - p.offY).toFloat() }
            Placement.Fit.COLS -> { w = (p.cols * cw - p.offX).toFloat(); h = w * p.srcH / p.srcW }
            Placement.Fit.ROWS -> { h = (p.rows * ch - p.offY).toFloat(); w = h * p.srcW / p.srcH }
            Placement.Fit.NATURAL -> {}
        }
        srcRect.set(p.srcX, p.srcY, p.srcX + p.srcW, p.srcY + p.srcH)
        dstRect.set(x, y, x + w, y + h)
        canvas.drawBitmap(bmp, srcRect, dstRect, paint)
    }

    override fun onDraw(canvas: Canvas) {
        redrawPending.set(false)
        val sess = session ?: return
        val s = sess.screen
        val cx: Int; val cy: Int; val curVisible: Boolean; val curColor: Int
        val pictures: List<Pair<Placement, Bitmap>>
        synchronized(s) {
            renderFrame(s)
            pictures = kittyBitmaps(s)
            cx = s.cursorX.coerceIn(0, s.cols - 1); cy = s.cursorY.coerceIn(0, s.rows - 1)
            curVisible = s.cursorVisible
            curColor = PAL[Screen.fgOf(s.attrAt(cx, cy))]
        }
        val f = font ?: return
        val bmp = frame ?: return
        if (width == 0 || height == 0) return

        val cols = s.cols.toFloat()
        val rows = s.rows.toFloat()
        val visCols = viewColumns.coerceIn(MIN_COLUMNS, cols)
        val scale = width / (visCols * f.width)
        val visRows = height / (f.height * scale)

        val maxX = max(0f, cols - visCols)
        val maxY = max(0f, rows - visRows)
        if (followCursor) {
            // sideways: jump in quarter-screens so the text doesn't jitter
            if (cx < offX) offX = cx - visCols / 4f
            else if (cx + 1 > offX + visCols) offX = cx + 1 - visCols * 3f / 4f
            if (cx == 0) offX = 0f
            // up/down: just enough to keep the cursor's row on screen
            if (cy < offY) offY = cy.toFloat()
            else if (cy + 1 > offY + visRows) offY = cy + 1 - visRows
        }
        offX = offX.coerceIn(0f, maxX)
        offY = offY.coerceIn(0f, maxY)
        // when everything fits, snap to whole cells so pixels line up
        if (maxY == 0f) offY = 0f

        canvas.drawColor(Color.BLACK)
        canvas.save()
        // Never draw outside our own box: when the screen is scrolled to follow the
        // cursor, rows above the viewport would otherwise paint under the status bar.
        canvas.clipRect(0, 0, width, height)
        canvas.scale(scale, scale)
        canvas.translate(-offX * f.width, -offY * f.height)
        canvas.drawBitmap(bmp, 0f, 0f, paint)
        for ((p, pic) in pictures) drawPicture(canvas, p, pic, f.width, f.height)
        if (curVisible && blinkOn && hasFocus() && sess.state == Session.State.CONNECTED) {
            val h = max(2f, f.height / 8f)
            cursorPaint.color = curColor
            canvas.drawRect(
                cx * f.width.toFloat(), (cy + 1) * f.height - h,
                (cx + 1) * f.width.toFloat(), (cy + 1) * f.height.toFloat(), cursorPaint
            )
        }
        canvas.restore()
    }

    // ---- touch: drag to pan, pinch to zoom, tap for keyboard ----------

    private fun cellScale(): Pair<Float, Float> {
        val f = font ?: return 1f to 1f
        val cols = (session?.screen?.cols ?: 80).toFloat()
        val scale = width / (viewColumns.coerceIn(MIN_COLUMNS, cols) * f.width)
        return f.width * scale to f.height * scale
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            performClick()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            val cols = (session?.screen?.cols ?: 80).toFloat()
            val pan = panColumns.coerceAtMost(cols).let { if (it >= cols - 0.5f) min(40f, cols) else it }
            viewColumns = if (viewColumns >= cols - 0.5f) pan else cols
            onViewStateChanged(followCursor, viewColumns)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            val (cw, ch) = cellScale()
            offX += dx / cw
            offY += dy / ch
            if (followCursor) { followCursor = false; onViewStateChanged(false, viewColumns) }
            requestRedraw()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            val s = session?.screen ?: return
            val text = synchronized(s) { s.text().trimEnd() }
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("BBS screen", text))
            Toast.makeText(context, "Screen text copied", Toast.LENGTH_SHORT).show()
        }
    })

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val cols = (session?.screen?.cols ?: 80).toFloat()
            val (cw, _) = cellScale()
            val focusCol = offX + d.focusX / cw
            val newCols = (viewColumns / d.scaleFactor).coerceIn(MIN_COLUMNS, cols)
            viewColumns = newCols
            val (cw2, _) = cellScale()
            offX = focusCol - d.focusX / cw2      // keep the column under the fingers still
            onViewStateChanged(followCursor, viewColumns)
            return true
        }
    })

    /** A tap (or an accessibility click) shows or hides the keyboard. */
    override fun performClick(): Boolean {
        super.performClick()
        if (isKeyboardShowing()) hideKeyboard() else showKeyboard()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        if (!pinch.isInProgress) gestures.onTouchEvent(event)
        return true
    }

    // ---- keyboard -------------------------------------------------------

    fun isKeyboardShowing(): Boolean =
        ViewCompat.getRootWindowInsets(this)?.isVisible(WindowInsetsCompat.Type.ime()) == true

    fun showKeyboard() {
        requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    fun hideKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(windowToken, 0)
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // "visible password" stops most keyboards from predicting, auto-correcting
        // and holding back letters while they guess a word.
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, true) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                super.commitText(text, newCursorPosition)
                flushEditable()
                return true
            }

            override fun finishComposingText(): Boolean {
                super.finishComposingText()
                flushEditable()
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                // keyboards send this for backspace once our editable is empty
                repeat(beforeLength.coerceIn(0, 64)) { sendBackspace() }
                return super.deleteSurroundingText(beforeLength, afterLength)
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                return this@TerminalView.dispatchKeyEvent(event)
            }

            private fun flushEditable() {
                val e = editable ?: return
                if (e.isNotEmpty()) {
                    sendTyped(e.toString())
                    e.clear()
                }
            }
        }
    }

    fun sendBackspace() {
        val s = session ?: return
        s.send(byteArrayOf(s.entry.backspace.code))
    }

    /** Text from the keyboard, with the key bar's Ctrl applied. */
    fun sendTyped(text: String) {
        val s = session ?: return
        if (ctrlLatched && text.isNotEmpty()) {
            val c = text[0]
            val code = when (c) {
                in 'a'..'z' -> c - 'a' + 1
                in 'A'..'Z' -> c - 'A' + 1
                '@', ' ', '2' -> 0
                '[', '3' -> 27
                '\\', '4' -> 28
                ']', '5' -> 29
                '^', '6' -> 30
                '_', '-', '7' -> 31
                else -> -1
            }
            ctrlLatched = false
            onCtrlConsumed()
            if (code >= 0) {
                s.send(byteArrayOf(code.toByte()))
                if (text.length > 1) s.sendText(text.substring(1))
                return
            }
        }
        s.sendText(text)
    }

    fun sendSequence(seq: String) {
        session?.send(seq.toByteArray(Charsets.ISO_8859_1))
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val s = session ?: return super.onKeyDown(keyCode, event)
        val seq: String? = when (keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "\r"
            KeyEvent.KEYCODE_DEL -> { sendBackspace(); return true }
            KeyEvent.KEYCODE_FORWARD_DEL -> "\u007f"
            KeyEvent.KEYCODE_TAB -> "\t"
            KeyEvent.KEYCODE_ESCAPE -> "\u001b"
            KeyEvent.KEYCODE_DPAD_UP -> Keys.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> Keys.DOWN
            KeyEvent.KEYCODE_DPAD_RIGHT -> Keys.RIGHT
            KeyEvent.KEYCODE_DPAD_LEFT -> Keys.LEFT
            KeyEvent.KEYCODE_MOVE_HOME -> Keys.HOME
            KeyEvent.KEYCODE_MOVE_END -> Keys.END
            KeyEvent.KEYCODE_PAGE_UP -> Keys.PGUP
            KeyEvent.KEYCODE_PAGE_DOWN -> Keys.PGDN
            KeyEvent.KEYCODE_INSERT -> Keys.INS
            in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> Keys.F[keyCode - KeyEvent.KEYCODE_F1]
            KeyEvent.KEYCODE_BACK -> return super.onKeyDown(keyCode, event)
            else -> null
        }
        if (seq != null) {
            if (event.isAltPressed && seq.length == 1) sendSequence("\u001b$seq") else sendSequence(seq)
            return true
        }
        if (event.isCtrlPressed) {
            val base = event.getUnicodeChar(0)
            if (base in 'a'.code..'z'.code) { s.send(byteArrayOf((base - 'a'.code + 1).toByte())); return true }
        }
        val ch = event.getUnicodeChar(event.metaState)
        if (ch > 0 && ch and KeyCharacterMapCombining == 0) {
            val str = String(Character.toChars(ch))
            if (event.isAltPressed) sendSequence("\u001b")
            sendTyped(str)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    companion object {
        const val MIN_COLUMNS = 16f
        private const val KeyCharacterMapCombining = android.view.KeyCharacterMap.COMBINING_ACCENT

        val PAL = IntArray(16) { AnsiParser.PALETTE[it] or 0xFF000000.toInt() }
    }
}

/** What the special keys send (ANSI-BBS conventions, as SyncTERM / NetRunner do). */
object Keys {
    const val UP = "\u001b[A"
    const val DOWN = "\u001b[B"
    const val RIGHT = "\u001b[C"
    const val LEFT = "\u001b[D"
    const val HOME = "\u001b[H"
    const val END = "\u001b[K"
    const val PGUP = "\u001b[V"
    const val PGDN = "\u001b[U"
    const val INS = "\u001b[@"
    const val DEL = "\u007f"
    val F = arrayOf(
        "\u001bOP", "\u001bOQ", "\u001bOR", "\u001bOS", "\u001b[15~", "\u001b[17~",
        "\u001b[18~", "\u001b[19~", "\u001b[20~", "\u001b[21~", "\u001b[23~", "\u001b[24~",
    )
}

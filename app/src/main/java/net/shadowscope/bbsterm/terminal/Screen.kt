package net.shadowscope.bbsterm.terminal

/**
 * The BBS's idea of the screen: a fixed grid (80x25 by default) that every
 * ANSI sequence draws into.  What the phone shows is a separate viewport onto
 * this grid (see TerminalView), so the BBS always sees a normal 80-column
 * terminal no matter how the phone is zoomed or how big the keyboard is.
 *
 * Each cell holds a CP437 glyph index and an attribute word:
 *   bits 0-3 foreground (0-15), bits 4-7 background (0-15), bit 8 blink.
 * Colour numbers are in ANSI order (0 black, 1 red, 2 green, 3 yellow/brown,
 * 4 blue, 5 magenta, 6 cyan, 7 grey, 8-15 the bright versions).
 *
 * Not thread safe on its own: callers synchronise on the Screen object.
 */
class Screen(cols: Int, rows: Int) {
    var cols = cols; private set
    var rows = rows; private set

    var glyphs = IntArray(cols * rows); private set
    var attrs = IntArray(cols * rows); private set

    /** Rows changed since the renderer last looked.  Renderer clears them. */
    var dirty = BooleanArray(rows); private set

    /** Size of a character cell in the picture layer (the font's: 8x8 on screens of more than 30 rows). */
    val cellW get() = 8
    val cellH get() = if (rows > 30) 8 else 16

    /**
     * Pictures (sixel) lie over the characters: one ARGB value per font pixel,
     * 0 = no picture there.  Null until the first picture.  Whatever is written
     * to a cell afterwards, text or blanks, takes the picture off that cell, and
     * pictures scroll with the text.
     */
    var picture: IntArray? = null; private set
    /** Rows with something in the picture layer. */
    var pictureRows = BooleanArray(rows); private set

    var cursorX = 0
    var cursorY = 0
    var cursorVisible = true

    /** Cursor sits past the last column; the next printable char wraps first. */
    var wrapPending = false
    var autoWrap = true

    /** iCE colours: the blink bit means "bright background" instead of blinking. */
    var iceColors = false
        set(v) { if (field != v) { field = v; markAllDirty() } }

    var scrollTop = 0
    var scrollBottom = rows - 1

    /** Lines that scrolled off the top (oldest first), for the scrollback view. */
    val scrollback = ArrayDeque<Pair<IntArray, IntArray>>()
    var scrollbackLimit = 2000

    /** Bumped on every change so the UI can tell when to redraw. */
    @Volatile var version = 0L

    init { clearAll(DEFAULT_ATTR) }

    fun resize(newCols: Int, newRows: Int) {
        cols = newCols; rows = newRows
        glyphs = IntArray(cols * rows); attrs = IntArray(cols * rows)
        dirty = BooleanArray(rows)
        picture = null; pictureRows = BooleanArray(rows)
        scrollTop = 0; scrollBottom = rows - 1
        cursorX = 0; cursorY = 0; wrapPending = false
        scrollback.clear()
        clearAll(DEFAULT_ATTR)
    }

    fun clearAll(attr: Int) {
        glyphs.fill(SPACE); attrs.fill(attr); clearPicture(); markAllDirty()
    }

    /** Take every picture off the screen. */
    fun clearPicture() { picture = null; pictureRows.fill(false) }

    private fun unpicture(y: Int, x0: Int, x1: Int) {
        val p = picture ?: return
        if (!pictureRows[y]) return
        val w = cols * cellW
        for (line in y * cellH until (y + 1) * cellH) p.fill(0, line * w + x0 * cellW, line * w + x1 * cellW)
        if (x0 == 0 && x1 == cols) pictureRows[y] = false
    }

    /** Lay a picture on the screen with its top left corner on pixel ([left], [top]). */
    fun drawPicture(img: Sixel.Image, left: Int, top: Int) {
        val w = cols * cellW; val h = rows * cellH
        val p = picture ?: IntArray(w * h).also { picture = it }
        val n = minOf(img.width, w - left)
        if (n <= 0) return
        for (y in 0 until img.height) {
            val ty = top + y
            if (ty < 0 || ty >= h) continue
            for (x in 0 until n) { val v = img.pixels[y * img.width + x]; if (v != 0) p[ty * w + left + x] = v }
            val row = ty / cellH
            pictureRows[row] = true; dirty[row] = true
        }
        version++
    }

    private fun movePicture(from: Int, to: Int, count: Int) {
        val p = picture ?: return
        if (count <= 0) return
        val rowLen = cols * cellW * cellH
        System.arraycopy(p, from * rowLen, p, to * rowLen, count * rowLen)
        System.arraycopy(pictureRows, from, pictureRows, to, count)
    }

    fun markAllDirty() { dirty.fill(true); version++ }

    private fun touch(row: Int) { dirty[row] = true; version++ }

    fun put(x: Int, y: Int, glyph: Int, attr: Int) {
        if (x !in 0 until cols || y !in 0 until rows) return
        val i = y * cols + x
        glyphs[i] = glyph; attrs[i] = attr
        if (picture != null) unpicture(y, x, x + 1)
        touch(y)
    }

    fun glyphAt(x: Int, y: Int) = glyphs[y * cols + x]
    fun attrAt(x: Int, y: Int) = attrs[y * cols + x]

    /** Blank cells [x0, x1) on row y. */
    fun eraseCells(y: Int, x0: Int, x1: Int, attr: Int) {
        if (y !in 0 until rows) return
        val a = x0.coerceIn(0, cols); val b = x1.coerceIn(0, cols)
        if (a >= b) return
        glyphs.fill(SPACE, y * cols + a, y * cols + b)
        attrs.fill(attr, y * cols + a, y * cols + b)
        unpicture(y, a, b)
        touch(y)
    }

    fun eraseRows(y0: Int, y1: Int, attr: Int) {
        for (y in y0.coerceAtLeast(0) until y1.coerceAtMost(rows)) eraseCells(y, 0, cols, attr)
    }

    /** Scroll the region [top, bottom] up by n lines (text moves up). */
    fun scrollUp(top: Int, bottom: Int, n: Int, attr: Int) {
        if (top < 0 || bottom >= rows || top > bottom) return
        val count = n.coerceAtMost(bottom - top + 1)
        if (count <= 0) return
        if (top == 0 && bottom == rows - 1) {
            for (k in 0 until count) {
                val s = k * cols
                scrollback.addLast(glyphs.copyOfRange(s, s + cols) to attrs.copyOfRange(s, s + cols))
                while (scrollback.size > scrollbackLimit) scrollback.removeFirst()
            }
        }
        System.arraycopy(glyphs, (top + count) * cols, glyphs, top * cols, (bottom - top + 1 - count) * cols)
        System.arraycopy(attrs, (top + count) * cols, attrs, top * cols, (bottom - top + 1 - count) * cols)
        movePicture(top + count, top, bottom - top + 1 - count)
        eraseRows(bottom - count + 1, bottom + 1, attr)
        for (y in top..bottom) dirty[y] = true
        version++
    }

    /** Scroll the region [top, bottom] down by n lines (text moves down). */
    fun scrollDown(top: Int, bottom: Int, n: Int, attr: Int) {
        if (top < 0 || bottom >= rows || top > bottom) return
        val count = n.coerceAtMost(bottom - top + 1)
        if (count <= 0) return
        System.arraycopy(glyphs, top * cols, glyphs, (top + count) * cols, (bottom - top + 1 - count) * cols)
        System.arraycopy(attrs, top * cols, attrs, (top + count) * cols, (bottom - top + 1 - count) * cols)
        movePicture(top, top + count, bottom - top + 1 - count)
        eraseRows(top, top + count, attr)
        for (y in top..bottom) dirty[y] = true
        version++
    }

    /** Insert n blank cells at the cursor, pushing the rest of the line right. */
    fun insertCells(x: Int, y: Int, n: Int, attr: Int) {
        if (y !in 0 until rows || x !in 0 until cols) return
        val count = n.coerceAtMost(cols - x)
        val row = y * cols
        System.arraycopy(glyphs, row + x, glyphs, row + x + count, cols - x - count)
        System.arraycopy(attrs, row + x, attrs, row + x + count, cols - x - count)
        unpicture(y, x, cols)
        eraseCells(y, x, x + count, attr)
    }

    /** Delete n cells at the cursor, pulling the rest of the line left. */
    fun deleteCells(x: Int, y: Int, n: Int, attr: Int) {
        if (y !in 0 until rows || x !in 0 until cols) return
        val count = n.coerceAtMost(cols - x)
        val row = y * cols
        System.arraycopy(glyphs, row + x + count, glyphs, row + x, cols - x - count)
        System.arraycopy(attrs, row + x + count, attrs, row + x, cols - x - count)
        unpicture(y, x, cols)
        eraseCells(y, cols - count, cols, attr)
    }

    /** Plain text of one row, Unicode, trailing blanks trimmed. */
    fun rowText(y: Int): String {
        val sb = StringBuilder(cols)
        for (x in 0 until cols) {
            val g = glyphs[y * cols + x]
            sb.append(if (g == 0) ' ' else Cp437.toUnicode(g))
        }
        return sb.toString().trimEnd()
    }

    fun text(): String = (0 until rows).joinToString("\n") { rowText(it) }

    companion object {
        const val SPACE = 0x20
        const val DEFAULT_FG = 7
        const val DEFAULT_BG = 0
        const val DEFAULT_ATTR = DEFAULT_FG or (DEFAULT_BG shl 4)
        const val BLINK = 0x100

        fun fgOf(attr: Int) = attr and 0x0F
        fun bgOf(attr: Int) = (attr shr 4) and 0x0F
        fun blinkOf(attr: Int) = attr and BLINK != 0
    }
}

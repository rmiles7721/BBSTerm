package net.shadowscope.bbsterm.terminal

/**
 * ANSI-BBS terminal emulation (the ANSI.SYS / SyncTERM "cterm" dialect BBSes
 * expect), feeding a [Screen].
 *
 * Bytes come straight from the connection (telnet layer already removed).
 * In CP437 mode every byte is a glyph; in UTF-8 mode text is decoded and
 * mapped onto the nearest CP437 glyph.
 *
 * Things handled here: cursor movement, erase, insert/delete, scroll regions,
 * SGR colours (16 colours, bold, blink, reverse, conceal, 90-97/100-107 and
 * 256/24-bit colours folded onto the 16-colour palette), iCE colour mode,
 * save/restore cursor, autowrap, cursor show/hide and the cursor-position
 * report BBSes use to detect ANSI and the screen size.
 *
 * ANSI music (ESC[| ... ^N, ESC[N ... ^N and, when enabled, ESC[M ... ^N)
 * goes to [onMusic]; APC strings (SyncTERM sound and file cache commands) go
 * to [onApc].  Sixel pictures (DCS ... q) are drawn on the screen's picture
 * layer; other DCS strings go to [onDcs].  OSC is skipped.
 *
 * To ESC[c it answers as a CTerm (SyncTERM) terminal, which is what makes
 * doors and BBSes ask for and send SyncTERM sound.
 */
class AnsiParser(
    private val screen: Screen,
    var utf8: Boolean = false,
    /** Bytes the terminal must send back (cursor position reports, etc). */
    private val respond: (ByteArray) -> Unit = {},
    private val onBell: () -> Unit = {},
    private val onMusic: (String) -> Unit = {},
    private val onDcs: (String) -> Unit = {},
    /** An APC string's bytes (buffer, length), without ESC _ and ST. */
    private val onApc: (ByteArray, Int) -> Unit = { _, _ -> },
    /** The BBS asked for a different screen size (columns, rows): ESC[=1h / ESC[=3h
     *  (the ANSI.SYS 40x25 / 80x25 modes) or xterm's ESC[8;rows;cols t. */
    private val onResize: (Int, Int) -> Unit = { _, _ -> },
) {
    /** When true, ESC[M with no parameters also starts ANSI music (the old
     *  BananaCom/Qmodem convention).  Off by default because a bare ESC[M
     *  otherwise means "delete line".  ESC[| and ESC[N always start music,
     *  as in SyncTERM; a BBS can change this with ESC[=0M / =1M / =2M. */
    var musicOnCsiM: Boolean
        get() = musicMode == 2
        set(v) { musicMode = if (v) 2 else 1 }
    private var musicMode = 1

    private val sixel = Sixel()
    /** ESC[?80h (as at the start): a picture starts at the cursor and scrolls the
     *  screen when it is too tall; ESC[?80l: it starts top left and never scrolls. */
    private var sixelScroll = true

    private enum class St { GROUND, ESC, CSI, STRING, STRING_ESC, MUSIC }

    private var st = St.GROUND
    private val params = IntArray(16)
    private var nParams = 0
    private var curParam = -1          // -1 = no digits yet for this parameter
    private var privateMark = 0        // '?', '=', '<', '>' or 0
    private var intermediate = 0
    private var stringKind = 0         // 'P' DCS, ']' OSC, '_' APC, '^' PM, 'X' SOS
    private var stringBuf = ByteArray(4096)
    private var stringLen = 0
    private val musicBuf = StringBuilder()

    // UTF-8 decoder state
    private var u8need = 0
    private var u8cp = 0

    // Current graphic rendition
    private var fg = Screen.DEFAULT_FG
    private var bg = Screen.DEFAULT_BG
    private var bold = false
    private var blink = false
    private var reverse = false
    private var conceal = false

    private var savedX = 0
    private var savedY = 0
    private var savedAttrState = intArrayOf(Screen.DEFAULT_FG, Screen.DEFAULT_BG, 0)

    fun feed(data: ByteArray, off: Int = 0, len: Int = data.size) {
        for (i in off until off + len) step(data[i].toInt() and 0xFF)
    }

    fun feed(s: String) = feed(s.toByteArray(Charsets.ISO_8859_1))

    /** Back to power-on state (ESC c). */
    fun reset() {
        st = St.GROUND
        fg = Screen.DEFAULT_FG; bg = Screen.DEFAULT_BG
        bold = false; blink = false; reverse = false; conceal = false
        screen.scrollTop = 0; screen.scrollBottom = screen.rows - 1
        screen.autoWrap = true; screen.cursorVisible = true; screen.iceColors = false
        sixelScroll = true
        screen.clearAll(Screen.DEFAULT_ATTR)
        screen.cursorX = 0; screen.cursorY = 0; screen.wrapPending = false
    }

    /** Attribute word for what is printed now. */
    fun currentAttr(): Int {
        var f = fg
        if (bold && f < 8) f += 8
        var b = bg
        if (reverse) { val t = f; f = b; b = t }
        if (conceal) f = b
        return f or (b shl 4) or (if (blink) Screen.BLINK else 0)
    }

    /** Attribute used to blank cells: the current background, grey text. */
    private fun eraseAttr(): Int {
        val b = if (reverse) (if (bold && fg < 8) fg + 8 else fg) else bg
        return Screen.DEFAULT_FG or (b shl 4)
    }

    private fun step(b: Int) {
        when (st) {
            St.GROUND -> ground(b)
            St.ESC -> escape(b)
            St.CSI -> csi(b)
            St.STRING -> when (b) {
                0x1B -> st = St.STRING_ESC
                0x07 -> if (stringKind == ']'.code) endString() else strAdd(b)
                else -> strAdd(b)
            }
            St.STRING_ESC -> if (b == '\\'.code) endString() else {
                // not a string terminator: an ESC inside the string; keep both
                strAdd(0x1B); strAdd(b)
                st = St.STRING
            }
            St.MUSIC -> when (b) {
                0x0E -> { st = St.GROUND; onMusic(musicBuf.toString()); musicBuf.clear() }
                0x1B -> { st = St.ESC; musicBuf.clear() }
                else -> if (musicBuf.length < 4096) musicBuf.append(b.toChar())
            }
        }
    }

    private fun strAdd(b: Int) {
        if (stringLen == stringBuf.size) {
            if (stringLen >= MAX_STRING) return
            stringBuf = stringBuf.copyOf(minOf(stringBuf.size * 2, MAX_STRING))
        }
        stringBuf[stringLen++] = b.toByte()
    }

    private fun endString() {
        st = St.GROUND
        when (stringKind) {
            'P'.code -> if (!drawSixel()) onDcs(String(stringBuf, 0, stringLen, Charsets.ISO_8859_1))
            '_'.code -> onApc(stringBuf, stringLen)
        }
        stringLen = 0
        if (stringBuf.size > 65536) stringBuf = ByteArray(4096)     // don't hold on to a big upload's buffer
    }

    /** The string is a sixel picture: draw it.  False = it is something else. */
    private fun drawSixel(): Boolean {
        var i = 0
        while (i < stringLen && (stringBuf[i] in 48..57 || stringBuf[i] == ';'.code.toByte())) i++
        if (i >= stringLen || stringBuf[i] != 'q'.code.toByte()) return false
        val s = screen
        val cw = s.cellW; val ch = s.cellH
        val left = if (sixelScroll) s.cursorX * cw else 0
        val bg = PALETTE[if (reverse) fg else bg] or (0xFF shl 24)
        val img = sixel.decode(stringBuf, stringLen, s.cols * cw - left, 4096, bg) ?: return true
        if (!sixelScroll) { s.drawPicture(img, 0, 0); return true }
        val tall = (img.height + ch - 1) / ch
        val end = s.cursorY + tall - 1
        val over = (end - (if (s.cursorY <= s.scrollBottom) s.scrollBottom else s.rows - 1)).coerceAtLeast(0)
        if (over > 0 && s.cursorY <= s.scrollBottom) s.scrollUp(s.scrollTop, s.scrollBottom, over, eraseAttr())
        s.drawPicture(img, left, (s.cursorY - over) * ch)
        s.wrapPending = false
        s.cursorY = (end - over).coerceIn(0, s.rows - 1)       // on the picture's last row, as xterm does
        return true
    }

    private fun ground(b: Int) {
        if (utf8) {
            if (u8need > 0) {
                if (b and 0xC0 == 0x80) {
                    u8cp = (u8cp shl 6) or (b and 0x3F)
                    if (--u8need == 0) print(Cp437.fromUnicode(u8cp))
                    return
                }
                u8need = 0
                print('?'.code)          // broken sequence; fall through with this byte
            }
            when {
                b >= 0xF0 -> { u8need = 3; u8cp = b and 0x07; return }
                b >= 0xE0 -> { u8need = 2; u8cp = b and 0x0F; return }
                b >= 0xC0 -> { u8need = 1; u8cp = b and 0x1F; return }
                b >= 0x80 -> { print('?'.code); return }
            }
        }
        when (b) {
            0x1B -> st = St.ESC
            0x00 -> {}
            0x07 -> onBell()
            0x08 -> { screen.wrapPending = false; if (screen.cursorX > 0) screen.cursorX-- }
            0x09 -> {
                screen.wrapPending = false
                screen.cursorX = ((screen.cursorX / 8) + 1) * 8
                if (screen.cursorX >= screen.cols) screen.cursorX = screen.cols - 1
            }
            0x0A -> lineFeed()
            0x0C -> { screen.clearAll(eraseAttr()); screen.cursorX = 0; screen.cursorY = 0; screen.wrapPending = false }
            0x0D -> { screen.cursorX = 0; screen.wrapPending = false }
            else -> if (utf8 && b < 0x20) {} else print(b)
        }
        screen.version++
    }

    private fun print(glyph: Int) {
        if (screen.wrapPending) {
            screen.wrapPending = false
            if (screen.autoWrap) { screen.cursorX = 0; lineFeed() }
        }
        screen.put(screen.cursorX, screen.cursorY, glyph, currentAttr())
        if (screen.cursorX >= screen.cols - 1) {
            screen.cursorX = screen.cols - 1
            screen.wrapPending = true
        } else screen.cursorX++
    }

    private fun lineFeed() {
        screen.wrapPending = false
        if (screen.cursorY == screen.scrollBottom) {
            screen.scrollUp(screen.scrollTop, screen.scrollBottom, 1, eraseAttr())
        } else if (screen.cursorY < screen.rows - 1) screen.cursorY++
    }

    private fun reverseIndex() {
        screen.wrapPending = false
        if (screen.cursorY == screen.scrollTop) {
            screen.scrollDown(screen.scrollTop, screen.scrollBottom, 1, eraseAttr())
        } else if (screen.cursorY > 0) screen.cursorY--
    }

    private fun escape(b: Int) {
        st = St.GROUND
        when (b.toChar()) {
            '[' -> {
                st = St.CSI; nParams = 0; curParam = -1; privateMark = 0; intermediate = 0
            }
            'P', ']', '_', '^', 'X' -> { st = St.STRING; stringKind = b; stringLen = 0 }
            '7' -> saveCursor()
            '8' -> restoreCursor()
            'c' -> reset()
            'D' -> lineFeed()
            'E' -> { screen.cursorX = 0; lineFeed() }
            'M' -> reverseIndex()
            else -> {}   // unknown; drop it
        }
    }

    private fun csi(b: Int) {
        when (b) {
            in 0x30..0x39 -> {
                curParam = if (curParam < 0) b - 0x30 else (curParam * 10 + (b - 0x30)).coerceAtMost(99999)
            }
            0x3B -> {   // ';'
                if (nParams < params.size) params[nParams++] = curParam
                curParam = -1
            }
            0x3C, 0x3D, 0x3E, 0x3F -> {   // < = > ?
                if (nParams == 0 && curParam < 0) privateMark = b
            }
            in 0x20..0x2F -> intermediate = b
            in 0x40..0x7E -> {
                if (curParam >= 0 || nParams > 0) {
                    if (nParams < params.size) params[nParams++] = curParam
                }
                st = St.GROUND
                dispatch(b.toChar())
            }
            0x1B -> st = St.ESC          // abandoned sequence
            0x18, 0x1A -> st = St.GROUND // CAN / SUB cancel
            else -> {}                   // stray control inside CSI: ignore
        }
    }

    /** Parameter i, or [def] when missing or empty. */
    private fun p(i: Int, def: Int): Int = if (i < nParams && params[i] >= 0) params[i] else def
    private fun p1(i: Int) = p(i, 1).coerceAtLeast(1)

    private fun dispatch(final: Char) {
        val s = screen
        if (privateMark == '?'.code) {
            when (final) {
                'h', 'l' -> {
                    val on = final == 'h'
                    for (i in 0 until nParams.coerceAtLeast(1)) when (p(i, 0)) {
                        7 -> s.autoWrap = on
                        25 -> s.cursorVisible = on
                        33 -> s.iceColors = on          // SyncTERM: blink -> bright background
                        80 -> sixelScroll = on
                    }
                }
            }
            if (final == 'S' && p(0, 0) == 2 && p(1, 0) in intArrayOf(1, 4))      // how big can a picture be?
                respond("\u001b[?2;0;${s.cols * s.cellW};${s.rows * s.cellH}S".toByteArray())
            else if (final == 'S' && p(0, 0) == 1 && p(1, 0) in intArrayOf(1, 4)) respond("\u001b[?1;0;1024S".toByteArray())
            s.version++
            return
        }
        if (privateMark == '<'.code && final == 'c' && p(0, 0) == 0) {    // SyncTERM's "what can you do": bright backgrounds, pictures
            respond("\u001b[<0;2;4c".toByteArray())
            return
        }
        if (privateMark == '='.code && final == 'n' && p(0, 0) == 3) {    // SyncTERM: the size of a character cell
            respond("\u001b[=3;${s.cellH};${s.cellW}n".toByteArray())
            return
        }
        if (privateMark == '='.code && final == 'M') {     // CTSAM: which sequences start ANSI music
            musicMode = p(0, 0).coerceIn(0, 2)
            return
        }
        if (privateMark == '='.code && (final == 'h' || final == 'l') && nParams <= 1) {
            // ANSI.SYS screen modes: 0/1 = 40 columns, 2/3 = 80 columns (mono/colour).  Other values
            // (SyncTERM's =255h DoorWay mode etc.) are not screen sizes: ignored.
            when (p(0, -1)) {
                0, 1 -> onResize(40, screen.rows)     // columns only: keep the caller's row count
                2, 3 -> onResize(80, screen.rows)
            }
            return
        }
        if (privateMark != 0) {     // '=', '<', '>' : other SyncTERM/xterm extensions we don't do
            return
        }
        if (intermediate != 0) {    // e.g. "CSI n SP D" font selection: ignore
            return
        }
        if (final == 't' && p(0, 0) == 8) {     // xterm: resize to rows;cols (0 = keep)
            val r = p(1, 0).let { if (it <= 0) screen.rows else it }
            val c = p(2, 0).let { if (it <= 0) screen.cols else it }
            if (c in 20..255 && r in 10..100) onResize(c, r)
            return
        }
        when (final) {
            'A' -> { s.wrapPending = false; s.cursorY = (s.cursorY - p1(0)).coerceAtLeast(if (s.cursorY >= s.scrollTop) s.scrollTop else 0) }
            'B' -> { s.wrapPending = false; s.cursorY = (s.cursorY + p1(0)).coerceAtMost(if (s.cursorY <= s.scrollBottom) s.scrollBottom else s.rows - 1) }
            'C' -> { s.wrapPending = false; s.cursorX = (s.cursorX + p1(0)).coerceAtMost(s.cols - 1) }
            'D' -> { s.wrapPending = false; s.cursorX = (s.cursorX - p1(0)).coerceAtLeast(0) }
            'E' -> { s.wrapPending = false; s.cursorX = 0; s.cursorY = (s.cursorY + p1(0)).coerceAtMost(s.rows - 1) }
            'F' -> { s.wrapPending = false; s.cursorX = 0; s.cursorY = (s.cursorY - p1(0)).coerceAtLeast(0) }
            'G', '`' -> { s.wrapPending = false; s.cursorX = (p1(0) - 1).coerceIn(0, s.cols - 1) }
            'd' -> { s.wrapPending = false; s.cursorY = (p1(0) - 1).coerceIn(0, s.rows - 1) }
            'H', 'f' -> {
                s.wrapPending = false
                s.cursorY = (p1(0) - 1).coerceIn(0, s.rows - 1)
                s.cursorX = (p1(1) - 1).coerceIn(0, s.cols - 1)
            }
            'J' -> when (p(0, 0)) {
                0 -> { s.eraseCells(s.cursorY, s.cursorX, s.cols, eraseAttr()); s.eraseRows(s.cursorY + 1, s.rows, eraseAttr()) }
                1 -> { s.eraseRows(0, s.cursorY, eraseAttr()); s.eraseCells(s.cursorY, 0, s.cursorX + 1, eraseAttr()) }
                else -> {   // 2 (and 3): whole screen; ANSI.SYS also homes the cursor
                    s.clearAll(eraseAttr()); s.cursorX = 0; s.cursorY = 0; s.wrapPending = false
                }
            }
            'K' -> when (p(0, 0)) {
                0 -> s.eraseCells(s.cursorY, s.cursorX, s.cols, eraseAttr())
                1 -> s.eraseCells(s.cursorY, 0, s.cursorX + 1, eraseAttr())
                else -> s.eraseCells(s.cursorY, 0, s.cols, eraseAttr())
            }
            'L' -> if (s.cursorY in s.scrollTop..s.scrollBottom) s.scrollDown(s.cursorY, s.scrollBottom, p1(0), eraseAttr())
            'M' -> if (musicMode == 2 && nParams == 0) { st = St.MUSIC; musicBuf.clear() }
                   else if (s.cursorY in s.scrollTop..s.scrollBottom) s.scrollUp(s.cursorY, s.scrollBottom, p1(0), eraseAttr())
            'N' -> if (musicMode >= 1 && nParams == 0) { st = St.MUSIC; musicBuf.clear() }
            '|' -> { st = St.MUSIC; musicBuf.clear() }          // SyncTERM-style ANSI music
            '@' -> s.insertCells(s.cursorX, s.cursorY, p1(0), eraseAttr())
            'P' -> s.deleteCells(s.cursorX, s.cursorY, p1(0), eraseAttr())
            'X' -> s.eraseCells(s.cursorY, s.cursorX, s.cursorX + p1(0), eraseAttr())
            'S' -> s.scrollUp(s.scrollTop, s.scrollBottom, p1(0), eraseAttr())
            'T' -> s.scrollDown(s.scrollTop, s.scrollBottom, p1(0), eraseAttr())
            'm' -> sgr()
            's' -> saveCursor()
            'u' -> restoreCursor()
            'r' -> {
                val top = (p(0, 1) - 1).coerceIn(0, s.rows - 1)
                val bot = (p(1, s.rows) - 1).coerceIn(0, s.rows - 1)
                if (top < bot) { s.scrollTop = top; s.scrollBottom = bot } else { s.scrollTop = 0; s.scrollBottom = s.rows - 1 }
                s.cursorX = 0; s.cursorY = 0; s.wrapPending = false
            }
            'n' -> when (p(0, 0)) {
                5 -> respond("\u001b[0n".toByteArray())
                6 -> respond("\u001b[${s.cursorY + 1};${s.cursorX + 1}R".toByteArray())
            }
            'c' -> if (p(0, 0) == 0) respond(CTERM_DA.toByteArray())
            else -> {}
        }
        s.version++
    }

    private fun sgr() {
        if (nParams == 0) { resetSgr(); return }
        var i = 0
        while (i < nParams) {
            when (val v = p(i, 0)) {
                0 -> resetSgr()
                1 -> bold = true
                2, 22 -> bold = false
                5, 6 -> blink = true
                25 -> blink = false
                7 -> reverse = true
                27 -> reverse = false
                8 -> conceal = true
                28 -> conceal = false
                in 30..37 -> fg = v - 30
                39 -> fg = Screen.DEFAULT_FG
                in 40..47 -> bg = v - 40
                49 -> bg = Screen.DEFAULT_BG
                in 90..97 -> fg = v - 90 + 8
                in 100..107 -> bg = v - 100 + 8
                38, 48 -> {
                    val idx: Int
                    when (p(i + 1, -1)) {
                        5 -> { idx = xterm256To16(p(i + 2, 0)); i += 2 }
                        2 -> { idx = nearest16(p(i + 2, 0), p(i + 3, 0), p(i + 4, 0)); i += 4 }
                        else -> { i++; continue }
                    }
                    if (v == 38) fg = idx else bg = idx
                }
            }
            i++
        }
    }

    private fun resetSgr() {
        fg = Screen.DEFAULT_FG; bg = Screen.DEFAULT_BG
        bold = false; blink = false; reverse = false; conceal = false
    }

    private fun saveCursor() {
        savedX = screen.cursorX; savedY = screen.cursorY
        savedAttrState = intArrayOf(fg, bg, (if (bold) 1 else 0) or (if (blink) 2 else 0) or (if (reverse) 4 else 0))
    }

    private fun restoreCursor() {
        screen.cursorX = savedX.coerceIn(0, screen.cols - 1)
        screen.cursorY = savedY.coerceIn(0, screen.rows - 1)
        screen.wrapPending = false
    }

    companion object {
        private const val MAX_STRING = 32 shl 20  // a sixel picture or an uploaded sound can be big

        /** "CTerm" 1.316: SyncTERM-compatible (sound APCs, ANSI music), before JPEG XL blobs (1.329). */
        const val CTERM_DA = "\u001b[=67;84;101;114;109;1;316c"

        /** The 16 VGA colours in ANSI order, as 0xRRGGBB. */
        val PALETTE = intArrayOf(
            0x000000, 0xAA0000, 0x00AA00, 0xAA5500, 0x0000AA, 0xAA00AA, 0x00AAAA, 0xAAAAAA,
            0x555555, 0xFF5555, 0x55FF55, 0xFFFF55, 0x5555FF, 0xFF55FF, 0x55FFFF, 0xFFFFFF,
        )

        /** xterm's default 16 colours: what 256-colour/RGB senders expect the
         *  basic colours to look like, so the match is done against these. */
        private val MATCH = intArrayOf(
            0x000000, 0xCD0000, 0x00CD00, 0xCDCD00, 0x0000EE, 0xCD00CD, 0x00CDCD, 0xE5E5E5,
            0x7F7F7F, 0xFF0000, 0x00FF00, 0xFFFF00, 0x5C5CFF, 0xFF00FF, 0x00FFFF, 0xFFFFFF,
        )

        fun nearest16(r: Int, g: Int, b: Int): Int {
            var best = 0; var bestD = Int.MAX_VALUE
            for (k in 0 until 16) {
                val c = MATCH[k]
                val dr = ((c shr 16) and 0xFF) - r
                val dg = ((c shr 8) and 0xFF) - g
                val db = (c and 0xFF) - b
                val d = 3 * dr * dr + 4 * dg * dg + 2 * db * db
                if (d < bestD) { bestD = d; best = k }
            }
            return best
        }

        fun xterm256To16(n: Int): Int = when {
            n < 16 -> n
            n < 232 -> {
                val v = n - 16
                val lv = intArrayOf(0, 95, 135, 175, 215, 255)
                nearest16(lv[v / 36], lv[(v / 6) % 6], lv[v % 6])
            }
            n < 256 -> { val g = 8 + (n - 232) * 10; nearest16(g, g, g) }
            else -> 7
        }
    }
}

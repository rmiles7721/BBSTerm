package net.shadowscope.bbsterm

import net.shadowscope.bbsterm.terminal.AnsiParser
import net.shadowscope.bbsterm.terminal.Screen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnsiParserTest {
    private fun term(cols: Int = 80, rows: Int = 25): Triple<Screen, AnsiParser, MutableList<String>> {
        val s = Screen(cols, rows)
        val replies = mutableListOf<String>()
        return Triple(s, AnsiParser(s, respond = { replies += String(it) }), replies)
    }

    @Test fun plainTextAndNewline() {
        val (s, p) = term()
        p.feed("Hello\r\nWorld")
        assertEquals("Hello", s.rowText(0))
        assertEquals("World", s.rowText(1))
        assertEquals(5, s.cursorX); assertEquals(1, s.cursorY)
    }

    @Test fun cursorPositionAndReport() {
        val (s, p, r) = term()
        p.feed("\u001b[10;20HX\u001b[6n")
        assertEquals('X'.code, s.glyphAt(19, 9))
        assertEquals(listOf("\u001b[10;21R"), r)
    }

    @Test fun sgrColoursBoldBlink() {
        val (s, p) = term()
        p.feed("\u001b[1;31;44mA\u001b[0;5;32mB\u001b[0m")
        val a = s.attrAt(0, 0)
        assertEquals(9, Screen.fgOf(a))        // bright red
        assertEquals(4, Screen.bgOf(a))        // blue
        val b = s.attrAt(1, 0)
        assertEquals(2, Screen.fgOf(b))
        assertTrue(Screen.blinkOf(b))
    }

    @Test fun cp437HighBytesAreGlyphs() {
        val (s, p) = term()
        p.feed(byteArrayOf(0xC9.toByte(), 0xCD.toByte(), 0xBB.toByte(), 0xDB.toByte()))
        assertEquals("╔═╗█", s.rowText(0))
    }

    @Test fun utf8IsMappedToCp437() {
        val s = Screen(80, 25)
        val p = AnsiParser(s, utf8 = true)
        p.feed("╔═╗█é".toByteArray(Charsets.UTF_8))
        assertEquals("╔═╗█é", s.rowText(0))
    }

    @Test fun eightyColumnLineThenCrlfDoesNotDoubleSpace() {
        val (s, p) = term()
        p.feed("x".repeat(80) + "\r\nnext")
        assertEquals("x".repeat(80), s.rowText(0))
        assertEquals("next", s.rowText(1))
    }

    @Test fun writingBottomRightCellDoesNotScroll() {
        val (s, p) = term()
        p.feed("top\u001b[25;80HZ")
        assertEquals("top", s.rowText(0))
        assertEquals('Z'.code, s.glyphAt(79, 24))
    }

    @Test fun autowrapAndScroll() {
        val (s, p) = term(cols = 10, rows = 3)
        p.feed("0123456789AB\r\nline2\r\nline3")
        assertEquals("AB", s.rowText(0))
        assertEquals("line2", s.rowText(1))
        assertEquals("line3", s.rowText(2))
        assertEquals(1, s.scrollback.size)
    }

    @Test fun clearScreenHomesCursorAndUsesBackground() {
        val (s, p) = term()
        p.feed("junk\u001b[44m\u001b[2J")
        assertEquals("", s.rowText(0))
        assertEquals(0, s.cursorX); assertEquals(0, s.cursorY)
        assertEquals(4, Screen.bgOf(s.attrAt(40, 12)))
    }

    @Test fun eraseLineAndInsertDelete() {
        val (s, p) = term()
        p.feed("abcdef\u001b[1;3H\u001b[K")
        assertEquals("ab", s.rowText(0))
        p.feed("\u001b[2;1Hxyz\u001b[2;1H\u001b[2@")
        assertEquals("  xyz", s.rowText(1))
        p.feed("\u001b[2;1H\u001b[3P")
        assertEquals("yz", s.rowText(1))
    }

    @Test fun scrollRegion() {
        val (s, p) = term(cols = 10, rows = 5)
        p.feed("A\r\nB\r\nC\r\nD\r\nE")
        p.feed("\u001b[2;4r\u001b[4;1H\nX")
        assertEquals("A", s.rowText(0))
        assertEquals("C", s.rowText(1))
        assertEquals("D", s.rowText(2))
        assertEquals("X", s.rowText(3))
        assertEquals("E", s.rowText(4))
    }

    @Test fun saveRestoreCursor() {
        val (s, p) = term()
        p.feed("\u001b[5;5H\u001b[s\u001b[1;1Hhi\u001b[uX")
        assertEquals('X'.code, s.glyphAt(4, 4))
    }

    @Test fun iceColourMode() {
        val (s, p) = term()
        p.feed("\u001b[?33h")
        assertTrue(s.iceColors)
        p.feed("\u001b[?33l")
        assertTrue(!s.iceColors)
    }

    @Test fun musicIsSwallowedNotPrinted() {
        val s = Screen(80, 25)
        var music = ""
        val p = AnsiParser(s, onMusic = { music = it })
        p.feed("A\u001b[|MFT120L8CDEFG\u000eB")
        assertEquals("AB", s.rowText(0))
        assertEquals("MFT120L8CDEFG", music)
    }

    @Test fun sixelIsDrawnNotPrinted() {
        val (s, p) = term()
        p.feed("A\u001bPq#0;2;100;0;0~~~\u001b\\")                   // no size given: dots are two lines high
        assertEquals("A", s.rowText(0))
        val pic = s.picture!!
        assertEquals(0xFFFF0000.toInt(), pic[11 * 640 + 8 + 2])
        assertEquals(0, pic[12 * 640 + 16])
        assertEquals(0, pic[0])                                       // the A has no picture on it
    }

    @Test fun sixelSizeRepeatAndColours() {
        val (s, p) = term()
        p.feed("\u001b[3;5H\u001bP0;1;0q\"1;1;20;12#1;2;0;100;0!10~$#2;2;0;0;100!10?!10~-#1!20@\u001b\\")
        val pic = s.picture!!
        fun at(x: Int, y: Int) = pic[(2 * 16 + y) * 640 + 4 * 8 + x]
        assertEquals(0xFF00FF00.toInt(), at(0, 0))
        assertEquals(0xFF00FF00.toInt(), at(9, 5))
        assertEquals(0xFF0000FF.toInt(), at(10, 0))
        assertEquals(0xFF00FF00.toInt(), at(19, 6))
        assertEquals(0, at(0, 7))                                     // P2 = 1: what wasn't painted is left alone
        assertEquals(0, at(20, 0))
        p.feed("\u001b[3;5HX")                                        // text takes the picture off its cell only
        assertEquals(0, at(0, 0)); assertEquals(0xFF0000FF.toInt(), at(10, 0))
        p.feed("\u001b[2J"); assertTrue(s.picture == null)
    }

    @Test fun sixelScrollsWithTheText() {
        val (s, p) = term()
        p.feed("\u001b[25;1Hlast\u001b[25;1H\u001bPq\"1;1;8;32#3;2;100;100;100!8~-!8~-!8~-!8~-!8~-!8B\u001b\\")
        assertEquals("last", s.rowText(23))                           // two rows high: one line scrolled
        assertEquals(24, s.cursorY)
        assertTrue(s.pictureRows[23] && s.pictureRows[24])
        p.feed("\u001b[25;1H\n")
        assertTrue(s.pictureRows[22] && s.pictureRows[23] && !s.pictureRows[24])
        assertEquals(-1, s.picture!![22 * 16 * 640])
    }

    @Test fun sixelTopLeftMode() {
        val (s, p) = term()
        p.feed("\u001b[10;10H\u001b[?80l\u001bP9;1q#1;2;100;0;0~\u001b\\")
        assertEquals(0xFFFF0000.toInt(), s.picture!![0])
        assertEquals(9, s.cursorY)
    }

    @Test fun otherDcsStringsAreNotPictures() {
        val s = Screen(80, 25)
        var dcs = ""
        val p = AnsiParser(s, onDcs = { dcs = it })
        p.feed("A\u001bP\$qm\u001b\\B")
        assertEquals("AB", s.rowText(0))
        assertEquals("\$qm", dcs)
        assertTrue(s.picture == null)
    }

    @Test fun answersPictureQuestions() {
        val (_, p, r) = term()
        p.feed("\u001b[<c\u001b[?2;1S\u001b[=3n")
        assertEquals(listOf("\u001b[<0;2;4c", "\u001b[?2;0;640;400S", "\u001b[=3;16;8n"), r)
    }

    /** A real picture made by libsixel, when SIXEL_FILE names one (see SIXEL_OUT). */
    @Test fun realPicture() {
        val f = System.getenv("SIXEL_FILE") ?: return
        val (s, p) = term()
        val data = java.io.File(f).readBytes()
        val t = System.nanoTime()
        p.feed("\u001b[2;10H"); p.feed(data)
        println("decoded ${data.size} bytes in ${(System.nanoTime() - t) / 1000000} ms")
        val out = java.awt.image.BufferedImage(640, 400, java.awt.image.BufferedImage.TYPE_INT_RGB)
        out.setRGB(0, 0, 640, 400, s.picture!!, 0, 640)
        javax.imageio.ImageIO.write(out, "png", java.io.File(System.getenv("SIXEL_OUT")))
    }

    @Test fun twoFiftySixColourFoldsToSixteen() {
        val (s, p) = term()
        p.feed("\u001b[38;5;196mR\u001b[38;2;0;0;170mB")
        assertEquals(9, Screen.fgOf(s.attrAt(0, 0)))   // bright red
        assertEquals(4, Screen.fgOf(s.attrAt(1, 0)))   // blue
    }

    @Test fun mysticStyleAnsiDetect() {
        // Mystic and Synchronet probe for ANSI by moving far away and asking where the cursor is
        val (_, p, r) = term()
        p.feed("\u001b[s\u001b[255B\u001b[255C\u001b[6n\u001b[u")
        assertEquals(listOf("\u001b[25;80R"), r)
    }
}

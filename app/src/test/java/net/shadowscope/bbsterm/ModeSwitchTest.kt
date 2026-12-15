package net.shadowscope.bbsterm

import net.shadowscope.bbsterm.terminal.AnsiParser
import net.shadowscope.bbsterm.terminal.Screen
import org.junit.Assert.assertEquals
import org.junit.Test

/** ESC[=3h / ESC[=1h (ANSI.SYS 80x25 / 40x25) and xterm ESC[8;r;ct switch the screen size. */
class ModeSwitchTest {
    private fun term(cols: Int): Pair<Screen, AnsiParser> {
        val s = Screen(cols, 25)
        lateinit var p: AnsiParser
        p = AnsiParser(s, onResize = { c, r -> s.resize(c, r) })
        return s to p
    }

    @Test fun switchTo80AndBack() {
        val (s, p) = term(40)
        p.feed("menu\u001b[=3h")
        assertEquals(80, s.cols)
        p.feed("\u001b[1;70HX\u001b[6n")
        assertEquals('X'.code, s.glyphAt(69, 0))
        p.feed("\u001b[=1hback")
        assertEquals(40, s.cols)
        assertEquals("back", s.rowText(0))
    }

    @Test fun monoModesToo() {
        val (s, p) = term(40)
        p.feed("\u001b[=2h"); assertEquals(80, s.cols)
        p.feed("\u001b[=0h"); assertEquals(40, s.cols)
    }

    @Test fun otherEqualsModesIgnored() {
        val (s, p) = term(40)
        p.feed("\u001b[=255h\u001b[=7h\u001b[=1M")
        assertEquals(40, s.cols)
    }

    @Test fun xtermResize() {
        val (s, p) = term(40)
        p.feed("\u001b[8;25;80t"); assertEquals(80, s.cols)
        p.feed("\u001b[8;0;40t"); assertEquals(40, s.cols); assertEquals(25, s.rows)
    }

    @Test fun cursorReportUsesNewWidth() {
        val s = Screen(40, 25)
        val replies = mutableListOf<String>()
        val p = AnsiParser(s, respond = { replies += String(it) }, onResize = { c, r -> s.resize(c, r) })
        p.feed("\u001b[=3h\u001b[255;255H\u001b[6n")
        assertEquals(listOf("\u001b[25;80R"), replies)
    }
}

class ModeSwitchRowsTest {
    @Test fun switchKeepsRowCount() {
        val s = Screen(40, 50)
        val p = AnsiParser(s, onResize = { c, r -> s.resize(c, r) })
        p.feed("\u001b[=3h"); assertEquals(80, s.cols); assertEquals(50, s.rows)
        p.feed("\u001b[=1h"); assertEquals(40, s.cols); assertEquals(50, s.rows)
    }
}

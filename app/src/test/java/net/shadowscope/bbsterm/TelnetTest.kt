package net.shadowscope.bbsterm

import net.shadowscope.bbsterm.net.Telnet
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TelnetTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private val IAC = 255; private val WILL = 251; private val WONT = 252; private val DO = 253; private val DONT = 254
    private val SB = 250; private val SE = 240

    @Test fun stripsCommandsAndKeepsData() {
        val sent = mutableListOf<ByteArray>()
        val t = Telnet("ANSI", 80, 25) { sent += it }
        val data = t.receive(b('H'.code, IAC, WILL, 1, 'i'.code, IAC, IAC, 'x'.code), 8)
        assertArrayEquals(b('H'.code, 'i'.code, 255, 'x'.code), data)
        assertTrue(t.remoteEcho)
        assertArrayEquals(b(IAC, DO, 1), sent.last())
    }

    @Test fun answersTerminalTypeAndWindowSize() {
        val sent = mutableListOf<ByteArray>()
        val t = Telnet("ANSI", 80, 25) { sent += it }
        t.start()
        sent.clear()
        // server agrees to our WILL TTYPE / WILL NAWS: no duplicate WILL, but NAWS is sent
        t.receive(b(IAC, DO, 24, IAC, DO, 31), 6)
        assertEquals(1, sent.size)
        assertArrayEquals(b(IAC, SB, 31, 0, 80, 0, 25, IAC, SE), sent[0])
        sent.clear()
        t.receive(b(IAC, SB, 24, 1, IAC, SE), 6)
        assertArrayEquals(b(IAC, SB, 24, 0, 'A'.code, 'N'.code, 'S'.code, 'I'.code, IAC, SE), sent[0])
    }

    @Test fun refusesUnknownOptions() {
        val sent = mutableListOf<ByteArray>()
        val t = Telnet("ANSI", 80, 25) { sent += it }
        t.receive(b(IAC, DO, 39, IAC, WILL, 5), 6)
        assertArrayEquals(b(IAC, WONT, 39), sent[0])
        assertArrayEquals(b(IAC, DONT, 5), sent[1])
    }

    @Test fun crNulBecomesCr() {
        val t = Telnet("ANSI", 80, 25) { }
        assertArrayEquals(b(13, 'a'.code, 13, 10), t.receive(b(13, 0, 'a'.code, 13, 10), 5))
    }

    @Test fun encodeEscapesIacAndPadsCr() {
        val t = Telnet("ANSI", 80, 25) { }
        assertArrayEquals(b(IAC, IAC, 13, 0, 'x'.code), t.encode(b(IAC, 13, 'x'.code)))
        t.receive(b(IAC, DO, 0), 3)            // now binary: no CR padding
        assertArrayEquals(b(13), t.encode(b(13)))
    }

    @Test fun nawsEscapesIacInSize() {
        val sent = mutableListOf<ByteArray>()
        val t = Telnet("ANSI", 255, 25) { sent += it }
        t.receive(b(IAC, DO, 31), 3)
        assertArrayEquals(b(IAC, WILL, 31), sent[0])
        assertArrayEquals(b(IAC, SB, 31, 0, IAC, IAC, 0, 25, IAC, SE), sent[1])
    }
}

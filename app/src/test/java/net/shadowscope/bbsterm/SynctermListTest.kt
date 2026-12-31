package net.shadowscope.bbsterm

import net.shadowscope.bbsterm.data.Entry
import net.shadowscope.bbsterm.data.SynctermList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SynctermListTest {
    private val sample = """
        ; comment
        [Example BBS]
        	ConnectionType=Telnet
        	Address=bbs.example.com
        	Port=2323
        	ScreenMode=80x50
        	UserName=sysop

        [SSH only board]
        	ConnectionType=SSH
        	Address=ssh.example.com
        	Port=22

        [C64 Board]
        	Address=c64.example.org:6400
        	ScreenMode=C64

        [Raw]
        	ConnectionType=Raw
        	Address=10.0.0.5
    """.trimIndent()

    @Test fun parsesSupportedEntries() {
        val list = SynctermList.parse(sample)
        assertEquals(listOf("Example BBS", "SSH only board", "C64 Board", "Raw"), list.map { it.entry.name })
        val a = list[0].entry
        assertEquals("bbs.example.com", a.host); assertEquals(2323, a.port)
        assertEquals(80, a.cols); assertEquals(50, a.rows); assertEquals("sysop", a.username)
        assertNull(list[0].password)
        val h = list[1].entry
        assertEquals(Entry.Protocol.SSH, h.protocol); assertEquals(22, h.port)
        val c = list[2].entry
        assertEquals("c64.example.org", c.host); assertEquals(6400, c.port); assertEquals(40, c.cols)
        assertEquals(Entry.Protocol.RAW, list[3].entry.protocol); assertEquals(23, list[3].entry.port)
    }

    @Test fun roundTrip() {
        val e = Entry(name = "Board", host = "h.example", port = 23, cols = 80, rows = 25)
        val back = SynctermList.parse(SynctermList.write(listOf(e)))
        assertEquals(1, back.size)
        assertEquals("h.example", back[0].entry.host)
        assertEquals(80, back[0].entry.cols)
        val ssh = SynctermList.parse(SynctermList.write(listOf(e.copy(protocol = Entry.Protocol.SSH, port = 2222))))
        assertEquals(Entry.Protocol.SSH, ssh[0].entry.protocol); assertEquals(2222, ssh[0].entry.port)
    }
}

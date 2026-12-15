package net.shadowscope.bbsterm

import net.shadowscope.bbsterm.data.Entry
import net.shadowscope.bbsterm.net.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** A whole session against a tiny fake telnet BBS on localhost. */
class SessionLoopbackTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun negotiatesDrawsAndTypes() {
        val server = ServerSocket(0)
        val received = ByteArrayOutputStream()
        val gotTyping = CountDownLatch(1)
        thread(isDaemon = true) {
            server.accept().use { c ->
                val o = c.getOutputStream(); val i = c.getInputStream()
                // DO TTYPE, DO NAWS, WILL ECHO, then ask for the terminal type
                o.write(b(255, 253, 24, 255, 253, 31, 255, 251, 1, 255, 250, 24, 1, 255, 240))
                o.write("\u001b[2J\u001b[1;1H\u001b[1;36mWelcome\u001b[0m to the test board\r\n\u001b[6n".toByteArray())
                o.flush()
                val buf = ByteArray(1024)
                val deadline = System.currentTimeMillis() + 5000
                while (System.currentTimeMillis() < deadline) {
                    val n = i.read(buf); if (n < 0) break
                    synchronized(received) { received.write(buf, 0, n) }
                    if (String(received.toByteArray(), Charsets.ISO_8859_1).contains("hi\r\u0000")) { gotTyping.countDown(); break }
                }
            }
        }

        val connected = CountDownLatch(1)
        val drawn = CountDownLatch(1)
        val s = Session(Entry(name = "test", host = "127.0.0.1", port = server.localPort), null)
        s.onStateChange = { if (s.state == Session.State.CONNECTED) connected.countDown() }
        s.onChange = { if (synchronized(s.screen) { s.screen.rowText(0) }.contains("board")) drawn.countDown() }
        s.connect()
        assertTrue("connect", connected.await(5, TimeUnit.SECONDS))
        assertTrue("draw", drawn.await(5, TimeUnit.SECONDS))
        Thread.sleep(200)
        s.sendText("hi\n")
        assertTrue("typing reached server", gotTyping.await(5, TimeUnit.SECONDS))

        assertEquals("Welcome to the test board", s.screen.rowText(0))
        assertEquals(14, s.screen.attrAt(0, 0) and 0x0F)    // bright cyan (ANSI order)

        val wire = String(synchronized(received) { received.toByteArray() }, Charsets.ISO_8859_1)
        assertTrue("terminal type", wire.contains("ÿú\u0018\u0000ANSIÿð"))
        assertTrue("window size", wire.contains("ÿú\u001f\u0000P\u0000\u0019ÿð"))
        assertTrue("cursor report", wire.contains("\u001b[2;1R"))
        s.disconnect()
        server.close()
    }
}

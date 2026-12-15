package net.shadowscope.bbsterm

import net.shadowscope.bbsterm.data.Entry
import net.shadowscope.bbsterm.net.Session
import net.shadowscope.bbsterm.transfer.DownloadSink
import net.shadowscope.bbsterm.transfer.Progress
import net.shadowscope.bbsterm.transfer.SavedFile
import net.shadowscope.bbsterm.transfer.SinkFile
import net.shadowscope.bbsterm.transfer.UploadFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * A fake telnet BBS that starts lsz (Zmodem) mid-session, like a BBS file
 * section does: the app must notice, download, then show the BBS again.
 */
class SessionDownloadTest {
    private val lsz: String? = (listOfNotNull(System.getenv("LSZ"), "/tmp/lrzsz/src/lsz") +
        (System.getenv("PATH") ?: "").split(File.pathSeparator).flatMap { listOf("$it/lsz", "$it/sz") })
        .firstOrNull { File(it).canExecute() }

    private class DirSink(val dir: File) : DownloadSink {
        override fun create(name: String, size: Long): SinkFile {
            val part = File(dir, "$name.part")
            val out = FileOutputStream(part)
            return object : SinkFile {
                override val out: OutputStream = out
                override fun commit(): SavedFile { val f = File(dir, name); part.renameTo(f); return SavedFile(name, f.length(), dir.path, null) }
                override fun abort() { part.delete() }
            }
        }
    }

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /** Telnet server side: data from the client with commands removed and IAC IAC undone. */
    private fun telnetDecode(ins: InputStream, out: OutputStream) {
        var st = 0
        while (true) {
            val c = try { ins.read() } catch (_: Exception) { -1 }
            if (c < 0) return
            when (st) {
                0 -> if (c == 255) st = 1 else { out.write(c); out.flush() }
                1 -> st = when (c) { 255 -> { out.write(255); out.flush(); 0 }; 250 -> 3; in 251..254 -> 2; else -> 0 }
                2 -> st = 0
                3 -> if (c == 255) st = 4
                4 -> st = if (c == 240) 0 else 3
            }
        }
    }

    @Test fun zmodemAutoStartsAndScreenResumes() {
        assumeTrue(lsz != null)
        val src = Files.createTempDirectory("bbs-src").toFile()
        val dst = Files.createTempDirectory("bbs-dst").toFile()
        val data = Random(42).nextBytes(250_000).also { for (i in 0 until 2000 step 3) it[i] = 0xFF.toByte() }
        File(src, "FILES.ZIP").writeBytes(data)

        val server = ServerSocket(0)
        thread(isDaemon = true) {
            server.accept().use { c ->
                val o = c.getOutputStream()
                o.write(b(255, 251, 0, 255, 253, 0, 255, 251, 3))       // WILL BINARY, DO BINARY, WILL SGA
                o.write("Ready to send FILES.ZIP\r\n".toByteArray()); o.flush()
                Thread.sleep(300)
                val p = ProcessBuilder(lsz, "-q", "FILES.ZIP").directory(src).start()
                thread(isDaemon = true) { telnetDecode(c.getInputStream(), p.outputStream) }
                val buf = ByteArray(8192)
                while (true) {
                    val n = p.inputStream.read(buf); if (n < 0) break
                    val w = ByteArrayOutputStream()
                    for (i in 0 until n) { w.write(buf[i].toInt()); if (buf[i] == 0xFF.toByte()) w.write(255) }
                    o.write(w.toByteArray()); o.flush()
                }
                p.waitFor(10, TimeUnit.SECONDS)
                o.write("\r\nTransfer complete.\r\n".toByteArray()); o.flush()
                Thread.sleep(3000)
            }
        }

        val finished = CountDownLatch(1)
        var last: Progress? = null
        val s = Session(Entry(name = "test", host = "127.0.0.1", port = server.localPort), null)
        s.downloadSink = { DirSink(dst) }
        s.addTransferListener { t -> last = t.progress; if (t.progress.finished && s.transfer == null) finished.countDown() }
        s.connect()
        assertTrue("transfer finished", finished.await(20, TimeUnit.SECONDS))
        assertEquals(last?.message, Progress.Status.DONE, last?.status)
        assertArrayEquals(data, File(dst, "FILES.ZIP").readBytes())

        val deadline = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < deadline && !synchronized(s.screen) { s.screen.text() }.contains("Transfer complete.")) Thread.sleep(50)
        val text = synchronized(s.screen) { s.screen.text() }
        assertTrue(text, text.contains("Ready to send FILES.ZIP"))
        assertTrue(text, text.contains("Transfer complete."))
        assertTrue("no Zmodem garbage on screen:\n$text", !text.contains("B0100") && !text.contains("OO") && !text.contains("*"))
        s.disconnect()
        server.close()
    }

    private val lrz: String? = (listOfNotNull(System.getenv("LRZ"), "/tmp/lrzsz/src/lrz") +
        (System.getenv("PATH") ?: "").split(File.pathSeparator).flatMap { listOf("$it/lrz", "$it/rz") })
        .firstOrNull { File(it).canExecute() }

    @Test fun zmodemUploadOpensPickerAndSends() {
        assumeTrue(lrz != null)
        val src = Files.createTempDirectory("up-src").toFile()
        val dst = Files.createTempDirectory("up-dst").toFile()
        val data = Random(7).nextBytes(180_000).also { for (i in 0 until 2000 step 3) it[i] = 0xFF.toByte() }
        File(src, "MYFILE.ZIP").writeBytes(data)

        val server = ServerSocket(0)
        thread(isDaemon = true) {
            server.accept().use { c ->
                val o = c.getOutputStream()
                o.write(b(255, 251, 0, 255, 253, 0, 255, 251, 3))
                o.write("Begin your Zmodem upload now\r\n".toByteArray()); o.flush()
                Thread.sleep(300)
                val p = ProcessBuilder(lrz, "-q", "-u", "-y").directory(dst).start()
                thread(isDaemon = true) { telnetDecode(c.getInputStream(), p.outputStream) }
                val buf = ByteArray(8192)
                while (true) {
                    val n = p.inputStream.read(buf); if (n < 0) break
                    val w = ByteArrayOutputStream()
                    for (i in 0 until n) { w.write(buf[i].toInt()); if (buf[i] == 0xFF.toByte()) w.write(255) }
                    o.write(w.toByteArray()); o.flush()
                }
                p.waitFor(10, TimeUnit.SECONDS)
                o.write("\r\nUpload complete.\r\n".toByteArray()); o.flush()
                Thread.sleep(3000)
            }
        }

        val asked = CountDownLatch(1)
        val finished = CountDownLatch(1)
        var last: Progress? = null
        val s = Session(Entry(name = "test", host = "127.0.0.1", port = server.localPort), null)
        s.downloadSink = { DirSink(dst) }
        s.onUploadRequest = { asked.countDown() }
        s.addTransferListener { t -> last = t.progress; if (t.progress.finished && s.transfer == null) finished.countDown() }
        s.connect()
        assertTrue("the app asked for files", asked.await(10, TimeUnit.SECONDS))
        Thread.sleep(1500)   // the user taking a moment in the picker
        val f = File(src, "MYFILE.ZIP")
        assertTrue(s.startUpload(Session.Protocol.ZMODEM, listOf(UploadFile(f.name, f.length()) { f.inputStream() })))
        assertTrue("upload finished", finished.await(20, TimeUnit.SECONDS))
        assertEquals(last?.message, Progress.Status.DONE, last?.status)
        Thread.sleep(500)
        assertArrayEquals(data, File(dst, "MYFILE.ZIP").readBytes())

        val deadline = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < deadline && !synchronized(s.screen) { s.screen.text() }.contains("Upload complete.")) Thread.sleep(50)
        val text = synchronized(s.screen) { s.screen.text() }
        assertTrue(text, text.contains("Begin your Zmodem upload now"))
        assertTrue(text, text.contains("Upload complete."))
        assertTrue("no Zmodem garbage on screen:\n$text", !text.contains("B01") && !text.contains("*"))
        s.disconnect()
        server.close()
    }
}

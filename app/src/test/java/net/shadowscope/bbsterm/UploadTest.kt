package net.shadowscope.bbsterm

import net.shadowscope.bbsterm.net.Telnet
import net.shadowscope.bbsterm.transfer.Progress
import net.shadowscope.bbsterm.transfer.Transfer
import net.shadowscope.bbsterm.transfer.UploadFile
import net.shadowscope.bbsterm.transfer.XmodemReceiver
import net.shadowscope.bbsterm.transfer.XmodemSender
import net.shadowscope.bbsterm.transfer.ZmodemReceiver
import net.shadowscope.bbsterm.transfer.ZmodemSender
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * Uploads to lrzsz's `lrz` (the reference receiver) through pipes, plus
 * uploads into our own receivers.  lrz tests are skipped when it isn't
 * installed; set LRZ=/path/to/lrz or put lrz/rz on the PATH.
 */
class UploadTest {

    private val lrz: String? = (listOfNotNull(System.getenv("LRZ"), "/tmp/lrzsz/src/lrz") +
        (System.getenv("PATH") ?: "").split(File.pathSeparator).flatMap { listOf("$it/lrz", "$it/rz") })
        .firstOrNull { File(it).canExecute() }

    private fun tempDir() = Files.createTempDirectory("bbsup").toFile()

    private fun file(dir: File, name: String, size: Int, seed: Int): UploadFile {
        val b = Random(seed).nextBytes(size)
        for (i in 0 until minOf(size, 4096) step 7) b[i] = listOf(0xFF, 0x18, 0x0D, 0x00, 0x11, 0x13, 0x40)[i % 7].toByte()
        val f = File(dir, name); f.writeBytes(b)
        return UploadFile(name, size.toLong(), f.lastModified()) { f.inputStream() }
    }

    /** Pipe our sender to lrz; optional telnet layer and corruption of bytes going to lrz. */
    private fun run(
        dst: File, lrzArgs: List<String>, make: ((ByteArray) -> Unit) -> Transfer,
        telnet: String = "", corrupt: Set<Long> = emptySet(), cancelAfter: Long = -1,
    ): Pair<Progress, Int> {
        val p = ProcessBuilder(listOf(lrz!!, "-q", "-u", "-y") + lrzArgs).directory(dst)
            .redirectError(File(dst.parentFile, "lrz-${dst.name}.err")).start()
        val toLrz = p.outputStream
        val t = Telnet("ANSI", 80, 25) {}
        if (telnet == "binary") { t.start(); t.receive(byteArrayOf(-1, -5, 0, -1, -3, 0), 6) }
        var sentBytes = 0L
        lateinit var x: Transfer
        val send: (ByteArray) -> Unit = { b ->
            val wire = if (telnet.isEmpty()) b else t.encode(b)
            val plain = if (telnet.isEmpty()) wire else serverDecode(wire, telnet == "binary")
            for (i in plain.indices) if (sentBytes + i in corrupt) plain[i] = (plain[i].toInt() xor 0x5A).toByte()
            sentBytes += plain.size
            if (cancelAfter in 0..sentBytes) x.cancel()
            try { synchronized(toLrz) { toLrz.write(plain); toLrz.flush() } } catch (_: Exception) {}
        }
        x = make(send)
        val reader = thread {
            val buf = ByteArray(4096)
            while (true) {
                val n = try { p.inputStream.read(buf) } catch (_: Exception) { -1 }
                if (n < 0) break
                val data = if (telnet.isEmpty()) buf.copyOf(n) else {
                    val w = serverEncode(buf.copyOf(n), telnet == "binary"); t.receive(w, w.size)
                }
                x.input.feed(data)
            }
            Thread.sleep(300); x.input.close()
        }
        x.run()
        try { toLrz.close() } catch (_: Exception) {}
        val code = if (p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) p.exitValue() else { p.destroyForcibly(); -99 }
        reader.join(5000)
        return x.progress to code
    }

    private fun serverEncode(b: ByteArray, binary: Boolean): ByteArray {
        val o = ByteArrayOutputStream()
        for (x in b) { o.write(x.toInt()); if (x == 0xFF.toByte()) o.write(0xFF) else if (!binary && x == 0x0D.toByte()) o.write(0) }
        return o.toByteArray()
    }

    private fun serverDecode(b: ByteArray, binary: Boolean): ByteArray {
        val o = ByteArrayOutputStream(); var i = 0
        while (i < b.size) {
            val x = b[i].toInt() and 0xFF; o.write(x)
            if (x == 0xFF && i + 1 < b.size && b[i + 1] == 0xFF.toByte()) i++
            else if (x == 0x0D && !binary && i + 1 < b.size && b[i + 1] == 0.toByte()) i++
            i++
        }
        return o.toByteArray()
    }

    private fun check(src: File, files: List<UploadFile>, dst: File, p: Progress, code: Int) {
        assertEquals(p.message, Progress.Status.DONE, p.status)
        assertEquals("lrz exit code", 0, code)
        assertEquals(files.size, p.saved.size)
        for (f in files) assertArrayEquals(f.name, File(src, f.name).readBytes(), File(dst, f.name).readBytes())
    }

    @Test fun zmodemBatchCrc32() {
        assumeTrue(lrz != null)
        val src = tempDir(); val dst = tempDir()
        val files = listOf(file(src, "UP1.ZIP", 300_000, 1), file(src, "small.txt", 500, 2), file(src, "empty.dat", 0, 3), file(src, "exact.bin", 4096, 4))
        val (p, code) = run(dst, emptyList(), { ZmodemSender(it, files) })
        check(src, files, dst, p, code)
    }

    @Test fun zmodemTelnetBinary() {
        assumeTrue(lrz != null)
        val src = tempDir(); val dst = tempDir()
        val files = listOf(file(src, "t.zip", 200_000, 5))
        val (p, code) = run(dst, emptyList(), { ZmodemSender(it, files) }, telnet = "binary")
        check(src, files, dst, p, code)
    }

    @Test fun zmodemEscapedNotBinary() {
        assumeTrue(lrz != null)
        val src = tempDir(); val dst = tempDir()
        val files = listOf(file(src, "e.zip", 100_000, 6))
        val (p, code) = run(dst, listOf("-e"), { ZmodemSender(it, files, escapeAll = true) }, telnet = "ascii")
        check(src, files, dst, p, code)
    }

    @Test fun zmodemReceiverBufferLimit() {
        assumeTrue(lrz != null)
        val src = tempDir(); val dst = tempDir()
        val files = listOf(file(src, "w.zip", 150_000, 7))
        val (p, code) = run(dst, listOf("-w", "4096"), { ZmodemSender(it, files) })
        check(src, files, dst, p, code)
    }

    @Test fun zmodemRecoversFromLineErrors() {
        assumeTrue(lrz != null)
        val src = tempDir(); val dst = tempDir()
        val files = listOf(file(src, "noisy.zip", 400_000, 8))
        val (p, code) = run(dst, emptyList(), { ZmodemSender(it, files) }, corrupt = setOf(3_000L, 70_000L, 300_000L))
        check(src, files, dst, p, code)
        assertTrue("errors seen", p.errors > 0)
    }

    @Test fun zmodemUserCancel() {
        assumeTrue(lrz != null)
        val src = tempDir(); val dst = tempDir()
        val files = listOf(file(src, "big.zip", 3_000_000, 9))
        val (p, code) = run(dst, emptyList(), { ZmodemSender(it, files) }, cancelAfter = 200_000)
        assertEquals(Progress.Status.CANCELLED, p.status)
        assertTrue("receiver stopped", code != 0)
    }

    @Test fun ymodemBatch() {
        assumeTrue(lrz != null)
        val src = tempDir(); val dst = tempDir()
        val files = listOf(file(src, "y1.zip", 70_000, 10), file(src, "y2.txt", 100, 11), file(src, "y3.bin", 2048, 12))
        val (p, code) = run(dst, listOf("--ymodem"), { XmodemSender(it, files, batch = true) }, telnet = "binary")
        check(src, files, dst, p, code)
    }

    @Test fun xmodem() {
        assumeTrue(lrz != null)
        val src = tempDir(); val dst = tempDir()
        val f = file(src, "x.bin", 50_000, 13)
        val (p, code) = run(dst, listOf("--xmodem", "-c", "got.bin"), { XmodemSender(it, listOf(f), batch = false) })
        assertEquals(p.message, Progress.Status.DONE, p.status)
        assertEquals(0, code)
        val got = File(dst, "got.bin").readBytes()
        assertArrayEquals(File(src, "x.bin").readBytes(), got.copyOf(50_000))
    }

    // ---- our sender to our receiver (covers Ymodem-G, which lrz can't receive) ----

    private fun loop(sender: ((ByteArray) -> Unit) -> Transfer, receiver: (net.shadowscope.bbsterm.transfer.DownloadSink, (ByteArray) -> Unit) -> Transfer, dst: File): Pair<Progress, Progress> {
        lateinit var s: Transfer; lateinit var r: Transfer
        val sink = object : net.shadowscope.bbsterm.transfer.DownloadSink {
            override fun create(name: String, size: Long) = object : net.shadowscope.bbsterm.transfer.SinkFile {
                val f = File(dst, name); override val out = f.outputStream()
                override fun commit() = net.shadowscope.bbsterm.transfer.SavedFile(name, f.length(), "", null)
                override fun abort() { f.delete() }
            }
        }
        s = sender { b -> r.input.feed(b.copyOf()) }
        r = receiver(sink) { b -> s.input.feed(b.copyOf()) }
        val th = thread { r.run() }
        s.run(); th.join(20_000)
        return s.progress to r.progress
    }

    @Test fun ymodemGToOurReceiver() {
        val src = tempDir(); val dst = tempDir()
        val files = listOf(file(src, "g1.zip", 120_000, 14), file(src, "g2.zip", 1_000, 15))
        val (sp, rp) = loop({ XmodemSender(it, files, batch = true) }, { k, snd -> XmodemReceiver(k, snd, XmodemReceiver.Mode.YMODEM_G) }, dst)
        assertEquals(sp.message, Progress.Status.DONE, sp.status)
        assertEquals(rp.message, Progress.Status.DONE, rp.status)
        for (f in files) assertArrayEquals(File(src, f.name).readBytes(), File(dst, f.name).readBytes())
    }

    @Test fun zmodemToOurReceiver() {
        val src = tempDir(); val dst = tempDir()
        val files = listOf(file(src, "z1.zip", 250_000, 16), file(src, "z2.txt", 10, 17))
        val (sp, rp) = loop({ ZmodemSender(it, files) }, { k, snd -> ZmodemReceiver(k, snd) }, dst)
        assertEquals(sp.message, Progress.Status.DONE, sp.status)
        assertEquals(rp.message, Progress.Status.DONE, rp.status)
        for (f in files) assertArrayEquals(File(src, f.name).readBytes(), File(dst, f.name).readBytes())
    }
}

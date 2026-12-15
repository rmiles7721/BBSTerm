package net.shadowscope.bbsterm

import net.shadowscope.bbsterm.net.Telnet
import net.shadowscope.bbsterm.transfer.DownloadSink
import net.shadowscope.bbsterm.transfer.Progress
import net.shadowscope.bbsterm.transfer.SavedFile
import net.shadowscope.bbsterm.transfer.SinkFile
import net.shadowscope.bbsterm.transfer.Transfer
import net.shadowscope.bbsterm.transfer.XmodemReceiver
import net.shadowscope.bbsterm.transfer.ZmodemDetector
import net.shadowscope.bbsterm.transfer.ZmodemReceiver
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * Downloads real files sent by lrzsz's `lsz` (the reference Zmodem/Ymodem/Xmodem
 * sender) through pipes.  Skipped when lsz isn't installed; set LSZ=/path/to/lsz
 * or put lsz/sz on the PATH.
 */
class TransferTest {

    private val lsz: String? = (listOfNotNull(System.getenv("LSZ"), "/tmp/lrzsz/src/lsz") +
        (System.getenv("PATH") ?: "").split(File.pathSeparator).flatMap { listOf("$it/lsz", "$it/sz") })
        .firstOrNull { File(it).canExecute() }

    private class DirSink(val dir: File) : DownloadSink {
        override fun create(name: String, size: Long): SinkFile {
            val part = File(dir, "$name.part")
            val out = FileOutputStream(part)
            return object : SinkFile {
                override val out: OutputStream = out
                override fun commit(): SavedFile {
                    val f = File(dir, name); part.renameTo(f)
                    return SavedFile(name, f.length(), dir.path, null)
                }
                override fun abort() { part.delete() }
            }
        }
    }

    private fun tempDir() = Files.createTempDirectory("bbsterm").toFile()

    private fun randomFile(dir: File, name: String, size: Int, seed: Int): File {
        val f = File(dir, name)
        // include every byte value, IAC, ZDLE, CR, NUL, XON etc. on purpose
        val b = Random(seed).nextBytes(size)
        for (i in 0 until minOf(size, 4096) step 7) b[i] = listOf(0xFF, 0x18, 0x0D, 0x00, 0x11, 0x13, 0x0A)[i % 7].toByte()
        f.writeBytes(b)
        return f
    }

    /**
     * Run lsz with [args] against the receiver made by [make].
     * [telnet]: pass both directions through telnet escaping (binary mode, or
     * non-binary with CR NUL).  [corrupt]: change the byte at this stream offset.
     */
    private fun run(
        sendDir: File,
        args: List<String>,
        make: (DownloadSink, (ByteArray) -> Unit) -> Transfer,
        recvDir: File,
        telnet: String = "",
        corrupt: Set<Long> = emptySet(),
        cancelAfter: Long = -1,
    ): Pair<Progress, Int> {
        val p = ProcessBuilder(listOf(lsz!!, "-q") + args).directory(sendDir)
            .redirectError(File(recvDir.parentFile, "lsz-${recvDir.name}.err")).start()
        val toLsz = p.outputStream
        val t = Telnet("ANSI", 80, 25) {}
        if (telnet == "binary") { t.start(); t.receive(byteArrayOf(-1, -5, 0, -1, -3, 0), 6) }

        lateinit var xfer: Transfer
        val send: (ByteArray) -> Unit = { b ->
            // our side encodes for telnet; the "server" decodes before handing it to lsz
            val wire = if (telnet.isEmpty()) b else t.encode(b)
            val plain = if (telnet.isEmpty()) wire else serverDecode(wire, telnet == "binary")
            try { synchronized(toLsz) { toLsz.write(plain); toLsz.flush() } } catch (_: Exception) {}
        }
        xfer = make(DirSink(recvDir), send)
        var offset = 0L
        val reader = thread {
            val buf = ByteArray(4096)
            val ins = p.inputStream
            while (true) {
                val n = try { ins.read(buf) } catch (_: Exception) { -1 }
                if (n < 0) break
                for (i in 0 until n) if (offset + i in corrupt) buf[i] = (buf[i].toInt() xor 0x5A).toByte()
                offset += n
                val data = if (telnet.isEmpty()) buf.copyOf(n) else {
                    val w = serverEncode(buf.copyOf(n), telnet == "binary")
                    t.receive(w, w.size)
                }
                xfer.input.feed(data)
                if (cancelAfter in 0..offset) xfer.cancel()
            }
            Thread.sleep(300)
            xfer.input.close()
        }
        xfer.run()
        val code = if (p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) p.exitValue() else { p.destroyForcibly(); -99 }
        reader.join(5000)
        return xfer.progress to code
    }

    /** What a telnet server does to outgoing data: double IAC; CR -> CR NUL when not binary. */
    private fun serverEncode(b: ByteArray, binary: Boolean): ByteArray {
        val o = ByteArrayOutputStream()
        for (x in b) {
            o.write(x.toInt()); if (x == 0xFF.toByte()) o.write(0xFF)
            else if (!binary && x == 0x0D.toByte()) o.write(0)
        }
        return o.toByteArray()
    }

    private fun serverDecode(b: ByteArray, binary: Boolean): ByteArray {
        val o = ByteArrayOutputStream()
        var i = 0
        while (i < b.size) {
            val x = b[i].toInt() and 0xFF
            o.write(x)
            if (x == 0xFF && i + 1 < b.size && b[i + 1] == 0xFF.toByte()) i++
            else if (x == 0x0D && !binary && i + 1 < b.size && b[i + 1] == 0.toByte()) i++
            i++
        }
        return o.toByteArray()
    }

    private fun check(sent: List<File>, recvDir: File, p: Progress, code: Int) {
        assertEquals(p.message, Progress.Status.DONE, p.status)
        assertEquals("lsz exit code", 0, code)
        assertEquals(sent.size, p.saved.size)
        for (f in sent) assertArrayEquals(f.name, f.readBytes(), File(recvDir, f.name).readBytes())
        assertTrue("no partial files left", recvDir.listFiles()!!.none { it.name.endsWith(".part") })
    }

    private val zmodem = { s: DownloadSink, send: (ByteArray) -> Unit -> ZmodemReceiver(s, send) }

    @Test fun zmodemCrc32Batch() {
        assumeTrue(lsz != null)
        val src = tempDir(); val dst = tempDir()
        val files = listOf(randomFile(src, "one.zip", 300_000, 1), randomFile(src, "two.ans", 777, 2), randomFile(src, "empty.txt", 0, 3))
        val (p, code) = run(src, files.map { it.name }, zmodem, dst)
        check(files, dst, p, code)
    }

    @Test fun zmodemCrc16() {
        assumeTrue(lsz != null)
        val src = tempDir(); val dst = tempDir()
        val files = listOf(randomFile(src, "a.bin", 100_000, 4))
        val (p, code) = run(src, listOf("-o") + files.map { it.name }, zmodem, dst)
        check(files, dst, p, code)
    }

    @Test fun zmodem8k() {
        assumeTrue(lsz != null)
        val src = tempDir(); val dst = tempDir()
        val files = listOf(randomFile(src, "big.zip", 1_500_000, 5))
        val (p, code) = run(src, listOf("--start-8k") + files.map { it.name }, zmodem, dst)
        check(files, dst, p, code)
    }

    @Test fun zmodemThroughTelnetBinary() {
        assumeTrue(lsz != null)
        val src = tempDir(); val dst = tempDir()
        val files = listOf(randomFile(src, "t.zip", 200_000, 6))
        val (p, code) = run(src, files.map { it.name }, zmodem, dst, telnet = "binary")
        check(files, dst, p, code)
    }

    @Test fun zmodemThroughTelnetNotBinaryEscaped() {
        assumeTrue(lsz != null)
        val src = tempDir(); val dst = tempDir()
        val files = listOf(randomFile(src, "n.zip", 120_000, 7))
        val (p, code) = run(src, files.map { it.name },
            { s, send -> ZmodemReceiver(s, send, escape = true) }, dst, telnet = "ascii")
        check(files, dst, p, code)
    }

    @Test fun zmodemRecoversFromLineErrors() {
        assumeTrue(lsz != null)
        val src = tempDir(); val dst = tempDir()
        val files = listOf(randomFile(src, "noisy.zip", 400_000, 8))
        val (p, code) = run(src, files.map { it.name }, zmodem, dst, corrupt = setOf(5_000L, 90_000L, 250_000L))
        check(files, dst, p, code)
        assertTrue("errors were seen", p.errors > 0)
    }

    @Test fun zmodemUserCancel() {
        assumeTrue(lsz != null)
        val src = tempDir(); val dst = tempDir()
        val files = listOf(randomFile(src, "c.zip", 3_000_000, 9))
        val (p, code) = run(src, files.map { it.name }, zmodem, dst, cancelAfter = 200_000)
        assertEquals(Progress.Status.CANCELLED, p.status)
        assertTrue("sender stopped", code != 0)
        assertTrue("partial file removed", dst.listFiles()!!.isEmpty())
    }

    @Test fun ymodemBatch() {
        assumeTrue(lsz != null)
        val src = tempDir(); val dst = tempDir()
        val files = listOf(randomFile(src, "y1.zip", 70_000, 10), randomFile(src, "y2.txt", 1_000, 11))
        val (p, code) = run(src, listOf("--ymodem") + files.map { it.name },
            { s, send -> XmodemReceiver(s, send, XmodemReceiver.Mode.YMODEM) }, dst, telnet = "binary")
        check(files, dst, p, code)
    }

    @Test fun ymodemG() {
        assumeTrue(lsz != null)
        val src = tempDir(); val dst = tempDir()
        val files = listOf(randomFile(src, "g1.zip", 90_000, 12), randomFile(src, "g2.zip", 3_000, 13))
        val (p, code) = run(src, listOf("--ymodem") + files.map { it.name },
            { s, send -> XmodemReceiver(s, send, XmodemReceiver.Mode.YMODEM_G) }, dst)
        check(files, dst, p, code)
    }

    @Test fun xmodemCrcAnd1k() {
        assumeTrue(lsz != null)
        for (k in listOf(false, true)) {
            val src = tempDir(); val dst = tempDir()
            val f = randomFile(src, "x.bin", 50_000, 14)
            val (p, code) = run(src, listOf("--xmodem") + (if (k) listOf("-k") else emptyList()) + f.name,
                { s, send -> XmodemReceiver(s, send, XmodemReceiver.Mode.XMODEM, "saved.bin") }, dst)
            assertEquals(p.message, Progress.Status.DONE, p.status)
            assertEquals(0, code)
            val got = File(dst, "saved.bin").readBytes()
            // Xmodem pads the last block with ^Z
            assertArrayEquals(f.readBytes(), got.copyOf(f.length().toInt()))
            assertTrue(got.drop(f.length().toInt()).all { it == 0x1A.toByte() })
        }
    }

    @Test fun detector() {
        val d = ZmodemDetector()
        assertEquals(-1, d.scan("hello rz\r*".toByteArray()))
        assertEquals(4, d.scan(byteArrayOf(0x18, 'B'.code.toByte(), '0'.code.toByte(), '0'.code.toByte(), '0'.code.toByte())))
        assertEquals(8, d.scan("ab**\u0018B00".toByteArray()))
        assertEquals(ZmodemDetector.Kind.DOWNLOAD, d.kind)
        assertEquals(6, d.scan("**\u0018B01".toByteArray()))    // ZRINIT: the BBS wants to receive
        assertEquals(ZmodemDetector.Kind.UPLOAD, d.kind)
        assertEquals(-1, d.scan("**\u0018B0a**\u0018A".toByteArray()))
    }

    @Test fun cleanNames() {
        assertEquals("file.zip", Transfer.cleanName("C:\\files\\file.zip"))
        assertEquals("passwd", Transfer.cleanName("../../etc/passwd"))
        assertEquals("download.bin", Transfer.cleanName("..."))
        assertEquals("ab.txt", Transfer.cleanName("a\u0001b.txt"))
    }
}

package net.shadowscope.bbsterm

import net.shadowscope.bbsterm.audio.Mixer
import net.shadowscope.bbsterm.audio.Tap
import net.shadowscope.bbsterm.terminal.AnsiParser
import net.shadowscope.bbsterm.terminal.KImage
import net.shadowscope.bbsterm.terminal.KittyGraphics
import net.shadowscope.bbsterm.terminal.Placement
import net.shadowscope.bbsterm.terminal.Screen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import javax.imageio.ImageIO

class KittyTapTest {
    private val replies = ByteArrayOutputStream()
    private val screen = Screen(80, 25)
    private val kitty = KittyGraphics(screen, { replies.write(it) }, { png ->
        ImageIO.read(png.inputStream())?.let { bi ->
            val px = IntArray(bi.width * bi.height); bi.getRGB(0, 0, bi.width, bi.height, px, 0, bi.width)
            KImage(0, bi.width, bi.height, px)
        }
    })
    private val parser = AnsiParser(screen, respond = { replies.write(it) }, onApc = { b, n ->
        if (n > 0 && b[0] == 'G'.code.toByte()) kitty.handle(b, n)
    })

    private fun feed(s: String) = parser.feed(s)
    private fun feed(b: ByteArray) = parser.feed(b)
    private fun got(): String { val s = replies.toString(Charsets.ISO_8859_1.name()); replies.reset(); return s }
    private fun g(keys: String, data: ByteArray? = null) =
        "\u001b_G$keys" + (if (data != null) ";" + Base64.getEncoder().encodeToString(data) else "") + "\u001b\\"

    private fun png(w: Int, h: Int): ByteArray {
        val bi = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until h) for (x in 0 until w) bi.setRGB(x, y, if (x == 0) 0xFFFF0000.toInt() else 0xFF0000FF.toInt())
        return ByteArrayOutputStream().also { ImageIO.write(bi, "png", it) }.toByteArray()
    }
    private fun rgba(w: Int, h: Int, argb: Int): ByteArray {
        val b = ByteArray(w * h * 4)
        for (i in 0 until w * h) {
            b[i * 4] = (argb shr 16).toByte(); b[i * 4 + 1] = (argb shr 8).toByte()
            b[i * 4 + 2] = argb.toByte(); b[i * 4 + 3] = (argb ushr 24).toByte()
        }
        return b
    }

    @Test fun probeIsAnsweredBeforeDeviceAttributes() {
        feed("\u001b_Gi=31,s=1,v=1,a=q,t=d,f=24;AAAA\u001b\\\u001b[c")
        val r = got()
        assertTrue(r, r.startsWith("\u001b_Gi=31;OK\u001b\\\u001b["))
        assertTrue(screen.kitty.images.isEmpty())               // a query stores nothing
    }

    @Test fun cellAndScreenSizeReports() {
        feed("\u001b[16t"); assertEquals("\u001b[6;16;8t", got())
        feed("\u001b[14t"); assertEquals("\u001b[4;400;640t", got())
        feed("\u001b[18t"); assertEquals("\u001b[8;25;80t", got())
        screen.resize(80, 50)
        feed("\u001b[16t"); assertEquals("\u001b[6;8;8t", got())
    }

    @Test fun chunkedPngShownAtCursorAndCursorMoves() {
        val b64 = Base64.getEncoder().encodeToString(png(20, 20))
        feed("\u001b[3;5H")
        feed("\u001b_Ga=T,f=100,i=5,q=2,m=1;${b64.substring(0, 16)}\u001b\\")
        assertTrue(screen.kitty.placements.isEmpty())           // not complete yet
        feed("\u001b_Gm=0;${b64.substring(16)}\u001b\\")
        val p = screen.kitty.placements.single()
        assertEquals(5L, p.image.id); assertEquals(4, p.col); assertEquals(2, p.row)
        assertEquals(3, p.cols); assertEquals(2, p.rows)        // 20x20 px in 8x16 cells
        assertEquals(Placement.Fit.NATURAL, p.fit)
        assertEquals(7, screen.cursorX); assertEquals(3, screen.cursorY)
        assertEquals("", got())                                  // q=2
    }

    @Test fun placeScaledWithoutMovingCursorAndErrors() {
        feed(g("a=t,f=32,s=4,v=4,i=7,q=2", rgba(4, 4, 0xFF00FF00.toInt())))
        feed("\u001b[10;40H" + g("a=p,i=7,c=4,r=2,C=1,q=2"))
        val p = screen.kitty.placements.single()
        assertEquals(Placement.Fit.BOX, p.fit); assertEquals(4, p.cols); assertEquals(2, p.rows)
        assertEquals(39, screen.cursorX); assertEquals(9, screen.cursorY)
        feed(g("a=p,i=99")); assertEquals("\u001b_Gi=99;ENOENT:no such image\u001b\\", got())
        feed(g("a=a,i=7,s=1")); assertEquals("\u001b_Gi=7;ENOTSUP:animation is not supported\u001b\\", got())
        feed(g("a=f,i=7,s=1,v=1,f=24", byteArrayOf(0, 0, 0))); assertTrue(got().contains("ENOTSUP"))  // new frame
    }

    @Test fun editFrameOneInPlace() {
        feed(g("a=t,f=32,s=4,v=4,i=7,q=2", rgba(4, 4, 0xFF00FF00.toInt())))
        val img = screen.kitty.images[7L]!!
        feed(g("a=f,i=7,r=1,x=1,y=1,s=2,v=2,f=24,X=1", byteArrayOf(-1, 0, 0, -1, 0, 0, -1, 0, 0, -1, 0, 0)))
        assertEquals("\u001b_Gi=7;OK\u001b\\", got())
        assertEquals(0xFFFF0000.toInt(), img.pixels[1 * 4 + 1]); assertEquals(0xFF00FF00.toInt(), img.pixels[0])
        assertEquals(1, img.version)
        feed(g("a=c,i=7,r=1,c=1,x=1,y=1,w=1,h=1,X=0,Y=0,C=1")); assertEquals("\u001b_Gi=7;OK\u001b\\", got())
        assertEquals(0xFFFF0000.toInt(), img.pixels[0])
    }

    @Test fun picturesScrollWithTextAndClearScreenKeepsData() {
        feed(g("a=t,f=32,s=8,v=16,i=1,q=2", rgba(8, 16, -1)))
        feed("\u001b[23;1H" + g("a=p,i=1,C=1,q=2") + "\u001b[25;1H\r\n\r\n")
        assertEquals(20, screen.kitty.placements.single().row)
        feed("\r\n".repeat(25))
        assertTrue(screen.kitty.placements.isEmpty())           // scrolled off the top
        feed("\u001b[5;5H" + g("a=p,i=1,p=9,C=1,q=2") + "\u001b[5;30H" + g("a=p,i=1,p=10,C=1,q=2"))
        assertEquals(2, screen.kitty.placements.size)
        feed(g("a=d,d=i,i=1,p=9,q=2"))
        assertEquals(10L, screen.kitty.placements.single().placementId)
        feed("\u001b[2J")
        assertTrue(screen.kitty.placements.isEmpty()); assertNotNull(screen.kitty.images[1L])
        feed(g("a=p,i=1,C=1,q=2") + g("a=d,d=I,i=1,q=2"))
        assertTrue(screen.kitty.placements.isEmpty()); assertNull(screen.kitty.images[1L])
    }

    @Test fun zlibRawAndAutoIdReply() {
        val raw = rgba(2, 2, 0xFF123456.toInt())
        val z = java.util.zip.Deflater().run { setInput(raw); finish(); val o = ByteArray(256); val n = deflate(o); o.copyOf(n) }
        feed(g("a=t,f=32,s=2,v=2,o=z,I=3", z))
        val r = got()
        assertTrue(r, r.matches(Regex("\u001b_Gi=\\d+,I=3;OK\u001b\\\\")))
        assertEquals(0xFF123456.toInt(), screen.kitty.images.values.single().pixels[3])
    }

    // ---- TAP ------------------------------------------------------------

    private fun tap(soundOn: Boolean = true, mixer: Mixer = Mixer()): Pair<Tap, Mixer> =
        Tap({ replies.write(it) }, { soundOn }, opus = false, decodeOpus = { null }, mixer = { mixer }, later = { it() }) to mixer

    private fun a(t: Tap, s: String) { val b = s.toByteArray(Charsets.ISO_8859_1); t.handle(b, b.size) }
    private fun pcm(frames: Int, ch: Int = 1): ByteArray {
        val bb = ByteBuffer.allocate(frames * ch * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames * ch) bb.putShort((8000 * Math.sin(i * 0.05)).toInt().toShort())
        return bb.array()
    }
    private fun upload(t: Tap, id: Int, data: ByteArray, bus: Int = 0) {
        var off = 0
        while (off < data.size) {
            val end = minOf(off + 3072, data.size); val more = if (end < data.size) 1 else 0
            val head = if (off == 0) "a=t,t=d,i=$id,s=raw/s16le,r=48000,c=1,P=0,b=$bus,m=$more,q=2" else "a=t,i=$id,m=$more,q=2"
            a(t, "A$head;" + Base64.getEncoder().encodeToString(data.copyOfRange(off, end)))
            off = end
        }
    }

    @Test fun tapQuery() {
        a(tap().first, "Aa=q")
        val r = got()
        assertTrue(r, r.startsWith("\u001b_Aa=q;OK;V=1,") && r.contains("s=raw/s16le,") && r.contains("x=rg-mix-1"))
        a(tap(soundOn = false).first, "Aa=q")
        assertFalse(got().contains(";OK"))
    }

    @Test fun tapPlayLoopStopPauseAndBuses() {
        val (t, m) = tap()
        upload(t, 3, pcm(4800))                                   // 0.1 s at 48 kHz, 3 chunks
        upload(t, 4, pcm(4800), bus = 1)
        a(t, "Aa=p,i=3,p=1,k=0,v=50,L=2,q=2")
        assertEquals(3L, m.tapPlaying(Mixer.TAP_EFFECTS))
        a(t, "Aa=p,i=4,p=1,k=0,L=4294967295,q=2")
        assertEquals(4L, m.tapPlaying(Mixer.TAP_MUSIC)); assertEquals(3L, m.tapPlaying(Mixer.TAP_EFFECTS))
        val out = ShortArray(2048 * 2); m.mix(out, 2048)
        assertTrue(out.any { it.toInt() != 0 })
        // L=2: three plays of 4410 frames, then silence on the effects bus
        repeat(10) { m.mix(out, 2048) }
        assertEquals(-1L, m.tapPlaying(Mixer.TAP_EFFECTS))
        assertEquals(4L, m.tapPlaying(Mixer.TAP_MUSIC))          // music loops forever
        a(t, "Aa=p,i=4,p=2,q=2")                                 // pause
        assertEquals(-1L, m.tapPlaying(Mixer.TAP_MUSIC))
        a(t, "Aa=p,i=4,p=1,k=1,q=2")                             // resume
        assertEquals(4L, m.tapPlaying(Mixer.TAP_MUSIC))
        a(t, "Aa=p,i=4,p=3,F=100,q=2")                           // stop with a fade
        assertEquals(-1L, m.tapPlaying(Mixer.TAP_MUSIC)); assertTrue(m.chans[Mixer.TAP_MUSIC].busy)
        a(t, "Aa=d,i=4,q=2"); a(t, "Aa=p,i=4,p=1,q=2")           // deleted: nothing plays
        assertEquals(-1L, m.tapPlaying(Mixer.TAP_MUSIC))
        // starting a cue replaces the one on its bus
        upload(t, 5, pcm(48000))
        a(t, "Aa=p,i=3,p=1,q=2"); a(t, "Aa=p,i=5,p=1,q=2")
        assertEquals(5L, m.tapPlaying(Mixer.TAP_EFFECTS))
        assertEquals("", got())
    }

    @Test fun pcmConversion() {
        val pcm = Tap.pcmToMixer(pcm(48000, 2), 48000, 2)!!
        assertEquals(44100 * 2, pcm.size)
        assertNull(Tap.pcmToMixer(ByteArray(10), 48000, 3))
    }
}

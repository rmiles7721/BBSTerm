package net.shadowscope.bbsterm

import net.shadowscope.bbsterm.audio.AnsiMusic
import net.shadowscope.bbsterm.audio.AudioDecoder
import net.shadowscope.bbsterm.audio.Mixer
import net.shadowscope.bbsterm.audio.Pcm
import net.shadowscope.bbsterm.audio.SyncTermApc
import net.shadowscope.bbsterm.audio.TermCache
import net.shadowscope.bbsterm.terminal.AnsiParser
import net.shadowscope.bbsterm.terminal.Screen
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Base64

class SoundTest {
    private fun wav(rate: Int, bits: Int, ch: Int, samples: IntArray): ByteArray {
        val bytesPer = bits / 8
        val data = ByteBuffer.allocate(samples.size * bytesPer).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) if (bits == 8) data.put((s + 128).toByte()) else data.putShort(s.toShort())
        val b = ByteBuffer.allocate(44 + data.capacity()).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + data.capacity()).put("WAVEfmt ".toByteArray())
        b.putInt(16).putShort(1).putShort(ch.toShort()).putInt(rate).putInt(rate * ch * bytesPer)
        b.putShort((ch * bytesPer).toShort()).putShort(bits.toShort())
        b.put("data".toByteArray()).putInt(data.capacity()).put(data.array())
        return b.array()
    }

    private fun session(soundOn: Boolean = true): Triple<AnsiParser, ByteArrayOutputStream, TermCache> {
        val dir = Files.createTempDirectory("cache").toFile()
        val cache = TermCache(dir)
        val out = ByteArrayOutputStream()
        val apc = SyncTermApc(cache, { synchronized(out) { out.write(it) } }, { soundOn }, dir)
        val p = AnsiParser(Screen(80, 25), respond = { synchronized(out) { out.write(it) } },
            onApc = { b, n -> apc.handle(b, n) }, onMusic = { apc.music(it) })
        return Triple(p, out, cache)
    }

    @Test fun answersAsCTerm() {
        val (p, out, _) = session()
        p.feed("\u001b[c")
        assertEquals("\u001b[=67;84;101;114;109;1;316c", out.toString("ISO-8859-1"))
    }

    @Test fun answersTheDoorsSoundQuestionsInOrder() {
        val (p, out, _) = session()
        // exactly what the DOSBox / Quake / Wolfenstein doors send
        p.feed("\u001b_SyncTERM:Q;JXL\u001b\\\u001b_SyncTERM:Q;libsndfile\u001b\\" +
               "\u001b_SyncTERM:Q;libsndfileFormat;32;96\u001b\\\u001b_SyncTERM:Q;libsndfileFormat;1;5\u001b\\" +
               "\u001b[<0c\u001b[?2;1S\u001b[5n")
        assertEquals("\u001b[=1;0-n\u001b[=7;100;1n\u001b[=7;101;32;96;1n\u001b[=7;101;1;5;1n" +
            "\u001b[<0;2;4c\u001b[?2;0;640;400S\u001b[0n",        // pictures: yes, up to 640 x 400
            out.toString("ISO-8859-1"))
    }

    @Test fun soundOffSaysNoSound() {
        val (p, out, _) = session(soundOn = false)
        p.feed("\u001b_SyncTERM:Q;libsndfile\u001b\\")
        assertEquals("\u001b[=7;100;0n", out.toString("ISO-8859-1"))
    }

    @Test fun cacheStoreAndList() {
        val (p, out, cache) = session()
        val data = wav(11025, 8, 1, IntArray(100) { (it % 20) - 10 })
        val b64 = Base64.getEncoder().encodeToString(data)
        // the way play_wav.mpy sends it: in pieces, all inside one APC
        p.feed("\u001b_SyncTERM:C;S;snd_journey.wav;")
        for (i in b64.indices step 7) p.feed(b64.substring(i, minOf(b64.length, i + 7)))
        p.feed("\u001b\\")
        p.feed("\u001b_SyncTERM:C;S;dosdoor/s1.wav;$b64\u001b\\")
        assertArrayEquals(data, cache.read("snd_journey.wav"))
        assertArrayEquals(data, cache.read("dosdoor/s1.wav"))
        p.feed("\u001b_SyncTERM:C;L;*.wav\u001b\\")
        val md5 = TermCache.md5(cache.file("snd_journey.wav")!!)
        assertEquals("\u001b_SyncTERM:C;L\nsnd_journey.wav\t$md5\n\u001b\\", out.toString("ISO-8859-1"))
        out.reset()
        p.feed("\u001b_SyncTERM:C;L;dosdoor/*\u001b\\")
        assertTrue(out.toString("ISO-8859-1").contains("dosdoor/s1.wav\t"))
    }

    @Test fun cacheRefusesPathsOutside() {
        val cache = TermCache(Files.createTempDirectory("c").toFile())
        assertNull(cache.file("../evil"))
        assertNull(cache.file("/etc/passwd"))
        assertNull(cache.file("a/../../b"))
        assertNotNull(cache.file("ok/fine.wav"))
    }

    @Test fun bigApcSurvives() {
        val (p, _, cache) = session()
        val big = ByteArray(3_000_000) { (it * 7).toByte() }
        p.feed("\u001b_SyncTERM:C;S;big.bin;" + Base64.getEncoder().encodeToString(big) + "\u001b\\")
        assertArrayEquals(big, cache.read("big.bin"))
    }

    @Test fun wavDecodes8And16Bit() {
        val w8 = AudioDecoder.decodeWav(wav(11025, 8, 1, IntArray(1102) { if (it % 2 == 0) 100 else -100 }))!!
        assertEquals(4408 * 2, w8.size)                    // 1102 samples at 11025 Hz = 4408 frames at 44.1 kHz, stereo
        val w16 = AudioDecoder.decodeWav(wav(44100, 16, 2, IntArray(200) { 1000 }))!!
        assertEquals(200, w16.size)
        assertEquals(1000, w16[10].toInt())
    }

    @Test fun ansiMusicLength() {
        // T120 L4: a quarter note is 0.5 s; four of them = 2 s
        val pcm = AnsiMusic.render("T120L4CDEF")
        assertEquals(Pcm.RATE * 2.0, pcm.size / 2.0, 50.0)
        // dotted half = 1.5 s, pause of an eighth = 0.25 s
        assertEquals(Pcm.RATE * 1.75, AnsiMusic.render("C2.P8").size / 2.0, 50.0)
        assertTrue(AnsiMusic.render("MFT200O3C8D8E8").any { it.toInt() != 0 })
    }

    @Test fun parserSendsMusicForPipeAndN() {
        val got = ArrayList<String>()
        val p = AnsiParser(Screen(80, 25), onMusic = { got += it })
        p.feed("\u001b[|T120CDE\u000eHello\u001b[NMFL8G\u000e")
        assertEquals(listOf("T120CDE", "MFL8G"), got)
    }

    @Test fun mixerPlaysQueuedSlotsInOrderAndEmptiesSlot() {
        val stopped = ArrayList<Int>()
        val m = Mixer { stopped += it }
        val a = ShortArray(200) { 1000 }                   // 100 frames
        val b = ShortArray(200) { 2000 }
        m.load(5, a); m.load(6, b)
        m.armUpdate(2)
        m.queue(2, 5, 0, 0, false, false, 1f, 1f)
        m.queue(2, 6, 0, 0, false, false, 1f, 1f)
        assertNull(m.slots[5])
        val out = ShortArray(500)
        m.mix(out, 250)
        val base = Pcm.db(-12.0)                           // channels 2-15 start at -12 dB
        assertEquals((1000 * base).toInt().toDouble(), out[0].toDouble(), 2.0)
        assertEquals((2000 * base).toInt().toDouble(), out[220].toDouble(), 2.0)
        assertEquals(0, out[450].toInt())
        assertEquals(listOf(2), stopped)
        assertTrue(!m.active())
    }

    @Test fun mixerVolumeAndFlush() {
        val m = Mixer()
        m.volume(3, 1f, 1f, 0)                             // V=100 → 0 dB
        m.load(0, ShortArray(20000) { 1000 })
        m.queue(3, 0, 0, 0, false, true, 1f, 1f)           // looping
        val out = ShortArray(200)
        m.mix(out, 100)
        assertEquals(1000, out[0].toInt())
        m.flush(3, 0)
        m.mix(out, 100)
        assertEquals(0, out[0].toInt())
        assertTrue(!m.active())
    }

    @Test fun gainAndDurationGrammar() {
        assertEquals(1f, Pcm.gain("100")!!, 0.001f)
        assertEquals(0.5f, Pcm.gain("50")!!, 0.001f)
        assertEquals(Pcm.db(-6.5), Pcm.gain("-6.5dB")!!, 0.001f)
        assertEquals(22050, Pcm.durationFrames("500"))
        assertEquals(22050, Pcm.durationFrames("500ms"))
        assertEquals(1234, Pcm.durationFrames("1234f"))
        assertEquals(0, Pcm.durationFrames("junk"))
    }
}

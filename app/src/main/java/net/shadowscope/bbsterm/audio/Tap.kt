package net.shadowscope.bbsterm.audio

import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * TAP, the terminal audio protocol (complete-clip profile "tap-clips-1"),
 * with the rg-mix-1 extension, as bbs-common's tap package sends it:
 *
 *   APC A a=q ST                                    query; answered at once
 *   APC A a=t,t=d,i=n,s=fmt,r=rate,c=ch[,b=bus],m=0|1;<base64> ST   upload
 *   APC A a=t,i=n,m=0|1;<base64> ST                 further chunks
 *   APC A a=p,i=n,p=1|2|3[,k=0|1][,v=1-100][,L=loops][,F=ms] ST
 *                                                   play / pause / stop
 *   APC A a=d,i=n ST                                delete
 *
 * Formats raw/s16le (interleaved 16-bit PCM) and ogg/opus.  Two buses, b=0
 * effects and b=1 music (mixer channels 16 and 17), one sound at a time on
 * each.  Uploads are collected on the parser thread; decoding and playing
 * run in order on the sound worker ([later]), like the SyncTERM commands.
 */
class Tap(
    private val respond: (ByteArray) -> Unit,
    private val soundOn: () -> Boolean,
    /** Whether ogg/opus can be decoded here (Android 10 and later). */
    private val opus: Boolean,
    private val decodeOpus: (ByteArray) -> ShortArray?,
    private val mixer: () -> Mixer?,
    private val later: (() -> Unit) -> Unit,
) {
    private class Upload(val fmt: String, val rate: Int, val channels: Int, val bus: Int) {
        val data = ByteArrayOutputStream()
    }
    private class Clip(val bus: Int, val pcm: ShortArray) { var lastUsed = 0L; var pausedAt = -1 }

    private val uploads = HashMap<Long, Upload>()
    // touched only on the worker thread
    private val clips = HashMap<Long, Clip>()
    private var clipBytes = 0L
    private var clock = 0L

    /** One APC string (buffer, length) whose first byte is 'A' (and not "A;"). */
    fun handle(b: ByteArray, len: Int) {
        val s = String(b, 1, len - 1, Charsets.ISO_8859_1)
        val semi = s.indexOf(';')
        val k = parseKeys(if (semi < 0) s else s.substring(0, semi))
        val payload = if (semi < 0) "" else s.substring(semi + 1)
        val id = k["i"]?.toLongOrNull() ?: 0L
        when (k["a"]) {
            "q" -> respond(queryReply().toByteArray(Charsets.ISO_8859_1))
            "t" -> upload(k, id, payload)
            "p" -> play(k, id)
            "d" -> { uploads.remove(id); later { delete(id) } }
        }
    }

    fun queryReply(): String =
        if (!soundOn()) "\u001b_Aa=q;EOFF:sound is turned off\u001b\\"
        else "\u001b_Aa=q;OK;V=1,r=48000|44100,c=1|2,s=raw/s16le${if (opus) "|ogg/opus" else ""},x=rg-mix-1\u001b\\"

    private fun upload(k: Map<String, String>, id: Long, payload: String) {
        var u = uploads[id]
        if (u == null || k["t"] != null || k["s"] != null) {          // first chunk
            val fmt = k["s"] ?: RAW
            val bus = if (k["b"] == "1") 1 else 0
            u = Upload(fmt, k["r"]?.toIntOrNull() ?: 48000, k["c"]?.toIntOrNull() ?: 1, bus)
            uploads[id] = u
        }
        try { u.data.write(Base64.getMimeDecoder().decode(payload)) } catch (_: IllegalArgumentException) { uploads.remove(id); return }
        val limit = if (u.bus == 1) MAX_MUSIC_BYTES else MAX_CLIP_BYTES
        if (u.data.size() > limit) { uploads.remove(id); return }
        if (k["m"] == "1") return
        uploads.remove(id)
        if (!soundOn()) return
        val done = u
        later { decode(id, done) }
    }

    private fun decode(id: Long, u: Upload) {
        val bytes = u.data.toByteArray()
        val pcm = when (u.fmt) {
            RAW -> pcmToMixer(bytes, u.rate, u.channels)
            OPUS -> if (opus) decodeOpus(bytes) else null
            else -> null
        } ?: return
        delete(id)
        makeRoom(pcm.size * 2L)
        clips[id] = Clip(u.bus, pcm).also { it.lastUsed = ++clock }
        clipBytes += pcm.size * 2L
    }

    private fun makeRoom(extra: Long) {
        if (clipBytes + extra <= MAX_DECODED) return
        val m = mixer()
        val playing = setOf(m?.tapPlaying(Mixer.TAP_EFFECTS), m?.tapPlaying(Mixer.TAP_MUSIC))
        for ((cid, c) in clips.entries.sortedBy { it.value.lastUsed }) {
            if (clipBytes + extra <= MAX_DECODED) break
            if (cid in playing) continue
            clips.remove(cid); clipBytes -= c.pcm.size * 2L
        }
    }

    private fun delete(id: Long) {
        val c = clips.remove(id) ?: return
        clipBytes -= c.pcm.size * 2L
        mixer()?.tapStop(channel(c.bus), id, 0)
    }

    private fun play(k: Map<String, String>, id: Long) {
        if (!soundOn()) return
        val p = k["p"]?.toIntOrNull() ?: 1
        val fade = framesOfMs(k["F"]?.toLongOrNull() ?: 0)
        val vol = (k["v"]?.toIntOrNull() ?: 100).let { if (it in 1..100) it else 100 }
        val loops = when (val l = k["L"]) { null -> 0L; "4294967295" -> -1L; else -> l.toLongOrNull()?.coerceAtLeast(0) ?: 0L }
        val resume = k["k"] == "1"
        later {
            val c = clips[id] ?: return@later
            val m = mixer() ?: return@later
            val ch = channel(c.bus)
            when (p) {
                3 -> { m.tapStop(ch, id, fade); c.pausedAt = -1 }
                2 -> { val at = m.tapStop(ch, id, fade); if (at >= 0) c.pausedAt = at }
                else -> {
                    val from = if (resume && c.pausedAt >= 0) c.pausedAt else 0
                    c.pausedAt = -1; c.lastUsed = ++clock
                    m.tapStart(ch, id, c.pcm, from, loops, vol / 100f, fade)
                }
            }
        }
    }

    /** Called on the worker when the session ends. */
    fun clear() { clips.clear(); clipBytes = 0 }

    companion object {
        const val RAW = "raw/s16le"
        const val OPUS = "ogg/opus"
        const val MAX_CLIP_BYTES = 256 * 1024
        const val MAX_MUSIC_BYTES = 1 shl 20
        /** Decoded sound kept (44.1 kHz stereo shorts): about two 3-minute tracks plus effects. */
        const val MAX_DECODED = 96L shl 20
        const val MAX_FADE_MS = 10_000L

        fun channel(bus: Int) = if (bus == 1) Mixer.TAP_MUSIC else Mixer.TAP_EFFECTS

        fun framesOfMs(ms: Long) = (ms.coerceIn(0, MAX_FADE_MS) * Pcm.RATE / 1000).toInt()

        fun parseKeys(s: String): Map<String, String> {
            val m = HashMap<String, String>()
            for (kv in s.split(',')) { val i = kv.indexOf('='); if (i > 0) m[kv.substring(0, i)] = kv.substring(i + 1) }
            return m
        }

        /** Interleaved signed 16-bit little-endian PCM to the mixer's 44.1 kHz stereo. */
        fun pcmToMixer(b: ByteArray, rate: Int, channels: Int): ShortArray? {
            if (channels !in 1..2 || rate !in 8000..192000) return null
            val frames = b.size / (2 * channels)
            if (frames <= 0) return null
            val f = FloatArray(frames * channels)
            for (i in f.indices) {
                val v = (b[i * 2].toInt() and 0xFF) or (b[i * 2 + 1].toInt() shl 8)
                f[i] = v.toShort() / 32768f
            }
            return Pcm.toStereo44k(f, frames, channels, rate)
        }
    }
}

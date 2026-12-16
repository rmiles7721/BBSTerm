package net.shadowscope.bbsterm.audio

import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.Executors

/**
 * SyncTERM's APC commands for sound and the file cache (see the CTerm manual):
 *
 *   APC SyncTERM:C;S;<name>;<base64> ST      store a file in this BBS's cache
 *   APC SyncTERM:C;L;<glob> ST               list cached files (reply: APC with name TAB md5 lines)
 *   APC SyncTERM:A;Load;S=n;<name> ST        decode a cached file into slot n
 *   APC SyncTERM:A;LoadBlob;S=n;<base64> ST  same, file in the command
 *   APC SyncTERM:A;Synth;S=n;W=SIN;F=440;T=500 ST
 *   APC SyncTERM:A;Copy;S=n;D=m ST
 *   APC SyncTERM:A;Queue;C=ch;S=n[;I=..][;O=..][;X][;L][;V=..|VL=..;VR=..] ST
 *   APC SyncTERM:A;Flush;C=ch[;O=..] ST
 *   APC SyncTERM:A;Volume;C=ch;V=..|VL=..;VR=..[;T=..] ST
 *   APC SyncTERM:A;Update;C=ch ST            reply ESC[=7;ch;0n when it stops
 *   APC SyncTERM:Q;libsndfile ST             reply ESC[=7;100;1n
 *   APC SyncTERM:Q;libsndfileFormat;maj;sub  reply ESC[=7;101;maj;sub;0|1n
 *   APC SyncTERM:Q;midi / module / JXL       answered "no"
 *
 * Queries are answered at once, in order (doors rely on that).  Sound commands
 * run on one worker thread in the order they came, so decoding a file never
 * holds up the screen.  When sound is off, the cache still works and the
 * queries say there's no sound, so doors don't bother sending it.
 */
class SyncTermApc(
    private val cache: TermCache?,
    private val respond: (ByteArray) -> Unit,
    private val soundOn: () -> Boolean,
    private val tmpDir: File?,
    /** Android can decode Ogg Opus (Android 10 and later): offered to TAP. */
    opusSupported: Boolean = false,
) {
    /** TAP sound (APC "A a=..." strings); shares this sound engine and worker. */
    private val tap = Tap(
        respond = respond,
        soundOn = soundOn,
        opus = opusSupported && tmpDir != null,
        decodeOpus = { AudioDecoder.decode(it, tmpDir) },
        mixer = { eng()?.mixer },
        later = { later(it) },
    )

    /** One TAP string (first byte 'A'). */
    fun tap(b: ByteArray, len: Int) = tap.handle(b, len)

    private var engine: SoundEngine? = null
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "bbs-sound").apply { isDaemon = true } }
    @Volatile private var closed = false

    private fun eng(): SoundEngine? {
        if (!soundOn() || closed) return null
        return engine ?: SoundEngine { ch -> respond("\u001b[=7;$ch;0n".toByteArray()) }.also { engine = it }
    }

    private fun later(job: () -> Unit) {
        if (closed) return
        try { worker.execute { try { job() } catch (_: Throwable) {} } } catch (_: Exception) {}
    }

    /** ANSI music from the parser. */
    fun music(s: String) {
        if (!soundOn()) return
        later { val pcm = AnsiMusic.render(s); eng()?.mixer?.queueData(0, pcm) }
    }

    fun close() {
        closed = true
        later { tap.clear(); engine?.release(); engine = null }
        worker.shutdown()
    }

    /** One APC string (without ESC _ and ST). */
    fun handle(b: ByteArray, len: Int) {
        if (len < 11 || !startsWith(b, 0, "SyncTERM:")) return
        val kind = b[9].toInt().toChar()
        if (b[10] != ';'.code.toByte()) return
        when (kind) {
            'C' -> cacheCmd(b, 11, len)
            'A' -> audioCmd(b, 11, len)
            'Q' -> query(String(b, 11, len - 11, Charsets.ISO_8859_1).trim())
        }
    }

    // ---- queries ---------------------------------------------------------------

    private fun query(q: String) {
        val f = q.split(';').map { it.trim() }
        val on = soundOn()
        when (f[0].lowercase()) {
            "libsndfile" -> reply("\u001b[=7;100;${if (on) 1 else 0}n")
            "libsndfileformat" -> {
                val maj = num(f.getOrNull(1)); val sub = num(f.getOrNull(2))
                val ok = on && maj != null && sub != null && formatSupported(maj, sub)
                reply("\u001b[=7;101;${f.getOrNull(1) ?: 0};${f.getOrNull(2) ?: 0};${if (ok) 1 else 0}n")
            }
            "midi" -> reply("\u001b[=7;102;0n")
            "module" -> reply("\u001b[=7;103;0n")
            "jxl" -> reply("\u001b[=1;0-n")
        }
    }

    private fun num(s: String?): Int? = s?.trim()?.let {
        if (it.startsWith("0x", true)) it.drop(2).toIntOrNull(16) else it.toIntOrNull()
    }

    private fun reply(s: String) = respond(s.toByteArray(Charsets.ISO_8859_1))

    // ---- cache -------------------------------------------------------------------

    private fun cacheCmd(b: ByteArray, start: Int, end: Int) {
        val c = cache ?: return
        val semi = indexOf(b, start, end, ';')
        val verb = String(b, start, (if (semi < 0) end else semi) - start, Charsets.ISO_8859_1)
        when (verb) {
            "S" -> {
                if (semi < 0) return
                val semi2 = indexOf(b, semi + 1, end, ';')
                if (semi2 < 0) return
                val name = String(b, semi + 1, semi2 - semi - 1, Charsets.ISO_8859_1)
                val data = b64(b, semi2 + 1, end) ?: return
                c.store(name, data)
            }
            "L" -> {
                val glob = if (semi < 0) "*" else String(b, semi + 1, end - semi - 1, Charsets.ISO_8859_1).ifBlank { "*" }
                val sb = StringBuilder("\u001b_SyncTERM:C;L\n")
                for ((n, md5) in c.list(glob)) sb.append(n).append('\t').append(md5).append('\n')
                sb.append("\u001b\\")
                reply(sb.toString())
            }
        }
    }

    // ---- audio -------------------------------------------------------------------

    private fun audioCmd(b: ByteArray, start: Int, end: Int) {
        val semi = indexOf(b, start, end, ';')
        val verb = String(b, start, (if (semi < 0) end else semi) - start, Charsets.ISO_8859_1)
        if (verb.equals("LoadBlob", true)) {
            // LoadBlob;S=n;<base64>: the data can be large, so it isn't split into fields
            if (semi < 0) return
            val semi2 = indexOf(b, semi + 1, end, ';')
            if (semi2 < 0) return
            val slot = String(b, semi + 1, semi2 - semi - 1, Charsets.ISO_8859_1).substringAfter("S=", "").toIntOrNull() ?: return
            if (!soundOn()) return
            val data = b64(b, semi2 + 1, end) ?: return
            later { eng()?.mixer?.load(slot, AudioDecoder.decode(data, tmpDir)) }
            return
        }
        val rest = if (semi < 0) "" else String(b, semi + 1, end - semi - 1, Charsets.ISO_8859_1)
        val kv = HashMap<String, String>()
        val bare = ArrayList<String>()
        for (f in rest.split(';')) {
            val eq = f.indexOf('=')
            if (eq > 0) kv[f.substring(0, eq).trim().uppercase()] = f.substring(eq + 1).trim()
            else if (f.isNotEmpty()) bare += f
        }
        if (!soundOn()) return
        val ch = kv["C"]?.toIntOrNull()
        val slot = kv["S"]?.toIntOrNull()
        when (verb.lowercase()) {
            "load" -> {
                val name = bare.lastOrNull() ?: return
                val s = slot ?: return
                val c = cache ?: return
                later {
                    val f = c.file(name)
                    val pcm = if (f != null && f.isFile) { f.setLastModified(System.currentTimeMillis()); AudioDecoder.decodeFile(f) } else null
                    if (pcm != null) eng()?.mixer?.load(s, pcm)
                }
            }
            "synth" -> {
                val s = slot ?: return
                val freq = kv["F"]?.toDoubleOrNull() ?: 0.0
                val frames = Pcm.durationFrames(kv["T"], freq, allowPeriods = true)
                val shape = kv["W"] ?: "SIN"
                later { eng()?.mixer?.load(s, AnsiMusic.synth(shape, freq, frames)) }
            }
            "copy" -> {
                val s = slot ?: return
                val d = kv["D"]?.toIntOrNull() ?: return
                later { eng()?.mixer?.copy(s, d) }
            }
            "queue" -> {
                val c = ch ?: return
                val s = slot ?: return
                val v = Pcm.gain(kv["V"])
                val gl = Pcm.gain(kv["VL"]) ?: v ?: 1f
                val gr = Pcm.gain(kv["VR"]) ?: v ?: 1f
                val fi = Pcm.durationFrames(kv["I"])
                val fo = Pcm.durationFrames(kv["O"])
                val cross = bare.any { it.equals("X", true) } || kv.containsKey("X")
                val loop = bare.any { it.equals("L", true) } || kv.containsKey("L")
                later { eng()?.mixer?.queue(c, s, fi, fo, cross, loop, gl, gr) }
            }
            "flush" -> {
                val c = ch ?: return
                val fo = Pcm.durationFrames(kv["O"])
                later { engine?.mixer?.flush(c, fo) }
            }
            "volume" -> {
                val c = ch ?: return
                val v = Pcm.gain(kv["V"])
                val l = Pcm.gain(kv["VL"]) ?: v
                val r = Pcm.gain(kv["VR"]) ?: v
                if (l == null && r == null) return
                val t = Pcm.durationFrames(kv["T"])
                later { eng()?.mixer?.volume(c, l, r, t) }
            }
            "update" -> {
                val c = ch ?: return
                later { eng()?.mixer?.armUpdate(c) }
            }
            // Wait (hold the screen until a channel is done), QueueMIDI, QueueModule: not supported
        }
    }

    // ---- helpers -----------------------------------------------------------------

    private fun b64(b: ByteArray, start: Int, end: Int): ByteArray? = try {
        val bb = Base64.getMimeDecoder().decode(ByteBuffer.wrap(b, start, end - start))
        ByteArray(bb.remaining()).also { bb.get(it) }
    } catch (_: Exception) { null }

    private fun startsWith(b: ByteArray, off: Int, s: String): Boolean {
        for (i in s.indices) if (b[off + i] != s[i].code.toByte()) return false
        return true
    }

    private fun indexOf(b: ByteArray, from: Int, to: Int, c: Char): Int {
        for (i in from until to) if (b[i] == c.code.toByte()) return i
        return -1
    }

    companion object {
        /**
         * libsndfile major/subtype codes this terminal can decode:
         * WAV (1) PCM 8/16/24/32 and float; Ogg (32) Vorbis (96) and Opus (100);
         * FLAC (23) PCM; MPEG (35) layer III (130); AIFF (2) is not handled.
         */
        fun formatSupported(major: Int, sub: Int): Boolean = when (major) {
            1 -> sub in 1..7                    // WAV: S8, 16, 24, 32, U8, FLOAT, DOUBLE
            32 -> sub == 96 || (sub == 100 && android.os.Build.VERSION.SDK_INT >= 29)
            23 -> sub in 1..3                   // FLAC
            35 -> sub == 130                    // MP3
            else -> false
        }
    }
}

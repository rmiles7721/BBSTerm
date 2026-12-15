package net.shadowscope.bbsterm.audio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Sound files to mixer PCM.  WAV is read here directly (8/16/24/32-bit and
 * float, any rate); everything else (Ogg Vorbis/Opus, MP3, FLAC, AAC…) goes
 * through Android's own decoders.
 */
object AudioDecoder {

    fun decode(bytes: ByteArray, tmpDir: File? = null): ShortArray? {
        if (bytes.size < 12) return null
        if (isWav(bytes)) return decodeWav(bytes)
        // Android's extractor wants a file (or a media data source); a temp file is simplest
        val dir = tmpDir ?: return null
        dir.mkdirs()
        val f = File.createTempFile("snd", ".bin", dir)
        return try {
            f.writeBytes(bytes)
            decodeFile(f)
        } finally { f.delete() }
    }

    fun decodeFile(f: File): ShortArray? {
        val head = ByteArray(12)
        f.inputStream().use { if (it.read(head) < 12) return null }
        if (isWav(head)) return decodeWav(f.readBytes())
        return decodeWithMediaCodec(f)
    }

    private fun isWav(b: ByteArray) =
        b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
        b[8] == 'W'.code.toByte() && b[9] == 'A'.code.toByte() && b[10] == 'V'.code.toByte() && b[11] == 'E'.code.toByte()

    /** RIFF WAVE: PCM (format 1), IEEE float (3) or WAVE_FORMAT_EXTENSIBLE holding either. */
    fun decodeWav(b: ByteArray): ShortArray? {
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var fmt = 0; var ch = 0; var rate = 0; var bits = 0
        var dataOff = -1; var dataLen = 0
        while (pos + 8 <= b.size) {
            val id = String(b, pos, 4, Charsets.ISO_8859_1)
            var len = bb.getInt(pos + 4)
            val body = pos + 8
            if (len < 0 || body + len > b.size) len = b.size - body      // truncated file: use what's there
            when (id) {
                "fmt " -> if (len >= 16) {
                    fmt = bb.getShort(body).toInt() and 0xFFFF
                    ch = bb.getShort(body + 2).toInt() and 0xFFFF
                    rate = bb.getInt(body + 4)
                    bits = bb.getShort(body + 14).toInt() and 0xFFFF
                    if (fmt == 0xFFFE && len >= 26) fmt = bb.getShort(body + 24).toInt() and 0xFFFF
                }
                "data" -> { dataOff = body; dataLen = len }
            }
            if (dataOff >= 0 && fmt != 0) break
            pos = body + len + (len and 1)
        }
        if (dataOff < 0 || ch <= 0 || rate <= 0) return null
        val bytesPer = bits / 8
        if (bytesPer <= 0) return null
        val frames = dataLen / (bytesPer * ch)
        val f = FloatArray(frames * ch)
        var p = dataOff
        for (i in 0 until frames * ch) {
            f[i] = when {
                fmt == 3 && bits == 32 -> bb.getFloat(p)
                fmt == 3 && bits == 64 -> bb.getDouble(p).toFloat()
                bits == 8 -> ((b[p].toInt() and 0xFF) - 128) / 128f
                bits == 16 -> bb.getShort(p) / 32768f
                bits == 24 -> (((b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8) or (b[p + 2].toInt() shl 16))) / 8388608f
                bits == 32 -> bb.getInt(p) / 2147483648f
                else -> return null
            }
            p += bytesPer
        }
        return Pcm.toStereo44k(f, frames, ch, rate)
    }

    private fun decodeWithMediaCodec(file: File): ShortArray? {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(file.absolutePath)
            var track = -1
            for (i in 0 until ex.trackCount) {
                val m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("audio/")) { track = i; break }
            }
            if (track < 0) return null
            ex.selectTrack(track)
            val inFmt = ex.getTrackFormat(track)
            var rate = inFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var ch = inFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var floatOut = false
            val c = MediaCodec.createDecoderByType(inFmt.getString(MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(inFmt, null, null, 0)
            c.start()
            val info = MediaCodec.BufferInfo()
            val samples = FloatList()
            var inDone = false
            var outDone = false
            var idle = 0
            while (!outDone && idle < 500) {
                if (!inDone) {
                    val ii = c.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val buf = c.getInputBuffer(ii)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) {
                            c.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            c.queueInputBuffer(ii, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val oi = c.dequeueOutputBuffer(info, 10_000)
                when {
                    oi >= 0 -> {
                        idle = 0
                        val out = c.getOutputBuffer(oi)!!.order(ByteOrder.nativeOrder())
                        out.position(info.offset); out.limit(info.offset + info.size)
                        if (floatOut) { val fb = out.asFloatBuffer(); while (fb.hasRemaining()) samples.add(fb.get()) }
                        else { val sb = out.asShortBuffer(); while (sb.hasRemaining()) samples.add(sb.get() / 32768f) }
                        c.releaseOutputBuffer(oi, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                    }
                    oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = c.outputFormat
                        rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        floatOut = of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    }
                    else -> idle++
                }
            }
            if (ch <= 0) return null
            return Pcm.toStereo44k(samples.array, samples.size / ch, ch, rate)
        } catch (_: Exception) {
            return null
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            ex.release()
        }
    }

    private class FloatList {
        var array = FloatArray(65536); var size = 0
        fun add(v: Float) {
            if (size == array.size) array = array.copyOf(array.size * 2)
            array[size++] = v
        }
    }
}

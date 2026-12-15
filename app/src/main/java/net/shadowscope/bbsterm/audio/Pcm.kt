package net.shadowscope.bbsterm.audio

/**
 * Sound as the mixer keeps it: 16-bit stereo at [RATE] Hz, interleaved L R L R.
 * Everything that is loaded (WAV, Ogg, MP3, FLAC, synthesized tones, ANSI music)
 * is converted to this once, so the mixer only ever adds samples.
 */
object Pcm {
    const val RATE = 44100

    /**
     * Interleaved [channels]-channel float samples (-1..1) at [rate] Hz to
     * 44.1 kHz stereo shorts.  Mono is copied to both sides; more than two
     * channels keep the first two.  Resampling is linear: fine for BBS sounds.
     */
    fun toStereo44k(src: FloatArray, frames: Int, channels: Int, rate: Int): ShortArray {
        if (frames <= 0 || channels <= 0 || rate <= 0) return ShortArray(0)
        val outFrames = if (rate == RATE) frames else ((frames.toLong() * RATE) / rate).toInt().coerceAtLeast(1)
        val out = ShortArray(outFrames * 2)
        val step = rate.toDouble() / RATE
        for (i in 0 until outFrames) {
            val pos = i * step
            val i0 = pos.toInt().coerceAtMost(frames - 1)
            val i1 = (i0 + 1).coerceAtMost(frames - 1)
            val f = (pos - i0).toFloat()
            val l0 = src[i0 * channels]; val l1 = src[i1 * channels]
            val r0 = if (channels > 1) src[i0 * channels + 1] else l0
            val r1 = if (channels > 1) src[i1 * channels + 1] else l1
            out[i * 2] = clip(l0 + (l1 - l0) * f)
            out[i * 2 + 1] = clip(r0 + (r1 - r0) * f)
        }
        return out
    }

    fun clip(v: Float): Short {
        val s = Math.round(v * 32768f)
        return (if (s > 32767) 32767 else if (s < -32768) -32768 else s).toShort()
    }

    /** "500", "500ms", "2205f", "3p" (periods of [freq], Synth only) → frames at 44.1 kHz.  Bad input = 0. */
    fun durationFrames(v: String?, freq: Double = 0.0, allowPeriods: Boolean = false): Int {
        if (v.isNullOrBlank()) return 0
        val t = v.trim().lowercase()
        return try {
            when {
                t.endsWith("ms") -> (t.dropLast(2).toDouble() * RATE / 1000).toInt()
                t.endsWith("f") -> t.dropLast(1).toDouble().toInt()
                t.endsWith("p") -> if (allowPeriods && freq > 0) (t.dropLast(1).toDouble() * RATE / freq).toInt() else 0
                else -> (t.toDouble() * RATE / 1000).toInt()
            }.coerceIn(0, RATE * 600)
        } catch (_: NumberFormatException) { 0 }
    }

    /** "75" (percent, 100 = 0 dB, 0 = -60 dB) or "-6.5dB" → linear gain.  Null when unparsable. */
    fun gain(v: String?): Float? {
        if (v.isNullOrBlank()) return null
        val t = v.trim()
        return try {
            if (t.endsWith("db", ignoreCase = true)) {
                val db = t.dropLast(2).trim().toDouble().coerceIn(-60.0, 24.0)
                Math.pow(10.0, db / 20).toFloat()
            } else {
                val pct = t.toDouble().coerceIn(0.0, 100.0)
                if (pct <= 0.0) 0.001f else (pct / 100).toFloat().coerceAtLeast(0.001f)
            }
        } catch (_: NumberFormatException) { null }
    }

    fun db(dB: Double): Float = Math.pow(10.0, dB / 20).toFloat()
}

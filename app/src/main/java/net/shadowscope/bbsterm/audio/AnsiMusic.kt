package net.shadowscope.bbsterm.audio

import kotlin.math.PI
import kotlin.math.sin

/**
 * ANSI music (the BASIC "PLAY" language BBSes send after ESC[| or ESC[N) to PCM.
 *
 *   T n   tempo, quarter notes a minute (32-255, default 120)
 *   O n   octave 0-6 (default 4), < and > step down/up
 *   L n   default note length 1-64 (4 = quarter)
 *   A-G   notes; + or # sharp, - flat; a number after = its length; . = dotted
 *   N n   note by number (0 = rest, 1-84)
 *   P n   pause (also written as ~ by some senders)
 *   MN ML MS   normal (7/8), legato (full), staccato (3/4) articulation
 *   MF MB      foreground / background (both just play here)
 *
 * Octaves follow SyncTERM: O0 C is 65.4 Hz.  The tone is a square wave, like
 * the PC speaker the music was written for, at a moderate level.
 */
object AnsiMusic {
    private const val LEVEL = 0.18f
    private val SEMI = intArrayOf(9, 11, 0, 2, 4, 5, 7)   // A B C D E F G from C

    fun render(s: String): ShortArray {
        val out = ShortList()
        var tempo = 120
        var octave = 4
        var length = 4
        var artic = 7.0 / 8
        val t = s.uppercase()
        var i = 0
        fun num(): Int? {
            val st = i
            while (i < t.length && t[i].isDigit()) i++
            return if (i > st) t.substring(st, i).toIntOrNull() else null
        }
        fun dots(): Double {
            var m = 1.0; var add = 0.5
            while (i < t.length && t[i] == '.') { m += add; add /= 2; i++ }
            return m
        }
        fun noteSeconds(len: Int, dot: Double) = 240.0 / tempo / len.coerceIn(1, 64) * dot
        while (i < t.length) {
            val c = t[i++]
            when (c) {
                'T' -> num()?.let { tempo = it.coerceIn(32, 255) }
                'O' -> num()?.let { octave = it.coerceIn(0, 6) }
                'L' -> num()?.let { length = it.coerceIn(1, 64) }
                '<' -> if (octave > 0) octave--
                '>' -> if (octave < 6) octave++
                'M' -> if (i < t.length) {
                    when (t[i]) { 'N' -> artic = 7.0 / 8; 'L' -> artic = 1.0; 'S' -> artic = 3.0 / 4 }
                    i++
                }
                'P', '~' -> {
                    val n = num() ?: length
                    val d = dots()
                    silence(out, noteSeconds(n, d))
                }
                'N' -> {
                    val n = num() ?: 0
                    val d = dots()
                    val secs = noteSeconds(length, d)
                    if (n <= 0 || n > 84) silence(out, secs) else tone(out, freq(n - 1), secs, artic)
                }
                in 'A'..'G' -> {
                    var semi = SEMI[c - 'A']
                    while (i < t.length && (t[i] == '+' || t[i] == '#' || t[i] == '-')) {
                        semi += if (t[i] == '-') -1 else 1; i++
                    }
                    val n = num() ?: length
                    val d = dots()
                    tone(out, freq(octave * 12 + semi), noteSeconds(n, d), artic)
                }
                else -> {}
            }
        }
        return out.toArray()
    }

    /** Note number 0 = O0 C. */
    fun freq(note: Int) = 65.40639 * Math.pow(2.0, note / 12.0)

    private fun silence(out: ShortList, secs: Double) {
        repeat((secs * Pcm.RATE).toInt().coerceAtMost(Pcm.RATE * 10)) { out.add(0); out.add(0) }
    }

    private fun tone(out: ShortList, f: Double, secs: Double, artic: Double) {
        val total = (secs * Pcm.RATE).toInt().coerceAtMost(Pcm.RATE * 10)
        val on = (total * artic).toInt()
        val period = Pcm.RATE / f
        val ramp = 64                                   // a few ms of ramp: no clicks
        for (k in 0 until total) {
            var v = 0f
            if (k < on) {
                v = if ((k % period) < period / 2) LEVEL else -LEVEL
                val env = minOf(1f, k / ramp.toFloat(), (on - k) / ramp.toFloat())
                v *= env
            }
            val s = Pcm.clip(v)
            out.add(s); out.add(s)
        }
    }

    /** Synth command: a tone of [frames] frames. */
    fun synth(shape: String, f: Double, frames: Int): ShortArray {
        val out = ShortArray(frames.coerceAtLeast(0) * 2)
        if (f <= 0 || shape.equals("SILENCE", true)) return out
        val w = 2 * PI * f / Pcm.RATE
        val ramp = 64
        for (k in 0 until frames) {
            val ph = (k * f / Pcm.RATE) % 1.0
            val base = when (shape.uppercase()) {
                "SAW" -> 2 * ph - 1
                "SQ" -> if (ph < 0.5) 1.0 else -1.0
                "SINE_HARM" -> 0.7 * sin(w * k) + 0.2 * sin(2 * w * k) + 0.1 * sin(3 * w * k)
                "SINE_SAW" -> 0.6 * sin(w * k) + 0.4 * (2 * ph - 1)
                "SINE_SAW_CHORD" -> 0.4 * sin(w * k) + 0.3 * sin(w * k * 1.25) + 0.3 * (2 * ((k * f * 1.5 / Pcm.RATE) % 1.0) - 1)
                "SINE_SAW_HARM" -> 0.5 * sin(w * k) + 0.2 * sin(2 * w * k) + 0.3 * (2 * ph - 1)
                else -> sin(w * k)
            }
            val env = minOf(1f, k / ramp.toFloat(), (frames - k) / ramp.toFloat())
            val s = Pcm.clip((base * 0.5 * env).toFloat())
            out[k * 2] = s; out[k * 2 + 1] = s
        }
        return out
    }

    private class ShortList {
        var a = ShortArray(44100); var n = 0
        fun add(v: Short) { if (n == a.size) a = a.copyOf(a.size * 2); a[n++] = v }
        fun toArray() = a.copyOf(n)
    }
}

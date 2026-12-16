package net.shadowscope.bbsterm.audio

/**
 * SyncTERM's audio model: 256 patch slots and 16 channels.  A slot holds one
 * decoded sound; Queue moves it onto a channel's FIFO, and each channel plays
 * its FIFO in order while all channels are mixed together.
 *
 *  - channel 0: music (ANSI music lands here)
 *  - channel 1: foreground effects (not used by APC Queue)
 *  - channels 2-15: for the BBS, starting at -12 dB
 *  - channels 16-17: TAP (terminal audio protocol) effects and music buses,
 *    one sound at a time each; not reachable from SyncTERM commands
 *
 * No Android here, so the mixing can be tested on a PC.  [mix] is called by
 * the output thread; everything else by the command thread; [lock] keeps them apart.
 */
class Mixer(private val onStopped: (Int) -> Unit = {}) {
    companion object {
        const val TAP_EFFECTS = 16
        const val TAP_MUSIC = 17
    }

    val lock = Object()
    val slots = arrayOfNulls<ShortArray>(256)

    class Voice(
        val data: ShortArray,
        val fadeIn: Int, val fadeOut: Int,
        var loop: Boolean,
        val gainL: Float, val gainR: Float,
    ) {
        var pos = 0                       // frame
        var decayTotal = 0; var decayLeft = 0   // overlay fade-out (Flush O=, crossfade)
        val frames get() = data.size / 2
        /** Extra times to play after this one (TAP L=); [loop] = forever. */
        var loopsLeft = 0L
        /** TAP cue id (-1: not a TAP sound). */
        var tag = -1L

        /** At the end of the data: start again (true) or finish (false). */
        fun rewind(): Boolean {
            if (frames <= 0) return false
            if (loop) { pos = 0; return true }
            if (loopsLeft > 0) { loopsLeft--; pos = 0; return true }
            return false
        }
    }

    class Chan(base: Float) {
        val queue = ArrayDeque<Voice>()
        val decaying = ArrayList<Voice>()
        var volL = base; var volR = base
        var fromL = base; var fromR = base; var toL = base; var toR = base
        var rampTotal = 0; var rampLeft = 0
        var running = false
        var updateArmed = false
        val busy get() = queue.isNotEmpty() || decaying.isNotEmpty()
    }

    val chans = Array(18) { Chan(if (it in 2..15) Pcm.db(-12.0) else 1f) }

    /** True while anything is playing. */
    fun active(): Boolean = synchronized(lock) { chans.any { it.busy } }

    fun load(slot: Int, pcm: ShortArray?) { if (slot in 0..255) synchronized(lock) { slots[slot] = pcm } }

    fun copy(src: Int, dst: Int) {
        if (src !in 0..255 || dst !in 0..255) return
        synchronized(lock) { slots[dst] = slots[src]?.copyOf() }
    }

    /** Queue slot [slot] on channel [ch]; the slot becomes empty. */
    fun queue(ch: Int, slot: Int, fadeIn: Int, fadeOut: Int, cross: Boolean, loop: Boolean,
              gainL: Float, gainR: Float, allowLowChannels: Boolean = false) {
        if (slot !in 0..255 || ch !in 0..15) return
        if (!allowLowChannels && ch < 2) return
        synchronized(lock) {
            val data = slots[slot] ?: return
            slots[slot] = null
            queueData(ch, data, fadeIn, fadeOut, cross, loop, gainL, gainR)
        }
    }

    /** Queue PCM directly (ANSI music). */
    fun queueData(ch: Int, data: ShortArray, fadeIn: Int = 0, fadeOut: Int = 0, cross: Boolean = false,
                  loop: Boolean = false, gainL: Float = 1f, gainR: Float = 1f) {
        if (data.isEmpty()) return
        synchronized(lock) {
            val c = chans[ch]
            val head = c.queue.firstOrNull()
            if (head != null && head.loop) head.loop = false          // a new Queue ends a loop
            if (cross && head != null) {
                c.queue.removeFirst()
                val d = fadeIn.coerceAtLeast(1)
                head.decayTotal = d; head.decayLeft = d
                c.decaying += head
                c.queue.addFirst(Voice(data, fadeIn, fadeOut, loop, gainL, gainR))
            } else c.queue.addLast(Voice(data, fadeIn, fadeOut, loop, gainL, gainR))
            c.running = true
            lock.notifyAll()
        }
    }

    fun flush(ch: Int, fadeOut: Int) {
        if (ch !in 0..15) return
        synchronized(lock) {
            val c = chans[ch]
            val head = c.queue.firstOrNull()
            c.queue.clear()
            if (fadeOut > 0 && head != null) {
                head.decayTotal = fadeOut; head.decayLeft = fadeOut; head.loop = false
                c.decaying += head
            }
        }
    }

    fun flushAll() = synchronized(lock) { for (c in chans) { c.queue.clear(); c.decaying.clear() } }

    fun volume(ch: Int, l: Float?, r: Float?, rampFrames: Int) {
        if (ch !in 0..15) return
        synchronized(lock) {
            val c = chans[ch]
            c.fromL = c.volL; c.fromR = c.volR
            c.toL = l ?: c.toL; c.toR = r ?: c.toR
            if (rampFrames <= 0) { c.volL = c.toL; c.volR = c.toR; c.rampLeft = 0 }
            else { c.rampTotal = rampFrames; c.rampLeft = rampFrames }
        }
    }

    // ---- TAP buses (channels 16 and 17) -------------------------------------

    /**
     * Starts TAP cue [tag] on bus channel [ch] from frame [startFrame], replacing
     * what the bus is playing (faded out over [fadeFrames], which also fades the
     * new one in).  [loops] extra plays, or -1 for forever.
     */
    fun tapStart(ch: Int, tag: Long, data: ShortArray, startFrame: Int, loops: Long, gain: Float, fadeFrames: Int) {
        if (ch !in TAP_EFFECTS..TAP_MUSIC || data.isEmpty()) return
        synchronized(lock) {
            val c = chans[ch]
            stopLocked(c, -1, fadeFrames)
            val v = Voice(data, if (startFrame == 0) fadeFrames else 0, 0, loops < 0, gain, gain)
            v.loopsLeft = loops.coerceAtLeast(0); v.tag = tag
            v.pos = startFrame.coerceIn(0, (v.frames - 1).coerceAtLeast(0))
            c.queue.addLast(v)
            c.running = true
            lock.notifyAll()
        }
    }

    /** Stops TAP cue [tag] (-1: whatever plays) on [ch]; returns the frame it was at, or -1. */
    fun tapStop(ch: Int, tag: Long, fadeFrames: Int): Int {
        if (ch !in TAP_EFFECTS..TAP_MUSIC) return -1
        synchronized(lock) { return stopLocked(chans[ch], tag, fadeFrames) }
    }

    /** The TAP cue playing on [ch], or -1. */
    fun tapPlaying(ch: Int): Long = synchronized(lock) { chans.getOrNull(ch)?.queue?.firstOrNull()?.tag ?: -1L }

    private fun stopLocked(c: Chan, tag: Long, fadeFrames: Int): Int {
        val head = c.queue.firstOrNull() ?: return -1
        if (tag >= 0 && head.tag != tag) return -1
        c.queue.clear()
        if (fadeFrames > 0) {
            head.decayTotal = fadeFrames; head.decayLeft = fadeFrames; head.loop = false; head.loopsLeft = 0
            c.decaying += head
        }
        return head.pos
    }

    fun armUpdate(ch: Int) { if (ch in 0..15) synchronized(lock) { chans[ch].updateArmed = true } }

    /** Mixes [frames] frames into [out] (stereo shorts). */
    fun mix(out: ShortArray, frames: Int) {
        val acc = FloatArray(frames * 2)
        val stopped = ArrayList<Int>()
        synchronized(lock) {
            for ((ci, c) in chans.withIndex()) {
                if (!c.busy && c.rampLeft == 0) continue
                for (k in 0 until frames) {
                    // channel volume ramp (dB-linear)
                    if (c.rampLeft > 0) {
                        val t = 1f - (c.rampLeft - 1).toFloat() / c.rampTotal
                        c.volL = dbLerp(c.fromL, c.toL, t); c.volR = dbLerp(c.fromR, c.toR, t)
                        c.rampLeft--
                    }
                    var l = 0f; var r = 0f
                    // head of the FIFO
                    while (true) {
                        val v = c.queue.firstOrNull() ?: break
                        if (v.pos >= v.frames) {
                            if (!v.rewind()) { c.queue.removeFirst(); continue }
                        }
                        val g = env(v)
                        l += v.data[v.pos * 2] * g * v.gainL
                        r += v.data[v.pos * 2 + 1] * g * v.gainR
                        v.pos++
                        break
                    }
                    // voices fading out underneath
                    if (c.decaying.isNotEmpty()) {
                        val it = c.decaying.iterator()
                        while (it.hasNext()) {
                            val v = it.next()
                            if (v.decayLeft <= 0) { it.remove(); continue }
                            if (v.pos >= v.frames) { if (!v.rewind()) { it.remove(); continue } }
                            val g = env(v) * v.decayLeft.toFloat() / v.decayTotal
                            l += v.data[v.pos * 2] * g * v.gainL
                            r += v.data[v.pos * 2 + 1] * g * v.gainR
                            v.pos++; v.decayLeft--
                        }
                    }
                    acc[k * 2] += l * c.volL
                    acc[k * 2 + 1] += r * c.volR
                }
                if (c.running && !c.busy) {
                    c.running = false
                    if (c.updateArmed) { c.updateArmed = false; stopped += ci }
                }
            }
        }
        for (i in 0 until frames * 2) {
            val s = acc[i].toInt()
            out[i] = (if (s > 32767) 32767 else if (s < -32768) -32768 else s).toShort()
        }
        for (ci in stopped) onStopped(ci)
    }

    private fun env(v: Voice): Float {
        var g = 1f
        if (v.fadeIn > 0 && v.pos < v.fadeIn) g = v.pos.toFloat() / v.fadeIn
        if (!v.loop && v.fadeOut > 0) {
            val left = v.frames - v.pos
            if (left < v.fadeOut) g = minOf(g, left.toFloat() / v.fadeOut)
        }
        return g
    }

    private fun dbLerp(a: Float, b: Float, t: Float): Float {
        val da = 20 * Math.log10(a.coerceAtLeast(0.001f).toDouble())
        val db = 20 * Math.log10(b.coerceAtLeast(0.001f).toDouble())
        return Math.pow(10.0, (da + (db - da) * t) / 20).toFloat()
    }
}

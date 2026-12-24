package net.shadowscope.bbsterm.terminal

/**
 * Sixel graphics (DEC, as SyncTERM and libsixel use it): decodes one picture
 * into an array of pixels.  The colour registers stay between pictures, as on
 * the real terminals, so a door may define them once.
 *
 *   ESC P  P1 ; P2 ; P3  q  <data>  ESC \
 *   "Pan;Pad;Ph;Pv   pixel shape and picture size
 *   #n               use colour n          #n;2;r;g;b   define it (percent)
 *   #n;1;h;l;s       define it (HLS)       !n<c>        repeat c n times
 *   $                back to the left      -            next band of six lines
 */
class Sixel {
    /** [pixels] is width * height, 0 = not painted (what was there shows through). */
    class Image(val width: Int, val height: Int, val pixels: IntArray)

    private val palette = IntArray(1024) { VT340[it % 16] }

    private var w = 0           // allocated
    private var h = 0
    private var px = IntArray(0)
    private var usedW = 0
    private var usedH = 0

    /** Decode a DCS string (without ESC P and ESC \), or null when it isn't a sixel picture. */
    fun decode(b: ByteArray, len: Int, maxW: Int, maxH: Int, background: Int): Image? {
        var i = 0
        val head = IntArray(3) { -1 }
        var n = 0
        while (i < len && b[i] != 'q'.code.toByte()) {
            val c = b[i].toInt()
            when {
                c in 48..57 -> if (n < 3) head[n] = (head[n].coerceAtLeast(0) * 10 + c - 48).coerceAtMost(9999)
                c == ';'.code -> n++
                else -> return null
            }
            i++
        }
        if (i >= len) return null
        i++
        var pan = when (head[0]) { 2 -> 5; 3, 4 -> 3; 7, 8, 9 -> 1; else -> 2 }   // height of a sixel dot
        var pad = 1
        w = 0; h = 0; px = IntArray(0); usedW = 0; usedH = 0
        var x = 0
        var y = 0
        var color = palette[0]
        var fill = 0
        val args = IntArray(5)

        /** Reads "a;b;c" at i; returns how many there were. */
        fun numbers(): Int {
            var k = 0
            args.fill(0)
            var any = false
            while (i < len) {
                val c = b[i].toInt()
                if (c in 48..57) { if (k < 5) args[k] = (args[k] * 10 + c - 48).coerceAtMost(99999); any = true }
                else if (c == ';'.code) k++
                else break
                i++
            }
            return if (any || k > 0) minOf(k + 1, 5) else 0
        }

        fun paint(bits: Int, count: Int) {
            val x2 = minOf(x.toLong() + count.toLong() * pad, maxW.toLong()).toInt()
            if (bits != 0 && x < x2) {
                room(x2, minOf(y + 6 * pan, maxH))
                for (k in 0 until 6) if (bits and (1 shl k) != 0) for (yy in y + k * pan until minOf(y + (k + 1) * pan, maxH)) {
                    java.util.Arrays.fill(px, yy * w + x, yy * w + x2, color)
                    if (yy >= usedH) usedH = yy + 1
                }
                if (x2 > usedW) usedW = x2
            }
            x = minOf(x.toLong() + count.toLong() * pad, 100000L).toInt()
        }

        while (i < len) {
            val c = b[i].toInt() and 0xFF
            i++
            when (c) {
                in 63..126 -> paint(c - 63, 1)
                '!'.code -> {
                    numbers()
                    if (i < len) { val d = b[i].toInt() and 0xFF; if (d in 63..126) { i++; paint(d - 63, args[0].coerceAtLeast(1)) } }
                }
                '#'.code -> {
                    val k = numbers()
                    val reg = args[0] % palette.size
                    if (k >= 5) palette[reg] = if (args[1] == 1) hls(args[2], args[3], args[4]) else rgb(args[2], args[3], args[4])
                    color = palette[reg]
                }
                '$'.code -> x = 0
                '-'.code -> { x = 0; y += 6 * pan; if (y >= maxH) break }
                '"'.code -> {
                    val k = numbers()
                    if (k >= 1 && args[0] > 0) pan = args[0]
                    if (k >= 2 && args[1] > 0) pad = args[1]
                    if (pan % pad == 0) { pan /= pad; pad = 1 }
                    pan = pan.coerceIn(1, 100); pad = pad.coerceIn(1, 100)
                    if (k >= 4 && args[2] > 0 && args[3] > 0) {
                        val rw = minOf(args[2], maxW); val rh = minOf(args[3], maxH)
                        room(rw, rh)
                        if (head[1] != 1) { usedW = rw; usedH = rh; fill = background }    // P2 = 1: unpainted dots stay as they were
                    }
                }
            }
        }
        if (usedW == 0 || usedH == 0) return null
        val out = IntArray(usedW * usedH)
        for (yy in 0 until usedH) System.arraycopy(px, yy * w, out, yy * usedW, usedW)
        if (fill != 0) for (k in out.indices) if (out[k] == 0) out[k] = fill
        val img = Image(usedW, usedH, out)
        px = IntArray(0)
        return img
    }

    /** Make the working picture at least [nw] x [nh]. */
    private fun room(nw: Int, nh: Int) {
        if (nw <= w && nh <= h) return
        val w2 = if (nw <= w) w else maxOf(nw, w * 2)
        val h2 = if (nh <= h) h else maxOf(nh, h + 60)
        val p = IntArray(w2 * h2)
        for (yy in 0 until h) System.arraycopy(px, yy * w, p, yy * w2, w)
        px = p; w = w2; h = h2
    }

    companion object {
        private const val OPAQUE = 0xFF shl 24

        private fun rgb(r: Int, g: Int, b: Int): Int {
            fun v(p: Int) = (p.coerceIn(0, 100) * 255 + 50) / 100
            return OPAQUE or (v(r) shl 16) or (v(g) shl 8) or v(b)
        }

        /** DEC's HLS: hue 0 is blue, 120 red, 240 green. */
        private fun hls(h: Int, l: Int, s: Int): Int {
            val hue = ((h + 240) % 360) / 60.0
            val li = l.coerceIn(0, 100) / 100.0
            val c = (1 - Math.abs(2 * li - 1)) * s.coerceIn(0, 100) / 100.0
            val x = c * (1 - Math.abs(hue % 2 - 1))
            val m = li - c / 2
            val (r, g, b) = when (hue.toInt()) {
                0 -> Triple(c, x, 0.0); 1 -> Triple(x, c, 0.0); 2 -> Triple(0.0, c, x)
                3 -> Triple(0.0, x, c); 4 -> Triple(x, 0.0, c); else -> Triple(c, 0.0, x)
            }
            fun v(d: Double) = Math.round((d + m) * 100).toInt()
            return rgb(v(r), v(g), v(b))
        }

        /** The VT340's sixteen colours: what a picture gets that defines none. */
        private val VT340 = intArrayOf(
            rgb(0, 0, 0), rgb(20, 20, 80), rgb(80, 13, 13), rgb(20, 80, 20), rgb(80, 20, 80), rgb(20, 80, 80), rgb(80, 80, 20), rgb(53, 53, 53),
            rgb(26, 26, 26), rgb(33, 33, 60), rgb(60, 26, 26), rgb(33, 60, 33), rgb(60, 33, 60), rgb(33, 60, 60), rgb(60, 60, 33), rgb(80, 80, 80),
        )
    }
}

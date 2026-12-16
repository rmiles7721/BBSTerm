package net.shadowscope.bbsterm.terminal

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Inflater

/**
 * The Kitty graphics protocol (APC "G" strings), the parts BBS doors use
 * (see bbs-common's kitty package):
 *
 *   a=t store, a=T store and show at the cursor, a=p show a stored picture,
 *   a=d delete (a i c p x y z selectors; capitals also free the data),
 *   a=q query, a=f / a=c on frame 1 (edit a stored picture in place).
 *   Formats f=100 (PNG), f=32 (RGBA), f=24 (RGB); o=z (zlib); t=d only;
 *   chunked uploads (m=1); q=1 / q=2 quiet replies.
 *
 * Animation (a=a, frames other than 1) is answered ENOTSUP, so doors that
 * probe for it fall back to sending whole pictures.
 *
 * Runs on the parser thread with the screen locked.  [decodePng] turns PNG
 * bytes into a picture (Android's BitmapFactory in the app).
 */
class KittyGraphics(
    private val screen: Screen,
    private val respond: (ByteArray) -> Unit,
    private val decodePng: (ByteArray) -> KImage?,
    /** Cell size in picture pixels: 8 x font height. */
    private val cellSize: () -> Pair<Int, Int> = { 8 to (if (screen.rows > 30) 8 else 16) },
) {
    private class Pending(val keys: Map<String, String>, val data: StringBuilder)
    private var pending: Pending? = null
    private var autoId = 0x7f000000L

    /** One APC string (buffer, length) whose first byte is 'G'. */
    fun handle(b: ByteArray, len: Int) {
        val s = String(b, 1, len - 1, Charsets.ISO_8859_1)
        val semi = s.indexOf(';')
        val keys = parseKeys(if (semi < 0) s else s.substring(0, semi))
        val payload = if (semi < 0) "" else s.substring(semi + 1)
        val more = keys["m"] == "1"
        val p = pending
        if (p != null) {                       // a further chunk of an upload
            if (p.data.length + payload.length > MAX_PAYLOAD) { pending = null; reply(p.keys, "EFBIG:too big"); return }
            p.data.append(payload)
            if (more) return
            pending = null
            val k = HashMap(p.keys); keys["q"]?.let { k["q"] = it }
            command(k, p.data.toString())
            return
        }
        if (more) { pending = Pending(keys, StringBuilder(payload)); return }
        command(keys, payload)
    }

    /** Forget an upload in progress (reset). */
    fun reset() { pending = null }

    private fun command(k: Map<String, String>, payload: String) {
        when (val a = k["a"] ?: "t") {
            "d" -> delete(k)
            "p" -> {
                val img = screen.kitty.images[num(k, "i", -1)] ?: return reply(k, "ENOENT:no such image")
                screen.kitty.touch(img); place(k, img); reply(k, "OK")
            }
            "a" -> reply(k, "ENOTSUP:animation is not supported")
            "c" -> if (num(k, "r", 1) == 1L && num(k, "c", 1) == 1L) compose(k) else reply(k, "ENOTSUP:only frame 1")
            "f", "q", "t", "T" -> {
                val bytes = try { Base64.getMimeDecoder().decode(payload) } catch (_: IllegalArgumentException) {
                    return reply(k, "EINVAL:bad base64")
                }
                val decoded = decode(k, bytes)
                val img = decoded.first ?: return reply(k, decoded.second)
                when (a) {
                    "q" -> reply(k, "OK")
                    "f" -> if (num(k, "r", 0) == 1L) edit(k, img) else reply(k, "ENOTSUP:only frame 1")
                    else -> {
                        val ids = HashMap(k)
                        val id = when {
                            k["i"] != null -> num(k, "i", 0)
                            else -> (++autoId).also { if (k["I"] != null) ids["i"] = it.toString() }
                        }
                        val stored = KImage(id, img.width, img.height, img.pixels)
                        screen.kitty.store(stored)
                        if (a == "T") place(k, stored)
                        screen.version++
                        reply(ids, "OK")
                    }
                }
            }
            else -> reply(k, "EINVAL:unknown action")
        }
    }

    // ---- decoding -------------------------------------------------------

    /** The picture, or null and the error reply. */
    private fun decode(k: Map<String, String>, raw: ByteArray): Pair<KImage?, String> {
        if ((k["t"] ?: "d") != "d") return null to "EINVAL:only direct transmission (t=d) is supported"
        val f = num(k, "f", 32).toInt()
        if (f != 24 && f != 32 && f != 100) return null to "EINVAL:unknown format"
        val bytes = if (k["o"] == "z") inflate(raw) ?: return null to "EINVAL:bad zlib data" else raw
        if (f == 100) {
            val img = try { decodePng(bytes) } catch (_: Exception) { null }
            return img to "EBADPNG:could not decode the PNG"
        }
        val w = num(k, "s", 0).toInt(); val h = num(k, "v", 0).toInt()
        val bpp = if (f == 24) 3 else 4
        if (w <= 0 || h <= 0 || w.toLong() * h > MAX_PIXELS) return null to "EINVAL:bad size"
        if (bytes.size < w * h * bpp) return null to "ENODATA:insufficient pixel data"
        val px = IntArray(w * h)
        var j = 0
        for (i in px.indices) {
            val r = bytes[j].toInt() and 0xFF; val g = bytes[j + 1].toInt() and 0xFF; val bl = bytes[j + 2].toInt() and 0xFF
            val al = if (bpp == 4) bytes[j + 3].toInt() and 0xFF else 0xFF
            px[i] = (al shl 24) or (r shl 16) or (g shl 8) or bl
            j += bpp
        }
        return KImage(0, w, h, px) to "OK"
    }

    private fun inflate(b: ByteArray): ByteArray? = try {
        val inf = Inflater(); inf.setInput(b)
        val out = ByteArrayOutputStream(); val buf = ByteArray(65536)
        while (!inf.finished()) {
            val n = inf.inflate(buf)
            if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
            out.write(buf, 0, n)
            if (out.size() > MAX_PIXELS * 4) return null
        }
        inf.end()
        if (out.size() == 0) null else out.toByteArray()
    } catch (_: Exception) { null }

    // ---- showing --------------------------------------------------------

    private fun place(k: Map<String, String>, img: KImage) {
        val s = screen
        val (cw, ch) = cellSize()
        val sx = num(k, "x", 0).toInt().coerceIn(0, img.width); val sy = num(k, "y", 0).toInt().coerceIn(0, img.height)
        val sw = num(k, "w", 0).toInt().let { if (it <= 0) img.width - sx else minOf(it, img.width - sx) }
        val sh = num(k, "h", 0).toInt().let { if (it <= 0) img.height - sy else minOf(it, img.height - sy) }
        val offX = num(k, "X", 0).toInt().coerceIn(0, cw - 1); val offY = num(k, "Y", 0).toInt().coerceIn(0, ch - 1)
        var cols = num(k, "c", 0).toInt().coerceIn(0, 1000); var rows = num(k, "r", 0).toInt().coerceIn(0, 1000)
        val fit = when {
            cols > 0 && rows > 0 -> Placement.Fit.BOX
            cols > 0 -> Placement.Fit.COLS
            rows > 0 -> Placement.Fit.ROWS
            else -> Placement.Fit.NATURAL
        }
        if (sw <= 0 || sh <= 0) return
        when (fit) {
            Placement.Fit.COLS -> rows = ceilDiv(((cols * cw - offX).toLong() * sh / sw).toInt(), ch).coerceAtLeast(1)
            Placement.Fit.ROWS -> cols = ceilDiv(((rows * ch - offY).toLong() * sw / sh).toInt(), cw).coerceAtLeast(1)
            Placement.Fit.NATURAL -> { cols = ceilDiv(sw + offX, cw); rows = ceilDiv(sh + offY, ch) }
            Placement.Fit.BOX -> {}
        }
        val pid = num(k, "p", 0)
        if (pid != 0L) s.kitty.placements.removeAll { it.image === img && it.placementId == pid }
        s.kitty.placements += Placement(img, pid, s.cursorX, s.cursorY, cols, rows, sx, sy, sw, sh, offX, offY,
            num(k, "z", 0).toInt(), fit)
        if (num(k, "C", 0) != 1L) {
            // Kitty: the cursor ends after the picture, on its last row
            repeat(rows - 1) {
                if (s.cursorY == s.scrollBottom) s.scrollUp(s.scrollTop, s.scrollBottom, 1, Screen.DEFAULT_ATTR)
                else if (s.cursorY < s.rows - 1) s.cursorY++
            }
            s.cursorX = minOf(s.cols - 1, s.cursorX + cols); s.wrapPending = false
        }
        s.version++
    }

    private fun delete(k: Map<String, String>) {
        val s = screen
        val d = k["d"] ?: "a"
        val sel = d.lowercase(); val free = d != sel
        val id = num(k, "i", -1); val pid = num(k, "p", 0)
        val x = num(k, "x", 1).toInt() - 1; val y = num(k, "y", 1).toInt() - 1; val z = num(k, "z", 0).toInt()
        val gone = HashSet<KImage>()
        s.kitty.placements.removeAll { p ->
            val hit = when (sel) {
                "a" -> true
                "i" -> p.image.id == id && (pid == 0L || p.placementId == pid)
                "c" -> p.covers(s.cursorX, s.cursorY)
                "p" -> p.covers(x, y)
                "x" -> x >= p.col && x < p.col + p.cols
                "y" -> y >= p.row && y < p.row + p.rows
                "z" -> p.z == z
                else -> false
            }
            if (hit) gone += p.image
            hit
        }
        if (free) {
            if (sel == "i" && pid == 0L) gone += listOfNotNull(s.kitty.images[id])
            for (img in gone) if (s.kitty.placements.none { it.image === img }) s.kitty.remove(img.id)
        }
        s.version++
    }

    /** a=f r=1: paint pixels into a stored picture (X=1 replaces, else blends). */
    private fun edit(k: Map<String, String>, patch: KImage) {
        val img = screen.kitty.images[num(k, "i", -1)] ?: return reply(k, "ENOENT:no such image")
        val x0 = num(k, "x", 0).toInt(); val y0 = num(k, "y", 0).toInt()
        val replace = num(k, "X", 0) == 1L
        for (py in 0 until patch.height) {
            val ty = y0 + py; if (ty !in 0 until img.height) continue
            for (px in 0 until patch.width) {
                val tx = x0 + px; if (tx !in 0 until img.width) continue
                val src = patch.pixels[py * patch.width + px]
                val i = ty * img.width + tx
                img.pixels[i] = if (replace) src else blend(src, img.pixels[i])
            }
        }
        img.version++; screen.kitty.touch(img); screen.version++
        reply(k, "OK")
    }

    /** a=c r=1 c=1: copy a rectangle within a stored picture (C=1 replaces, else blends). */
    private fun compose(k: Map<String, String>) {
        val img = screen.kitty.images[num(k, "i", -1)] ?: return reply(k, "ENOENT:no such image")
        val sx = num(k, "x", 0).toInt(); val sy = num(k, "y", 0).toInt()
        val w = num(k, "w", img.width.toLong()).toInt(); val h = num(k, "h", img.height.toLong()).toInt()
        val dx = num(k, "X", 0).toInt(); val dy = num(k, "Y", 0).toInt()
        val replace = num(k, "C", 0) == 1L
        val copy = IntArray(w.coerceAtLeast(0) * h.coerceAtLeast(0))
        for (y in 0 until h) for (x in 0 until w) {
            val ix = sx + x; val iy = sy + y
            copy[y * w + x] = if (ix in 0 until img.width && iy in 0 until img.height) img.pixels[iy * img.width + ix] else 0
        }
        for (y in 0 until h) for (x in 0 until w) {
            val tx = dx + x; val ty = dy + y
            if (tx !in 0 until img.width || ty !in 0 until img.height) continue
            val i = ty * img.width + tx
            img.pixels[i] = if (replace) copy[y * w + x] else blend(copy[y * w + x], img.pixels[i])
        }
        img.version++; screen.version++
        reply(k, "OK")
    }

    // ---- replies --------------------------------------------------------

    private fun reply(k: Map<String, String>, msg: String) {
        val q = num(k, "q", 0)
        if (if (msg == "OK") q >= 1 else q >= 2) return
        val i = k["i"]; val n = k["I"]
        if (i == null && n == null) return
        val head = StringBuilder("i=").append(i ?: "0")
        if (n != null) head.append(",I=").append(n)
        k["p"]?.let { head.append(",p=").append(it) }
        respond("\u001b_G$head;$msg\u001b\\".toByteArray(Charsets.ISO_8859_1))
    }

    companion object {
        const val MAX_PAYLOAD = 48 shl 20          // base64 characters in one upload
        const val MAX_PIXELS = 16_000_000L

        fun parseKeys(s: String): HashMap<String, String> {
            val m = HashMap<String, String>()
            for (kv in s.split(',')) { val i = kv.indexOf('='); if (i > 0) m[kv.substring(0, i)] = kv.substring(i + 1) }
            return m
        }

        private fun num(k: Map<String, String>, key: String, def: Long): Long = k[key]?.trim()?.toLongOrNull() ?: def
        private fun ceilDiv(a: Int, b: Int) = if (a <= 0) 1 else (a + b - 1) / b

        /** Source-over alpha blend of two ARGB pixels. */
        fun blend(src: Int, dst: Int): Int {
            val sa = src ushr 24
            if (sa == 255) return src
            if (sa == 0) return dst
            val da = dst ushr 24
            val oa = sa + da * (255 - sa) / 255
            if (oa == 0) return 0
            fun ch(shift: Int): Int {
                val s = (src shr shift) and 0xFF; val d = (dst shr shift) and 0xFF
                return (s * sa + d * da * (255 - sa) / 255) / oa
            }
            return (oa shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
        }
    }
}

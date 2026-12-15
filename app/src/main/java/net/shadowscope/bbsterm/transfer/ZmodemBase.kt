package net.shadowscope.bbsterm.transfer

import java.io.ByteArrayOutputStream

/**
 * Zmodem framing shared by the receiver and the sender: hex and binary
 * headers (CRC-16 and CRC-32), ZDLE escaping and data subpackets.
 * Follows Chuck Forsberg's 1988 specification and lrzsz.
 */
abstract class ZmodemBase(
    sink: DownloadSink?,
    send: (ByteArray) -> Unit,
    upload: Boolean,
) : Transfer("Zmodem", sink, send, upload) {

    /** Header data of the last header read (ZP0..ZP3 / ZF3..ZF0). */
    protected val hdr = IntArray(4)
    /** Frame CRC type, from the last binary header. */
    protected var crc32 = false
    protected val buf = ByteArray(MAX_SUBPACKET)
    protected var len = 0
    /** Control characters arrive escaped; unescaped ones are noise. */
    protected var escapeControl = false

    // ---- headers --------------------------------------------------------------

    protected fun hdrPos(): Long =
        (hdr[0].toLong()) or (hdr[1].toLong() shl 8) or (hdr[2].toLong() shl 16) or (hdr[3].toLong() shl 24)

    /** Find and read the next header; returns its type, or TIMEOUT / BAD / CANCELLED. */
    protected fun readHeader(timeoutMs: Long): Int {
        val deadline = System.currentTimeMillis() + timeoutMs
        var cans = 0
        while (true) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return TIMEOUT
            val c = read(left)
            if (c < 0) return TIMEOUT
            if (c != ZDLE) { cans = 0; continue }        // ZPAD or line noise: keep hunting
            if (++cans >= 5) return CANCELLED
            val f = read(2000)
            if (f < 0) return TIMEOUT
            when (f and 0x7F) {
                ZHEX -> return hexHeader()
                ZBIN -> return binHeader(false)
                ZBIN32 -> return binHeader(true)
                ZDLE -> { if (++cans >= 5) return CANCELLED }
                else -> cans = 0
            }
        }
    }

    protected fun hexHeader(): Int {
        val b = IntArray(7)
        for (i in 0 until 7) {
            val hi = hexDigit(read(2000)); val lo = hexDigit(read(2000))
            if (hi < 0 || lo < 0) return BAD
            b[i] = (hi shl 4) or lo
        }
        var crc = 0
        for (i in 0 until 5) crc = Crc16.update(crc, b[i])
        if (crc != ((b[5] shl 8) or b[6])) return BAD
        for (i in 0 until 4) hdr[i] = b[i + 1]
        // CR, LF (often with the high bit set) and XON follow; eat them so a data subpacket starts clean
        // (sent together with the header, so only a short wait; ZACK and ZFIN have no XON)
        if (peek(50) and 0x7F == 0x0D) read(0) else return b[0]
        if (peek(50) and 0x7F == 0x0A) read(0) else return b[0]
        if (b[0] != ZACK && b[0] != ZFIN && peek(50) and 0x7F == XON) read(0)
        return b[0]
    }

    protected fun binHeader(use32: Boolean): Int {
        val n = if (use32) 9 else 7
        val b = IntArray(n)
        for (i in 0 until n) {
            val c = readZ()
            if (c == CANCELLED) return CANCELLED
            if (c < 0 || c > 0xFF) return BAD
            b[i] = c
        }
        if (use32) {
            var crc = Crc32.INIT
            for (i in 0 until 5) crc = Crc32.update(crc, b[i])
            val got = b[5] or (b[6] shl 8) or (b[7] shl 16) or (b[8] shl 24)
            if (got != crc.inv()) return BAD
        } else {
            var crc = 0
            for (i in 0 until 7) crc = Crc16.update(crc, b[i])
            if (crc != 0) return BAD
        }
        crc32 = use32
        for (i in 0 until 4) hdr[i] = b[i + 1]
        return b[0]
    }

    // ---- data subpackets ------------------------------------------------------

    /**
     * Read one data subpacket into [buf]/[len].  Returns the frame end
     * (ZCRCE/G/Q/W) when the CRC is good, else TIMEOUT / BAD / CANCELLED.
     */
    protected fun readData(): Int {
        len = 0
        var c16 = 0
        var c32 = Crc32.INIT
        while (true) {
            val c = readZ()
            when {
                c == CANCELLED || c == TIMEOUT || c == BAD -> return c
                c and FRAME_END != 0 -> {
                    val end = c and 0xFF
                    if (crc32) {
                        c32 = Crc32.update(c32, end)
                        var got = 0
                        for (i in 0 until 4) {
                            val x = readZ(); if (x !in 0..0xFF) return BAD
                            got = got or (x shl (8 * i))
                        }
                        if (got != c32.inv()) return BAD
                    } else {
                        c16 = Crc16.update(c16, end)
                        for (i in 0 until 2) {
                            val x = readZ(); if (x !in 0..0xFF) return BAD
                            c16 = Crc16.update(c16, x)
                        }
                        if (c16 != 0) return BAD
                    }
                    return end
                }
                else -> {
                    if (len >= buf.size) return BAD
                    buf[len++] = c.toByte()
                    if (crc32) c32 = Crc32.update(c32, c) else c16 = Crc16.update(c16, c)
                }
            }
        }
    }

    /** One ZDLE-decoded byte (0..255), a frame end (FRAME_END or code), or TIMEOUT / BAD / CANCELLED. */
    protected fun readZ(): Int {
        while (true) {
            val c = read(10_000)
            if (c < 0) return TIMEOUT
            when (c) {
                ZDLE -> break
                XON, XOFF, XON or 0x80, XOFF or 0x80 -> continue      // flow control noise
                else -> {
                    if (escapeControl && c and 0x60 == 0) continue     // should have been escaped
                    return c
                }
            }
        }
        while (true) {
            var c = read(10_000)
            if (c < 0) return TIMEOUT
            // ZDLE + four more CANs = abort
            for (i in 0 until 3) {
                if (c != ZDLE) break
                c = read(10_000); if (c < 0) return TIMEOUT
            }
            return when (c) {
                ZDLE -> CANCELLED
                ZCRCE, ZCRCG, ZCRCQ, ZCRCW -> c or FRAME_END
                ZRUB0 -> 0x7F
                ZRUB1 -> 0xFF
                XON, XOFF, XON or 0x80, XOFF or 0x80 -> continue
                else -> when {
                    escapeControl && c and 0x60 == 0 -> continue
                    c and 0x60 == 0x40 -> c xor 0x40
                    else -> BAD
                }
            }
        }
    }

    // ---- sending --------------------------------------------------------------

    protected fun sendPos(type: Int, pos: Long) =
        sendHex(type, (pos and 0xFF).toInt(), ((pos shr 8) and 0xFF).toInt(), ((pos shr 16) and 0xFF).toInt(), ((pos shr 24) and 0xFF).toInt())

    protected fun sendHex(type: Int, p0: Int = 0, p1: Int = 0, p2: Int = 0, p3: Int = 0) {
        val o = ByteArrayOutputStream(24)
        o.write(ZPAD); o.write(ZPAD); o.write(ZDLE); o.write(ZHEX)
        var crc = 0
        for (b in intArrayOf(type, p0, p1, p2, p3)) { hex(o, b); crc = Crc16.update(crc, b) }
        hex(o, crc shr 8); hex(o, crc and 0xFF)
        o.write(0x0D); o.write(0x8A)
        if (type != ZFIN && type != ZACK) o.write(XON)
        send(o.toByteArray())
    }

    protected fun hex(o: ByteArrayOutputStream, b: Int) {
        o.write(HEX[(b shr 4) and 0xF].code); o.write(HEX[b and 0xF].code)
    }

    protected fun hexDigit(c: Int): Int = when (val x = c and 0x7F) {
        in '0'.code..'9'.code -> x - '0'.code
        in 'a'.code..'f'.code -> x - 'a'.code + 10
        in 'A'.code..'F'.code -> x - 'A'.code + 10
        else -> -1
    }

    companion object {
        const val HEX = "0123456789abcdef"
        const val MAX_SUBPACKET = 65536

        const val ZPAD = '*'.code
        const val ZDLE = 0x18
        const val ZBIN = 'A'.code
        const val ZHEX = 'B'.code
        const val ZBIN32 = 'C'.code
        const val XON = 0x11
        const val XOFF = 0x13

        // frame types
        const val ZRQINIT = 0; const val ZRINIT = 1; const val ZSINIT = 2; const val ZACK = 3
        const val ZFILE = 4; const val ZSKIP = 5; const val ZNAK = 6; const val ZABORT = 7
        const val ZFIN = 8; const val ZRPOS = 9; const val ZDATA = 10; const val ZEOF = 11
        const val ZFERR = 12; const val ZCRC = 13; const val ZCHALLENGE = 14; const val ZCOMPL = 15
        const val ZCAN = 16; const val ZFREECNT = 17; const val ZCOMMAND = 18

        // frame ends
        const val ZCRCE = 'h'.code; const val ZCRCG = 'i'.code; const val ZCRCQ = 'j'.code; const val ZCRCW = 'k'.code
        const val ZRUB0 = 'l'.code; const val ZRUB1 = 'm'.code

        // ZRINIT capability flags (ZF0)
        const val CANFDX = 0x01; const val CANOVIO = 0x02; const val CANFC32 = 0x20; const val ESCCTL = 0x40; const val ESC8 = 0x80

        // internal results
        const val TIMEOUT = -1
        const val BAD = -2
        const val CANCELLED = -3
        const val FRAME_END = 0x100
    }
}

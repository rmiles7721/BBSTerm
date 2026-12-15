package net.shadowscope.bbsterm.transfer

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Zmodem upload (send), following Chuck Forsberg's specification and lrzsz's sz:
 * streams 1k subpackets with a sliding window, uses CRC-32 when the receiver
 * offers it, honours the receiver's buffer size, and resumes from the
 * position in a ZRPOS after line errors.
 *
 * @param escapeAll escape every control character even if the receiver
 *   doesn't ask (used when the telnet link isn't 8-bit clean).
 */
class ZmodemSender(
    send: (ByteArray) -> Unit,
    private val files: List<UploadFile>,
    private val escapeAll: Boolean = false,
) : ZmodemBase(null, send, upload = true) {

    private var useCrc32 = false
    private var escCtl = false
    /** Receiver buffer size from ZRINIT; 0 = it can take a continuous stream. */
    private var rxBuf = 0
    private var canFullDuplex = true
    private val block = ByteArray(BLOCK)

    override fun execute() {
        getReceiverInit()
        for ((i, f) in files.withIndex()) sendFile(f, files.size - i, files.drop(i).sumOf { it.size.coerceAtLeast(0) })
        finish()
    }

    /** ZRQINIT until the receiver answers with ZRINIT. */
    private fun getReceiverInit() {
        send("rz\r".toByteArray())
        sendHex(ZRQINIT)
        var tries = 0
        while (true) {
            when (readHeader(10_000)) {
                ZRINIT -> {
                    val f = hdr[3]
                    useCrc32 = f and CANFC32 != 0
                    escCtl = escapeAll || f and ESCCTL != 0
                    canFullDuplex = f and CANFDX != 0 && f and CANOVIO != 0
                    rxBuf = hdr[0] or (hdr[1] shl 8)
                    return
                }
                ZCHALLENGE -> sendHex(ZACK, hdr[0], hdr[1], hdr[2], hdr[3])
                ZCOMMAND -> { readData(); sendHex(ZCOMPL, 1) }
                ZCAN, ZABORT, CANCELLED -> throw RemoteCancelled("Cancelled by the BBS")
                else -> {
                    if (++tries > 6) throw TransferFailed("The BBS isn't ready to receive (no Zmodem reply)")
                    sendHex(ZRQINIT)
                }
            }
        }
    }

    private fun sendFile(f: UploadFile, filesLeft: Int, bytesLeft: Long) {
        beginSending(f)
        // ZFILE: binary file, no special management; then name and info
        val info = ByteArrayOutputStream()
        info.write(f.name.toByteArray(Charsets.ISO_8859_1)); info.write(0)
        val mtime = (if (f.modified > 0) f.modified else System.currentTimeMillis()) / 1000
        info.write("${f.size} ${java.lang.Long.toOctalString(mtime)} 100644 0 $filesLeft $bytesLeft".toByteArray()); info.write(0)
        val zfile = info.toByteArray()

        var tries = 0
        var start: Long
        fun sendZfile() { sendBinHeader(ZFILE, 0, 0, 0, ZCBIN); sendSubpacket(zfile, 0, zfile.size, ZCRCW) }
        fun retry() { if (++tries > 6) throw TransferFailed("The BBS didn't accept ${f.name}"); sendZfile() }
        sendZfile()
        loop@ while (true) {
            when (readHeader(10_000)) {
                ZRPOS -> { start = hdrPos(); break@loop }
                ZSKIP -> { fileSent(f, skipped = true); return }
                ZCRC -> { val c = crcBytes(fileCrc(f, hdrPos())); sendHex(ZCRC, c[0], c[1], c[2], c[3]) }
                // usually a repeat of its first ZRINIT: only resend if nothing else follows
                ZRINIT -> if (peek(1500) < 0) retry()
                ZNAK, TIMEOUT, BAD -> retry()
                ZFERR, ZABORT, ZCAN, CANCELLED -> throw RemoteCancelled("Cancelled by the BBS")
                ZFIN -> throw TransferFailed("The BBS ended the transfer")
                else -> {}
            }
        }
        sendData(f, start)
        fileSent(f)
    }

    /** Send the file from [startPos], recovering from ZRPOS, until the receiver acknowledges ZEOF. */
    private fun sendData(f: UploadFile, startPos: Long) {
        var pos = startPos
        var fin: InputStream = openAt(f, pos)
        var errors = 0
        try {
            restart@ while (true) {
                // one ZDATA frame: subpackets until the end of the file or the receiver's buffer
                sendBinHeader(ZDATA, *posBytes(pos))
                var acked = pos
                var inFrame = 0L
                var count = 0
                while (true) {
                    val n = readFully(fin, block)
                    val eof = n < BLOCK
                    count++
                    inFrame += n
                    val needAck = rxBuf != 0 && inFrame + BLOCK > rxBuf
                    val end = when {
                        eof -> ZCRCE
                        needAck || !canFullDuplex -> ZCRCW
                        count % 16 == 0 -> ZCRCQ           // ask for an ACK now and then
                        else -> ZCRCG
                    }
                    sendSubpacket(block, 0, n, end)
                    pos += n
                    bytesReceived(pos)

                    if (end == ZCRCW) {
                        // wait for ZACK before the next frame
                        when (val r = waitAck(pos)) {
                            ACKED -> { errors = 0; continue@restart }
                            else -> { pos = r; fin.close(); fin = openAt(f, pos); errors = bump(errors); continue@restart }
                        }
                    }
                    if (eof) break
                    // read replies that have arrived; stop if too far ahead of the receiver
                    while (incoming() || pos - acked > WINDOW) {
                        when (readHeader(if (pos - acked > WINDOW) 10_000 else 300)) {
                            ZACK -> acked = hdrPos()
                            ZRPOS -> {
                                pos = hdrPos(); errors = bump(errors)
                                purge(200)
                                fin.close(); fin = openAt(f, pos)
                                continue@restart
                            }
                            ZSKIP -> return
                            ZCAN, ZABORT, ZFERR, CANCELLED -> throw RemoteCancelled("Cancelled by the BBS")
                            TIMEOUT -> if (pos - acked > WINDOW) {
                                // no ACK for the window: back up to the last acknowledged position
                                errors = bump(errors)
                                pos = acked; fin.close(); fin = openAt(f, pos)
                                continue@restart
                            }
                            else -> {}
                        }
                    }
                }
                // end of file: ZEOF until the receiver says ZRINIT (done) or ZRPOS (resend)
                var eofTries = 0
                sendBinHeader(ZEOF, *posBytes(pos))
                while (true) {
                    when (readHeader(10_000)) {
                        ZRINIT -> return
                        ZRPOS -> {
                            pos = hdrPos(); errors = bump(errors)
                            purge(200)
                            fin.close(); fin = openAt(f, pos)
                            continue@restart
                        }
                        ZACK -> {}                                  // late ACK: keep waiting
                        ZSKIP -> return
                        ZCAN, ZABORT, ZFERR, CANCELLED -> throw RemoteCancelled("Cancelled by the BBS")
                        else -> {
                            if (++eofTries > 6) throw TransferFailed("The BBS didn't confirm the end of ${f.name}")
                            sendBinHeader(ZEOF, *posBytes(pos))
                        }
                    }
                }
            }
        } finally {
            try { fin.close() } catch (_: Exception) {}
        }
    }

    private fun incoming() = input.available()

    private fun bump(errors: Int): Int {
        error("Resending after a line error")
        if (errors + 1 > 15) throw TransferFailed("Too many errors")
        return errors + 1
    }

    /** After a ZCRCW: ACKED, or the position a ZRPOS asked for. */
    private fun waitAck(pos: Long): Long {
        repeat(6) {
            when (readHeader(10_000)) {
                ZACK -> if (hdrPos() == pos) return ACKED
                ZRPOS -> { purge(200); return hdrPos() }
                ZCAN, ZABORT, ZFERR, CANCELLED -> throw RemoteCancelled("Cancelled by the BBS")
                else -> {}
            }
        }
        throw TransferFailed("The BBS stopped responding")
    }

    private fun finish() {
        try {
            var tries = 0
            sendHex(ZFIN)
            while (tries < 6) {
                when (readHeader(10_000)) {
                    ZFIN -> { send("OO".toByteArray()); return }
                    ZCAN, ZABORT, CANCELLED -> return
                    ZRINIT, ZACK -> {}                      // leftovers from the last file
                    else -> { tries++; sendHex(ZFIN) }
                }
            }
        } catch (_: TransferFailed) {
            // connection closed right after: the files were all acknowledged already
        }
    }

    // ---- files ----------------------------------------------------------------

    private fun openAt(f: UploadFile, pos: Long): InputStream {
        val s = try { f.open() } catch (e: Exception) { throw TransferFailed("Could not read ${f.name}: ${e.message}") }
        var left = pos
        while (left > 0) {
            val k = s.skip(left)
            if (k <= 0) { if (s.read() < 0) break; left-- } else left -= k
        }
        return s
    }

    private fun readFully(s: InputStream, b: ByteArray): Int {
        var n = 0
        while (n < b.size) {
            val k = try { s.read(b, n, b.size - n) } catch (e: Exception) { throw TransferFailed("Could not read the file: ${e.message}") }
            if (k < 0) break
            n += k
        }
        return n
    }

    private fun fileCrc(f: UploadFile, len: Long): Int {
        val s = openAt(f, 0)
        var crc = Crc32.INIT
        var left = if (len > 0) len else Long.MAX_VALUE
        s.use {
            val b = ByteArray(8192)
            while (left > 0) {
                val n = it.read(b, 0, minOf(b.size.toLong(), left).toInt()); if (n < 0) break
                for (i in 0 until n) crc = Crc32.update(crc, b[i].toInt() and 0xFF)
                left -= n
            }
        }
        return crc.inv()
    }

    // ---- framing --------------------------------------------------------------

    private fun posBytes(p: Long) = intArrayOf((p and 0xFF).toInt(), ((p shr 8) and 0xFF).toInt(), ((p shr 16) and 0xFF).toInt(), ((p shr 24) and 0xFF).toInt())
    private fun crcBytes(c: Int) = intArrayOf(c and 0xFF, (c shr 8) and 0xFF, (c shr 16) and 0xFF, (c ushr 24) and 0xFF)

    private var lastSent = 0

    private fun zput(o: ByteArrayOutputStream, b: Int) {
        val c = b and 0xFF
        val esc = when (c) {
            ZDLE, 0x10, 0x90, XON, XON or 0x80, XOFF, XOFF or 0x80 -> true
            0x0D, 0x8D -> escCtl || lastSent and 0x7F == '@'.code
            else -> escCtl && c and 0x60 == 0
        }
        if (esc) { o.write(ZDLE); o.write(c xor 0x40) } else o.write(c)
        lastSent = c
    }

    private fun sendBinHeader(type: Int, vararg p: Int) {
        val o = ByteArrayOutputStream(32)
        o.write(ZPAD); o.write(ZDLE); o.write(if (useCrc32) ZBIN32 else ZBIN)
        val bytes = intArrayOf(type) + p
        if (useCrc32) {
            var crc = Crc32.INIT
            for (b in bytes) { zput(o, b); crc = Crc32.update(crc, b) }
            crc = crc.inv()
            for (i in 0 until 4) zput(o, (crc ushr (8 * i)) and 0xFF)
        } else {
            var crc = 0
            for (b in bytes) { zput(o, b); crc = Crc16.update(crc, b) }
            zput(o, crc shr 8); zput(o, crc and 0xFF)
        }
        send(o.toByteArray())
    }

    private fun sendSubpacket(b: ByteArray, off: Int, n: Int, end: Int) {
        val o = ByteArrayOutputStream(n + n / 8 + 16)
        if (useCrc32) {
            var crc = Crc32.INIT
            for (i in off until off + n) { val c = b[i].toInt() and 0xFF; zput(o, c); crc = Crc32.update(crc, c) }
            o.write(ZDLE); o.write(end); crc = Crc32.update(crc, end)
            crc = crc.inv()
            for (i in 0 until 4) zput(o, (crc ushr (8 * i)) and 0xFF)
        } else {
            var crc = 0
            for (i in off until off + n) { val c = b[i].toInt() and 0xFF; zput(o, c); crc = Crc16.update(crc, c) }
            o.write(ZDLE); o.write(end); crc = Crc16.update(crc, end)
            zput(o, crc shr 8); zput(o, crc and 0xFF)
        }
        if (end == ZCRCW) o.write(XON)
        lastSent = 0
        send(o.toByteArray())
    }

    companion object {
        private const val BLOCK = 1024
        /** Unacknowledged bytes allowed in flight. */
        private const val WINDOW = 32 * 1024
        private const val ACKED = -100L
        private const val ZCBIN = 1
    }
}

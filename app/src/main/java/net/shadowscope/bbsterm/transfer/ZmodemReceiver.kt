package net.shadowscope.bbsterm.transfer

import java.io.OutputStream

/**
 * Zmodem download (receive), following Chuck Forsberg's 1988 specification and
 * the behaviour of lrzsz's rz: CRC-16 and CRC-32 frames, any subpacket length
 * (so 8k "ZedZap" senders work), batches of files, error recovery with ZRPOS.
 *
 * Remote commands (ZCOMMAND) are always refused.
 *
 * @param escape ask the sender to escape all control characters; used
 *   when the telnet link isn't 8-bit clean (the BBS refused BINARY mode).
 */
class ZmodemReceiver(
    sink: DownloadSink,
    send: (ByteArray) -> Unit,
    escape: Boolean = false,
) : ZmodemBase(sink, send, upload = false) {

    init { escapeControl = escape }

    override fun execute() {
        var tries = 0
        sendRinit()
        while (true) {
            when (val t = readHeader(10_000)) {
                TIMEOUT -> {
                    if (++tries > 6) throw TransferFailed(
                        if (progress.fileNumber == 0) "The BBS didn't start a Zmodem transfer" else "The BBS stopped responding")
                    sendRinit()
                }
                ZRQINIT -> sendRinit()
                ZSINIT -> if (readData() > 0) sendHex(ZACK, 1) else sendHex(ZNAK)
                ZFILE -> {
                    tries = 0
                    if (readData() > 0) receiveFile() else sendHex(ZNAK)
                }
                ZFIN -> { sendHex(ZFIN); overAndOut(); return }
                ZFREECNT -> sendHex(ZACK, 0xFF, 0xFF, 0xFF, 0x7F)
                ZCHALLENGE -> sendHex(ZACK, hdr[0], hdr[1], hdr[2], hdr[3])
                ZCOMMAND -> { readData(); sendHex(ZCOMPL, 1) }       // refused: never run commands
                ZEOF, ZDATA -> sendRinit()                          // stray, e.g. after a skipped file
                ZCAN, ZABORT, CANCELLED -> throw RemoteCancelled("Cancelled by the BBS")
                BAD -> { error("Damaged header"); sendRinit() }
                else -> {}
            }
        }
    }

    private fun receiveFile() {
        // ZFILE subpacket: name NUL "size mtime mode serial ..." NUL
        val nul = (0 until len).firstOrNull { buf[it].toInt() == 0 } ?: len
        val name = String(buf, 0, nul, Charsets.ISO_8859_1)
        val info = if (nul + 1 < len) String(buf, nul + 1, len - nul - 1, Charsets.ISO_8859_1).substringBefore('\u0000') else ""
        val size = info.trim().split(' ').firstOrNull()?.toLongOrNull() ?: -1L

        val out: OutputStream = openFile(name, size)
        var pos = 0L
        var errors = 0
        sendHex(ZRPOS, 0, 0, 0, 0)

        fun retry(msg: String) {
            error(msg)
            if (++errors > 15) throw TransferFailed("Too many errors ($msg)")
            sendPos(ZRPOS, pos)
        }

        while (true) {
            when (readHeader(10_000)) {
                TIMEOUT -> retry("Timed out")
                ZDATA -> {
                    if (hdrPos() != pos) { sendPos(ZRPOS, pos); continue }
                    data@ while (true) {
                        when (val r = readData()) {
                            ZCRCG, ZCRCQ, ZCRCE, ZCRCW -> {
                                out.write(buf, 0, len)
                                pos += len
                                errors = 0
                                bytesReceived(pos)
                                if (r == ZCRCQ || r == ZCRCW) sendPos(ZACK, pos)
                                if (r == ZCRCE || r == ZCRCW) break@data
                            }
                            CANCELLED -> throw RemoteCancelled("Cancelled by the BBS")
                            TIMEOUT -> { retry("Timed out"); break@data }
                            else -> { retry("Bad data block"); break@data }
                        }
                    }
                }
                ZEOF -> if (hdrPos() == pos) {
                    if (size >= 0 && pos != size) status("Size differs: expected $size, got $pos")
                    closeFile()
                    sendRinit()
                    return
                }
                ZFILE -> { readData(); sendPos(ZRPOS, pos) }    // our ZRPOS was lost
                ZNAK -> sendPos(ZRPOS, pos)
                ZCAN, ZABORT, CANCELLED -> throw RemoteCancelled("Cancelled by the BBS")
                ZFIN -> throw TransferFailed("The BBS ended the transfer before the file was complete")
                BAD -> retry("Damaged header")
                else -> {}
            }
        }
    }

    /** After our ZFIN the sender writes "OO"; swallow it so it doesn't reach the screen. */
    private fun overAndOut() {
        try {
            repeat(2) { if (peek(1500) == 'O'.code) read(0) else return }
        } catch (_: TransferFailed) {}    // connection closed right after: fine
    }

    // ---- sending --------------------------------------------------------------

    private fun sendRinit() {
        var f = CANFDX or CANOVIO or CANFC32
        if (escapeControl) f = f or ESCCTL
        sendHex(ZRINIT, 0, 0, 0, f)          // ZP0/ZP1 = 0: no buffer limit, stream
    }
}

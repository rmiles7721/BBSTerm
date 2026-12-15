package net.shadowscope.bbsterm.transfer

import java.io.InputStream

/**
 * Xmodem and Ymodem uploads.
 *
 * * **Xmodem**: one file, 128-byte blocks (1K blocks when [oneK]); CRC or
 *   checksum, whichever the receiver asks for.  The last block is padded with ^Z.
 * * **Ymodem**: a batch of files with names and sizes, 1K blocks.  If the
 *   receiver asks with 'G' (Ymodem-G) blocks are streamed without waiting.
 */
class XmodemSender(
    send: (ByteArray) -> Unit,
    private val files: List<UploadFile>,
    private val batch: Boolean,
    private val oneK: Boolean = batch,
) : Transfer(if (batch) "Ymodem" else "Xmodem", null, send, upload = true) {

    private var crc = true
    private var streaming = false

    override fun execute() {
        if (!batch) {
            val f = files.first()
            waitStart(first = true)
            sendBody(f)
            return
        }
        for ((i, f) in files.withIndex()) {
            waitStart(first = i == 0)
            // block 0: name NUL size mtime mode
            val mtime = (if (f.modified > 0) f.modified else System.currentTimeMillis()) / 1000
            val hdr = (f.name + "\u0000" + "${f.size} ${java.lang.Long.toOctalString(mtime)} 100644").toByteArray(Charsets.ISO_8859_1)
            val b0 = ByteArray(if (hdr.size > 128) 1024 else 128)
            hdr.copyInto(b0, 0, 0, minOf(hdr.size, b0.size))
            sendBlock(0, b0, b0.size, header = true)
            waitStart(first = false)
            sendBody(f)
        }
        // end of batch: an empty block 0
        waitStart(first = false)
        sendBlock(0, ByteArray(128), 128, header = true)
    }

    /** Wait for the receiver's 'C' (CRC), NAK (checksum) or 'G' (streaming). */
    private fun waitStart(first: Boolean) {
        val deadline = System.currentTimeMillis() + if (first) 60_000 else 20_000
        while (System.currentTimeMillis() < deadline) {
            when (read(deadline - System.currentTimeMillis())) {
                'C'.code -> { crc = true; streaming = false; return }
                'G'.code -> if (batch) { crc = true; streaming = true; return }
                NAK -> { crc = batch; streaming = false; return }   // Ymodem is always CRC
                CAN -> if (read(1000) == CAN) throw RemoteCancelled("Cancelled by the BBS")
                -1 -> break
                else -> {}
            }
        }
        throw TransferFailed(if (first) "The BBS isn't ready to receive (no ${protocol} start)" else "The BBS stopped responding")
    }

    private fun sendBody(f: UploadFile) {
        beginSending(f)
        val ins: InputStream = try { f.open() } catch (e: Exception) { throw TransferFailed("Could not read ${f.name}: ${e.message}") }
        ins.use {
            val big = ByteArray(1024)
            var num = 1
            var sent = 0L
            while (true) {
                val size = if (oneK) 1024 else 128
                val n = readFully(it, big, size)
                if (n == 0) break
                // a short tail goes in a 128-byte block if it fits
                val blk = if (size == 1024 && n <= 128) 128 else size
                for (i in n until blk) big[i] = 0x1A
                sendBlock(num, big, blk, header = false)
                num = (num + 1) and 0xFF
                sent += n
                bytesReceived(sent)
                if (n < size) break
            }
        }
        // EOT until ACKed
        repeat(10) {
            send(EOT)
            when (read(10_000)) {
                ACK -> { fileSent(f); return }
                CAN -> if (read(1000) == CAN) throw RemoteCancelled("Cancelled by the BBS")
                else -> {}
            }
        }
        throw TransferFailed("The BBS didn't confirm the end of ${f.name}")
    }

    private fun sendBlock(num: Int, data: ByteArray, size: Int, header: Boolean) {
        val pkt = ByteArray(3 + size + if (crc) 2 else 1)
        pkt[0] = (if (size == 1024) STX else SOH).toByte()
        pkt[1] = num.toByte(); pkt[2] = (0xFF - num).toByte()
        data.copyInto(pkt, 3, 0, size)
        if (crc) {
            val c = Crc16.of(data, 0, size)
            pkt[3 + size] = (c shr 8).toByte(); pkt[4 + size] = c.toByte()
        } else {
            var sum = 0
            for (i in 0 until size) sum += data[i].toInt() and 0xFF
            pkt[3 + size] = sum.toByte()
        }
        if (streaming) { send(pkt); return }        // Ymodem-G: no waiting (block 0 answers with 'G')
        var errors = 0
        while (true) {
            send(pkt)
            wait@ while (true) {
                when (read(10_000)) {
                    ACK -> return
                    CAN -> if (read(1000) == CAN) throw RemoteCancelled("Cancelled by the BBS")
                    NAK, -1 -> break@wait
                    else -> {}      // e.g. a 'C' sent before our block arrived
                }
            }
            error("Block $num resent")
            if (++errors > 10) throw TransferFailed("Too many errors")
        }
    }

    private fun readFully(s: InputStream, b: ByteArray, len: Int): Int {
        var n = 0
        while (n < len) {
            val k = try { s.read(b, n, len - n) } catch (e: Exception) { throw TransferFailed("Could not read the file: ${e.message}") }
            if (k < 0) break
            n += k
        }
        return n
    }

    companion object {
        const val SOH = 0x01; const val STX = 0x02; const val EOT = 0x04
        const val ACK = 0x06; const val NAK = 0x15; const val CAN = 0x18
    }
}

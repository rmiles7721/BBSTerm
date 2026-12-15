package net.shadowscope.bbsterm.transfer

import java.io.OutputStream

/**
 * Xmodem, Xmodem-1K, Ymodem (batch) and Ymodem-G downloads.
 *
 * * **Xmodem** has no file name or size, so the file is saved as
 *   [xmodemName] and keeps the sender's padding (^Z) at the end of the last block.
 *   CRC-16 is tried first, then the original checksum.
 * * **Ymodem** sends name and size in block 0 and can send several files.
 * * **Ymodem-G** is Ymodem without per-block acknowledgements; any error aborts.
 */
class XmodemReceiver(
    sink: DownloadSink,
    send: (ByteArray) -> Unit,
    private val mode: Mode,
    private val xmodemName: String = "download.bin",
) : Transfer(mode.label, sink, send) {

    enum class Mode(val label: String) { XMODEM("Xmodem"), YMODEM("Ymodem"), YMODEM_G("Ymodem-G") }

    private val batch = mode != Mode.XMODEM
    private val streaming = mode == Mode.YMODEM_G
    private var useCrc = true
    private val block = ByteArray(1024)
    private var blockLen = 0
    private var blockNum = 0
    private var anyBlock = false

    override fun execute() {
        if (!batch) { receiveFile(xmodemName, -1); return }
        while (true) {
            // block 0: file name and size (an empty name ends the batch)
            val r = startAndRead(if (progress.fileNumber == 0) 20 else 10)
            if (r == EOT) { send(ACK); continue }       // repeated EOT from the previous file
            if (r != BLOCK || blockNum != 0) throw TransferFailed("Expected the file header block")
            send(ACK)
            val nul = (0 until blockLen).firstOrNull { block[it].toInt() == 0 } ?: blockLen
            if (nul == 0) return                          // end of batch
            val name = String(block, 0, nul, Charsets.ISO_8859_1)
            val info = String(block, nul + 1, (blockLen - nul - 1).coerceAtLeast(0), Charsets.ISO_8859_1).substringBefore('\u0000')
            val size = info.trim().split(' ').firstOrNull()?.toLongOrNull() ?: -1L
            receiveFile(name, size)
        }
    }

    /** Send the start character (C, G or NAK) until a block arrives. */
    private fun startAndRead(attempts: Int): Int {
        for (i in 0 until attempts) {
            // Xmodem: after a few unanswered 'C's fall back to the checksum version
            if (!batch && i == 4) useCrc = false
            send(if (streaming) 'G'.code else if (useCrc) 'C'.code else NAK)
            val r = readBlock(3000)
            if (r != TIMEOUT && r != BAD) return r
            if (r == BAD) purge()
        }
        throw TransferFailed(if (!anyBlock) "The BBS didn't start a ${mode.label} transfer" else "The BBS stopped responding")
    }

    private fun receiveFile(name: String, size: Long) {
        val out: OutputStream = openFile(name, size)
        var expected = 1
        var total = 0L
        var errors = 0
        var r = startAndRead(if (batch) 10 else 20)
        while (true) {
            when (r) {
                BLOCK -> when (blockNum) {
                    expected and 0xFF -> {
                        val n = if (size >= 0) minOf(blockLen.toLong(), size - total).toInt().coerceAtLeast(0) else blockLen
                        out.write(block, 0, n)
                        total += n
                        expected++
                        errors = 0
                        bytesReceived(total)
                        if (!streaming) send(ACK)
                    }
                    (expected - 1) and 0xFF -> if (!streaming) send(ACK)    // repeat of the last block
                    else -> throw TransferFailed("Blocks out of order")
                }
                EOT -> {
                    send(ACK)
                    closeFile()
                    return
                }
                CANCELLED -> throw RemoteCancelled("Cancelled by the BBS")
                else -> {
                    if (streaming) throw TransferFailed(if (r == TIMEOUT) "Timed out" else "Bad block (Ymodem-G can't recover)")
                    error(if (r == TIMEOUT) "Timed out" else "Bad block")
                    if (++errors > 10) throw TransferFailed("Too many errors")
                    if (r == BAD) purge()
                    send(NAK)
                }
            }
            r = readBlock(10_000)
        }
    }

    /** Read one block into [block]: returns BLOCK, EOT, CANCELLED, TIMEOUT or BAD. */
    private fun readBlock(timeoutMs: Long): Int {
        val deadline = System.currentTimeMillis() + timeoutMs
        var size: Int
        while (true) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return TIMEOUT
            val c = read(left)
            if (c < 0) return TIMEOUT
            when (c) {
                SOH -> { size = 128; break }
                STX -> { size = 1024; break }
                EOT -> return EOT
                CAN -> if (read(1000) == CAN) return CANCELLED
                else -> {}     // noise before the block
            }
        }
        val n = read(5000); val nc = read(5000)
        if (n < 0 || nc < 0) return BAD
        for (i in 0 until size) {
            val b = read(5000)
            if (b < 0) return BAD
            block[i] = b.toByte()
        }
        if (useCrc || batch) {
            val hi = read(5000); val lo = read(5000)
            if (hi < 0 || lo < 0) return BAD
            if (Crc16.of(block, 0, size) != ((hi shl 8) or lo)) return BAD
        } else {
            val ck = read(5000)
            if (ck < 0) return BAD
            var sum = 0
            for (i in 0 until size) sum += block[i].toInt() and 0xFF
            if ((sum and 0xFF) != ck) return BAD
        }
        if (n + nc != 0xFF) return BAD
        blockNum = n
        blockLen = size
        anyBlock = true
        return BLOCK
    }

    companion object {
        const val SOH = 0x01; const val STX = 0x02; const val EOT = 0x04
        const val ACK = 0x06; const val NAK = 0x15; const val CAN = 0x18

        private const val BLOCK = 1
        private const val TIMEOUT = -1
        private const val BAD = -2
        private const val CANCELLED = -3
    }
}

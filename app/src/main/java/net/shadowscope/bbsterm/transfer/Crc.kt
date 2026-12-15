package net.shadowscope.bbsterm.transfer

/** CRC-16/XMODEM (poly 0x1021, init 0), as used by Xmodem, Ymodem and Zmodem. */
object Crc16 {
    private val table = IntArray(256) { i ->
        var c = i shl 8
        repeat(8) { c = if (c and 0x8000 != 0) (c shl 1) xor 0x1021 else c shl 1 }
        c and 0xFFFF
    }

    fun update(crc: Int, b: Int): Int = ((crc shl 8) xor table[((crc shr 8) xor b) and 0xFF]) and 0xFFFF

    fun of(data: ByteArray, off: Int = 0, len: Int = data.size): Int {
        var c = 0
        for (i in off until off + len) c = update(c, data[i].toInt() and 0xFF)
        return c
    }
}

/** CRC-32 (IEEE, reflected), as used by Zmodem's 32-bit frames. Start with [INIT]; send `crc.inv()`. */
object Crc32 {
    const val INIT = -1   // 0xFFFFFFFF
    private val table = IntArray(256) { i ->
        var c = i
        repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0xEDB88320.toInt() else c ushr 1 }
        c
    }

    fun update(crc: Int, b: Int): Int = table[(crc xor b) and 0xFF] xor (crc ushr 8)
}

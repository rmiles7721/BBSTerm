package net.shadowscope.bbsterm.transfer

/**
 * Spots the start of a Zmodem transfer in the terminal data, across packet
 * boundaries:
 *
 * * `*` ZDLE `B00` — ZRQINIT: the BBS is about to **send** (a download);
 * * `*` ZDLE `B01` — ZRINIT: the BBS is ready to **receive** (an upload).
 */
class ZmodemDetector {
    enum class Kind { DOWNLOAD, UPLOAD }

    private var matched = 0
    /** What the last successful [scan] found. */
    var kind = Kind.DOWNLOAD; private set

    /**
     * Returns the index in [data] just past the end of the pattern, or -1.
     * Bytes before the pattern belong to the screen.
     */
    fun scan(data: ByteArray, len: Int = data.size): Int {
        for (i in 0 until len) {
            val b = data[i].toInt() and 0xFF
            if (matched == PREFIX.size) {
                matched = 0
                when (b) {
                    '0'.code -> { kind = Kind.DOWNLOAD; return i + 1 }
                    '1'.code -> { kind = Kind.UPLOAD; return i + 1 }
                }
            }
            matched = when {
                b == PREFIX[matched] -> matched + 1
                b == PREFIX[0] -> 1
                else -> 0
            }
        }
        return -1
    }

    fun reset() { matched = 0 }

    companion object {
        /** "*" ZDLE "B0" then the frame type's second hex digit.  One ZPAD is enough. */
        private val PREFIX = intArrayOf('*'.code, 0x18, 'B'.code, '0'.code)
        const val LENGTH = 5
    }
}

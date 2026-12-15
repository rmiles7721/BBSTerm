package net.shadowscope.bbsterm.transfer

/**
 * Bytes from the connection on their way to a running file transfer.
 * The network reader [feed]s it; the transfer thread reads one byte at a time
 * with a timeout.
 */
class ByteQueue {
    private val lock = Object()
    private val chunks = ArrayDeque<ByteArray>()
    private var pos = 0
    private var closed = false
    private var interrupted = false

    fun feed(b: ByteArray) {
        if (b.isEmpty()) return
        synchronized(lock) { chunks.addLast(b); lock.notifyAll() }
    }

    /** The connection is gone. */
    fun close() = synchronized(lock) { closed = true; lock.notifyAll() }

    /** Wake the reader (used to cancel). */
    fun interrupt() = synchronized(lock) { interrupted = true; lock.notifyAll() }

    /** Next byte (0..255), or [TIMEOUT], [CLOSED], [INTERRUPTED]. */
    fun read(timeoutMs: Long): Int = take(timeoutMs, remove = true)

    /** Like [read] but leaves the byte in the queue. */
    fun peek(timeoutMs: Long): Int = take(timeoutMs, remove = false)

    private fun take(timeoutMs: Long, remove: Boolean): Int = synchronized(lock) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (interrupted) return INTERRUPTED
            val head = chunks.firstOrNull()
            if (head != null) {
                val b = head[pos].toInt() and 0xFF
                if (remove && ++pos >= head.size) { chunks.removeFirst(); pos = 0 }
                return b
            }
            if (closed) return CLOSED
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return TIMEOUT
            lock.wait(left)
        }
        @Suppress("UNREACHABLE_CODE") TIMEOUT
    }

    /** Something is waiting to be read. */
    fun available(): Boolean = synchronized(lock) { chunks.isNotEmpty() || interrupted }

    /** Throw away whatever has arrived. */
    fun purge() = synchronized(lock) { chunks.clear(); pos = 0 }

    /** Everything not yet read (handed back to the terminal when a transfer ends). */
    fun drain(): ByteArray = synchronized(lock) {
        val out = java.io.ByteArrayOutputStream()
        chunks.firstOrNull()?.let { out.write(it, pos, it.size - pos); chunks.removeFirst() }
        chunks.forEach { out.write(it) }
        chunks.clear(); pos = 0
        out.toByteArray()
    }

    companion object {
        const val TIMEOUT = -1
        const val CLOSED = -2
        const val INTERRUPTED = -3
    }
}

package net.shadowscope.bbsterm.net

import java.io.ByteArrayOutputStream

/**
 * Telnet protocol layer (RFC 854) with the options a BBS cares about:
 * BINARY (0), ECHO (1), SUPPRESS-GO-AHEAD (3), TERMINAL-TYPE (24) and
 * NAWS window size (31).  Everything else is politely refused.
 *
 * Pure logic, no sockets: [receive] strips telnet commands out of incoming
 * bytes and returns the data; replies to send go through [sendRaw].
 * [encode] escapes outgoing user data.
 */
class Telnet(
    var terminalType: String,
    var cols: Int,
    var rows: Int,
    private val sendRaw: (ByteArray) -> Unit,
) {
    private enum class St { DATA, IAC, WILL, WONT, DO, DONT, SB, SB_IAC, CR }

    private var st = St.DATA
    private val sb = ByteArrayOutputStream()

    // option states: what we agreed to do / what the server agreed to do
    private val usEnabled = BooleanArray(256)
    private val themEnabled = BooleanArray(256)
    // options we asked for and have not heard back about
    private val pendingWill = BooleanArray(256)
    private val pendingDo = BooleanArray(256)

    /** The server is echoing what we type. */
    val remoteEcho get() = themEnabled[ECHO]
    /** The server sends 8-bit clean data (agreed to BINARY). */
    val binaryIn get() = themEnabled[BINARY]
    /** We are sending 8-bit clean data (no CR NUL padding needed). */
    val binaryOut get() = usEnabled[BINARY]

    /** What to say right after connecting. */
    fun start() {
        val out = ByteArrayOutputStream()
        fun cmd(c: Int, o: Int) { out.write(IAC); out.write(c); out.write(o) }
        for (o in intArrayOf(TTYPE, NAWS, BINARY)) { cmd(WILL, o); pendingWill[o] = true }
        for (o in intArrayOf(SGA, BINARY)) { cmd(DO, o); pendingDo[o] = true }
        sendRaw(out.toByteArray())
    }

    fun setWindowSize(c: Int, r: Int) {
        cols = c; rows = r
        if (usEnabled[NAWS]) sendNaws()
    }

    private fun sendNaws() {
        val out = ByteArrayOutputStream()
        out.write(IAC); out.write(SB); out.write(NAWS)
        for (v in intArrayOf(cols shr 8, cols and 0xFF, rows shr 8, rows and 0xFF)) {
            out.write(v); if (v == IAC) out.write(IAC)
        }
        out.write(IAC); out.write(SE)
        sendRaw(out.toByteArray())
    }

    /** Strip telnet commands from [buf]; returns the plain data. */
    fun receive(buf: ByteArray, len: Int): ByteArray {
        val data = ByteArrayOutputStream(len)
        for (i in 0 until len) {
            val b = buf[i].toInt() and 0xFF
            when (st) {
                St.DATA -> when (b) {
                    IAC -> st = St.IAC
                    0x0D -> { data.write(b); if (!themEnabled[BINARY]) st = St.CR }
                    else -> data.write(b)
                }
                St.CR -> {   // CR NUL means bare CR; CR LF passes through
                    st = St.DATA
                    when (b) {
                        0 -> {}
                        IAC -> st = St.IAC
                        else -> data.write(b)
                    }
                }
                St.IAC -> {
                    st = St.DATA
                    when (b) {
                        IAC -> data.write(IAC)
                        WILL -> st = St.WILL
                        WONT -> st = St.WONT
                        DO -> st = St.DO
                        DONT -> st = St.DONT
                        SB -> { st = St.SB; sb.reset() }
                        else -> {}   // NOP, GA, AYT, etc.
                    }
                }
                St.WILL -> { st = St.DATA; onWill(b) }
                St.WONT -> { st = St.DATA; onWont(b) }
                St.DO -> { st = St.DATA; onDo(b) }
                St.DONT -> { st = St.DATA; onDont(b) }
                St.SB -> if (b == IAC) st = St.SB_IAC else if (sb.size() < 1024) sb.write(b)
                St.SB_IAC -> when (b) {
                    SE -> { st = St.DATA; onSubnegotiation(sb.toByteArray()) }
                    IAC -> { sb.write(IAC); st = St.SB }
                    else -> st = St.SB
                }
            }
        }
        return data.toByteArray()
    }

    private fun reply(c: Int, o: Int) = sendRaw(byteArrayOf(IAC.toByte(), c.toByte(), o.toByte()))

    private fun onWill(o: Int) {
        val accept = o == ECHO || o == SGA || o == BINARY
        if (pendingDo[o]) { pendingDo[o] = false; themEnabled[o] = accept; if (!accept) reply(DONT, o); return }
        if (accept) { if (!themEnabled[o]) { themEnabled[o] = true; reply(DO, o) } }
        else reply(DONT, o)
    }

    private fun onWont(o: Int) {
        if (pendingDo[o]) { pendingDo[o] = false; return }
        if (themEnabled[o]) { themEnabled[o] = false; reply(DONT, o) }
    }

    private fun onDo(o: Int) {
        when (o) {
            TTYPE, NAWS, SGA, BINARY -> {
                val asked = pendingWill[o]
                pendingWill[o] = false
                if (!usEnabled[o]) { usEnabled[o] = true; if (!asked) reply(WILL, o) }
                if (o == NAWS) sendNaws()
            }
            else -> { pendingWill[o] = false; reply(WONT, o) }
        }
    }

    private fun onDont(o: Int) {
        if (pendingWill[o]) { pendingWill[o] = false; return }
        if (usEnabled[o]) { usEnabled[o] = false; reply(WONT, o) }
    }

    private fun onSubnegotiation(d: ByteArray) {
        if (d.size >= 2 && (d[0].toInt() and 0xFF) == TTYPE && d[1].toInt() == 1 /* SEND */) {
            val out = ByteArrayOutputStream()
            out.write(IAC); out.write(SB); out.write(TTYPE); out.write(0 /* IS */)
            out.write(terminalType.toByteArray(Charsets.US_ASCII))
            out.write(IAC); out.write(SE)
            sendRaw(out.toByteArray())
        }
    }

    /** Escape user data for the wire: IAC doubled, CR padded when not binary. */
    fun encode(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size + 8)
        for (x in data) {
            val b = x.toInt() and 0xFF
            out.write(b)
            if (b == IAC) out.write(IAC)
            else if (b == 0x0D && !binaryOut) out.write(0)
        }
        return out.toByteArray()
    }

    companion object {
        const val IAC = 255; const val DONT = 254; const val DO = 253
        const val WONT = 252; const val WILL = 251; const val SB = 250; const val SE = 240
        const val BINARY = 0; const val ECHO = 1; const val SGA = 3
        const val TTYPE = 24; const val NAWS = 31
    }
}

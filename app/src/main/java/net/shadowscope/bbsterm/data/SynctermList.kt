package net.shadowscope.bbsterm.data

/**
 * Reads and writes SyncTERM's dialing directory format (syncterm.lst), which
 * is also what the Telnet BBS Guide publishes its list in:
 *
 *   [Board name]
 *   	ConnectionType=Telnet
 *   	Address=bbs.example.com
 *   	Port=23
 *   	ScreenMode=80x25
 *
 * Only the fields this app uses are read; unknown keys are ignored.
 * Exports never include passwords.
 */
object SynctermList {
    data class Imported(val entry: Entry, val password: String?)

    fun parse(text: String): List<Imported> {
        val result = mutableListOf<Imported>()
        var name: String? = null
        var kv = mutableMapOf<String, String>()

        fun flush() {
            val n = name ?: return
            val type = kv["connectiontype"]?.lowercase() ?: "telnet"
            val protocol = when (type) {
                "telnet", "telnets" -> Entry.Protocol.TELNET
                "raw" -> Entry.Protocol.RAW
                "ssh", "sshna" -> Entry.Protocol.SSH     // sshna: SSH without a login
                else -> null       // RLogin, modem, shell: not supported yet
            }
            val addr = kv["address"]?.trim().orEmpty()
            if (protocol != null && addr.isNotEmpty()) {
                var host = addr
                var port = kv["port"]?.trim()?.toIntOrNull()
                // some lists put host:port in Address
                val m = Regex("^([^:\\s]+):(\\d+)$").find(addr)
                if (m != null) { host = m.groupValues[1]; if (port == null) port = m.groupValues[2].toInt() }
                val (c, r) = screenMode(kv["screenmode"])
                result += Imported(
                    Entry(
                        name = n.trim(),
                        host = host,
                        port = port ?: protocol.defaultPort,
                        protocol = protocol,
                        cols = c, rows = r,
                        username = kv["username"].orEmpty(),
                    ),
                    kv["password"]?.takeIf { it.isNotEmpty() },
                )
            }
            name = null; kv = mutableMapOf()
        }

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith(";") || line.startsWith("#")) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                flush()
                name = line.substring(1, line.length - 1)
                continue
            }
            val eq = line.indexOf('=')
            if (eq > 0 && name != null) kv[line.substring(0, eq).trim().lowercase()] = line.substring(eq + 1).trim()
        }
        flush()
        return result
    }

    /** "80x25", "132x37", "C64", "40x25" ... -> cols, rows. */
    fun screenMode(s: String?): Pair<Int, Int> {
        if (s == null) return 80 to 25
        Regex("(\\d{2,3})\\s*x\\s*(\\d{2,3})").find(s)?.let {
            return it.groupValues[1].toInt().coerceIn(20, 255) to it.groupValues[2].toInt().coerceIn(10, 100)
        }
        val l = s.lowercase()
        return if (l.startsWith("c64") || l.contains("40col") || l.contains("40 col") || l.startsWith("atari") && !l.contains("80")) 40 to 25 else 80 to 25
    }

    fun write(entries: List<Entry>): String = buildString {
        for (e in entries) {
            append('[').append(e.name.replace("[", "(").replace("]", ")")).append("]\r\n")
            append("\tConnectionType=").append(when (e.protocol) {
                Entry.Protocol.TELNET -> "Telnet"
                Entry.Protocol.SSH -> "SSH"
                Entry.Protocol.RAW -> "Raw"
            }).append("\r\n")
            append("\tAddress=").append(e.host).append("\r\n")
            append("\tPort=").append(e.port).append("\r\n")
            append("\tScreenMode=").append(e.cols).append('x').append(e.rows).append("\r\n")
            if (e.username.isNotEmpty()) append("\tUserName=").append(e.username).append("\r\n")
            append("\r\n")
        }
    }
}

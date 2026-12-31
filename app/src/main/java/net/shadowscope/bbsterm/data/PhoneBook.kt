package net.shadowscope.bbsterm.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** One phone book entry.  The password itself is never kept here; see [SecretStore]. */
data class Entry(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val host: String = "",
    val port: Int = 23,
    val protocol: Protocol = Protocol.TELNET,
    val cols: Int = 80,
    val rows: Int = 25,
    val encoding: Encoding = Encoding.CP437,
    val backspace: Backspace = Backspace.CTRL_H,
    val terminalType: String = "ANSI",
    val username: String = "",
    val notes: String = "",
    val lastConnected: Long = 0,
    val calls: Int = 0,
) {
    enum class Protocol(val label: String, val defaultPort: Int) { TELNET("Telnet", 23), SSH("SSH", 22), RAW("Raw TCP", 23) }
    enum class Encoding(val label: String) { CP437("CP437"), UTF8("UTF-8") }
    enum class Backspace(val label: String, val code: Byte) { CTRL_H("^H", 8), DEL("DEL", 127) }

    fun toJson() = JSONObject().apply {
        put("id", id); put("name", name); put("host", host); put("port", port)
        put("protocol", protocol.name); put("cols", cols); put("rows", rows)
        put("encoding", encoding.name); put("backspace", backspace.name)
        put("terminalType", terminalType); put("username", username); put("notes", notes)
        put("lastConnected", lastConnected); put("calls", calls)
    }

    companion object {
        fun fromJson(o: JSONObject) = Entry(
            id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
            name = o.optString("name"),
            host = o.optString("host"),
            port = o.optInt("port", 23),
            protocol = enumOr(o.optString("protocol"), Protocol.TELNET),
            cols = o.optInt("cols", 80).coerceIn(20, 255),
            rows = o.optInt("rows", 25).coerceIn(10, 100),
            encoding = enumOr(o.optString("encoding"), Encoding.CP437),
            backspace = enumOr(o.optString("backspace"), Backspace.CTRL_H),
            terminalType = o.optString("terminalType", "ANSI"),
            username = o.optString("username"),
            notes = o.optString("notes"),
            lastConnected = o.optLong("lastConnected"),
            calls = o.optInt("calls"),
        )

        inline fun <reified T : Enum<T>> enumOr(s: String, def: T): T =
            enumValues<T>().firstOrNull { it.name == s } ?: def
    }
}

/** The phone book, stored as JSON in the app's private files. */
class PhoneBook(context: Context) {
    private val file = File(context.filesDir, "phonebook.json")
    private val secrets = SecretStore(context)

    fun load(): List<Entry> = try {
        if (!file.exists()) emptyList() else {
            val a = JSONArray(file.readText())
            (0 until a.length()).map { Entry.fromJson(a.getJSONObject(it)) }
        }
    } catch (_: Exception) { emptyList() }

    fun save(entries: List<Entry>) {
        val a = JSONArray()
        entries.forEach { a.put(it.toJson()) }
        val tmp = File(file.path + ".tmp")
        tmp.writeText(a.toString(1))
        tmp.renameTo(file)
    }

    fun password(id: String): String? = secrets.get("pw.$id")
    fun setPassword(id: String, pw: String?) = secrets.put("pw.$id", pw)
}

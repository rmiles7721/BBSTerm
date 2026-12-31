package net.shadowscope.bbsterm.data

import android.content.Context
import net.shadowscope.bbsterm.net.HostKeyStore

/** The SSH host keys of the boards called so far (public keys, so not encrypted). */
class HostKeys(context: Context) : HostKeyStore {
    private val prefs = context.getSharedPreferences("ssh-host-keys", Context.MODE_PRIVATE)
    override fun get(host: String, port: Int): String? = prefs.getString("${host.lowercase()}:$port", null)
    override fun put(host: String, port: Int, key: String) = prefs.edit().putString("${host.lowercase()}:$port", key).apply()
}

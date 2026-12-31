package net.shadowscope.bbsterm.net

import com.trilead.ssh2.Connection
import com.trilead.ssh2.ConnectionMonitor
import com.trilead.ssh2.InteractiveCallback
import com.trilead.ssh2.ProxyData
import com.trilead.ssh2.ServerHostKeyVerifier
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Base64

/** Remembers each board's SSH host key ("ssh-rsa AAAA..."), so a changed one is noticed. */
interface HostKeyStore {
    fun get(host: String, port: Int): String?
    fun put(host: String, port: Int, key: String)

    /** Forgets everything when the app closes; used until the UI sets the real one. */
    class InMemory : HostKeyStore {
        private val keys = java.util.concurrent.ConcurrentHashMap<String, String>()
        override fun get(host: String, port: Int) = keys["$host:$port"]
        override fun put(host: String, port: Int, key: String) { keys["$host:$port"] = key }
    }
}

/** Something only the user can answer while an SSH connection is being made. */
sealed interface SshQuestion {
    /** Answer: the text typed. */
    data class Password(val prompt: String, val hidden: Boolean, val retry: Boolean) : SshQuestion
    /** Answer: anything = carry on and remember the new key. */
    data class KeyChanged(val fingerprint: String) : SshQuestion
}

/** The user backed out of a question. */
class SshCancelled : IOException("Cancelled")

/**
 * One SSH connection with a shell on it: key exchange, host key check, login.
 * Many boards let any SSH user in and ask for the BBS login afterwards; others
 * log the caller on with the SSH user name and password.  Both work here.
 *
 * [ask] blocks until the user answers and returns null when they cancel.
 */
class SshLink(
    private val host: String,
    private val port: Int,
    user: String,
    private val savedPassword: String?,
    private val terminalType: String,
    private val cols: Int,
    private val rows: Int,
    private val keys: HostKeyStore,
    private val openSocket: () -> Socket,
    private val ask: (SshQuestion) -> String?,
) {
    private val userGiven = user.isNotBlank()
    private val user = user.ifBlank { DEFAULT_USER }
    @Volatile private var conn: Connection? = null
    @Volatile private var closedBy: Throwable? = null

    lateinit var input: InputStream; private set
    lateinit var output: OutputStream; private set

    /** After [input] ended: the network failure that ended it, or null when the BBS hung up. */
    val lost: Throwable? get() = generateSequence(closedBy) { it.cause }
        .firstOrNull { it is SocketException || it is SocketTimeoutException }

    fun open() {
        val c = connectChecked()
        login(c)
        val shell = c.openSession()
        shell.requestPTY(terminalType, cols, rows, 0, 0, null)
        shell.startShell()
        input = shell.stdout
        output = shell.stdin
    }

    /** Stops the library's threads.  The caller closes the socket itself. */
    fun close() { conn?.close() }

    /** Connects; when the board's key isn't the one we know, asks and connects again. */
    private fun connectChecked(): Connection {
        while (true) {
            val known = keys.get(host, port)
            var seen: String? = null
            var changed = false
            val c = Connection(host, port)
            conn = c
            closedBy = null
            c.setProxyData(ProxyData { _, _, _ -> openSocket() })
            c.addConnectionMonitor(ConnectionMonitor { closedBy = it })
            c.setClient2ServerCiphers(CIPHERS); c.setServer2ClientCiphers(CIPHERS)
            // ask for the kind of key we know, so a board that has several isn't taken for a different one
            known?.substringBefore(' ')?.let { type ->
                val (same, other) = Connection.getAvailableServerHostKeyAlgorithms().partition { keyType(it) == type }
                if (same.isNotEmpty()) c.setServerHostKeyAlgorithms((same + other).toTypedArray())
            }
            val verifier = ServerHostKeyVerifier { _, _, algorithm, key ->
                val k = keyType(algorithm) + " " + Base64.getEncoder().encodeToString(key)
                seen = k
                changed = known != null && known != k
                !changed
            }
            try {
                c.connect(verifier, CONNECT_MS, KEX_MS)
            } catch (e: IOException) {
                c.close()
                val s = seen
                if (!changed || s == null) throw e
                ask(SshQuestion.KeyChanged(fingerprint(s))) ?: throw SshCancelled()
                keys.put(host, port, s)
                continue
            }
            // only now has the board proved that the key is its own
            if (known == null) seen?.let { keys.put(host, port, it) }
            return c
        }
    }

    private fun login(c: Connection) {
        if (c.authenticateWithNone(user)) return
        var saved = savedPassword?.takeIf { it.isNotEmpty() }
        var retry = false
        fun answer(prompt: String, hidden: Boolean): String {
            if (hidden) saved?.let { saved = null; return it }
            return ask(SshQuestion.Password(prompt, hidden, retry)) ?: throw SshCancelled()
        }
        repeat(LOGIN_TRIES) {
            val ok = when {
                c.isAuthMethodAvailable(user, "password") -> c.authenticateWithPassword(user, answer("Password for $user", true))
                c.isAuthMethodAvailable(user, "keyboard-interactive") ->
                    try {
                        c.authenticateWithKeyboardInteractive(user, InteractiveCallback { _, _, n, prompt, echo ->
                            Array(n) { answer(prompt[it].trim().trimEnd(':').ifBlank { "Password for $user" }, !echo[it]) }
                        })
                    } catch (e: IOException) {
                        throw generateSequence<Throwable>(e) { it.cause }.firstOrNull { it is SshCancelled } ?: e
                    }
                else -> throw IOException("the BBS doesn't accept passwords over SSH")
            }
            if (ok) return
            retry = true
        }
        throw IOException(
            if (userGiven) "the BBS refused the SSH user name or password"
            else "the BBS needs an SSH user name; add one to this phone book entry")
    }

    companion object {
        /** Sent when the entry has no user name: SSH can't connect without one. */
        const val DEFAULT_USER = "bbs"
        private const val CONNECT_MS = 20_000
        private const val KEX_MS = 45_000
        private const val LOGIN_TRIES = 3

        /** The library offers ChaCha20 always, but Android has it only from version 9. */
        private val CIPHERS: Array<String> by lazy {
            val chacha = try { javax.crypto.Cipher.getInstance("ChaCha20"); true } catch (_: java.security.GeneralSecurityException) { false }
            Connection.getAvailableCiphers().filter { chacha || !it.startsWith("chacha20") }.toTypedArray()
        }

        /** rsa-sha2-256 and rsa-sha2-512 are ways to sign with an ssh-rsa key, not kinds of key. */
        private fun keyType(algorithm: String) = if (algorithm.startsWith("rsa-sha2-")) "ssh-rsa" else algorithm

        /** The way OpenSSH shows a key: SHA256:base64 without padding. */
        fun fingerprint(key: String): String {
            val raw = Base64.getDecoder().decode(key.substringAfter(' '))
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(raw))
        }
    }
}

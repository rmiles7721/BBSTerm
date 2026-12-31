package net.shadowscope.bbsterm

import net.shadowscope.bbsterm.data.Entry
import net.shadowscope.bbsterm.net.HostKeyStore
import net.shadowscope.bbsterm.net.Session
import net.shadowscope.bbsterm.net.SshQuestion
import org.apache.sshd.common.NamedFactory
import org.apache.sshd.common.kex.BuiltinDHFactories
import org.apache.sshd.common.cipher.BuiltinCiphers
import org.apache.sshd.common.mac.BuiltinMacs
import org.apache.sshd.common.signature.BuiltinSignatures
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.ServerBuilder
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.UserAuthNoneFactory
import org.apache.sshd.server.auth.keyboard.UserAuthKeyboardInteractiveFactory
import org.apache.sshd.server.auth.password.UserAuthPasswordFactory
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Whole sessions against an SSH server on localhost. */
class SshTest {
    private val servers = mutableListOf<SshServer>()
    private val sessions = mutableListOf<Session>()
    private val shells = CopyOnWriteArrayList<Shell>()

    @After fun tearDown() { sessions.forEach { it.disconnect() }; servers.forEach { it.stop(true) } }

    /** Draws a welcome, sends every byte value back that it gets, and hangs up on "bye". */
    private inner class Shell : Command {
        lateinit var input: InputStream; lateinit var output: OutputStream; lateinit var exit: ExitCallback
        lateinit var env: Map<String, String>; var user = ""
        override fun setInputStream(i: InputStream) { input = i }
        override fun setOutputStream(o: OutputStream) { output = o }
        override fun setErrorStream(e: OutputStream) {}
        override fun setExitCallback(c: ExitCallback) { exit = c }
        override fun start(channel: ChannelSession, e: Environment) {
            env = e.env.toMap(); user = channel.session.username
            shells += this
            thread(isDaemon = true) {
                output.write("\u001b[2J\u001b[1;1H\u001b[1;36mWelcome\u001b[0m \u00c4\r\n".toByteArray(Charsets.ISO_8859_1)); output.flush()
                val buf = ByteArray(1024); val got = StringBuilder()
                while (true) {
                    val n = try { input.read(buf) } catch (_: Exception) { -1 }
                    if (n < 0) break
                    got.append(String(buf, 0, n, Charsets.ISO_8859_1))
                    output.write(buf, 0, n); output.flush()
                    if (got.contains("bye")) { exit.onExit(0); break }
                }
            }
        }
        override fun destroy(channel: ChannelSession) {}
    }

    private fun rsa(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private fun ec(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()

    private fun server(vararg keys: KeyPair = arrayOf(rsa()), port: Int = 0, setup: SshServer.() -> Unit): SshServer =
        SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"; this.port = port
            keyPairProvider = KeyPairProvider.wrap(*keys)
            setShellFactory { Shell() }
            setPasswordAuthenticator { u, p, _ -> u == "sysop" && p == "right" }
            setup()
            start()
            servers += this
        }

    private fun call(srv: SshServer, user: String = "sysop", pw: String? = "right", store: HostKeyStore = HostKeyStore.InMemory()): Session =
        Session(Entry(host = "127.0.0.1", port = srv.port, protocol = Entry.Protocol.SSH, username = user, cols = 80, rows = 50), pw)
            .also { it.hostKeys = store; sessions += it; it.connect() }

    private fun await(what: String, test: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (!test()) { if (System.currentTimeMillis() > end) throw AssertionError("timed out: $what"); Thread.sleep(10) }
    }
    private fun Session.row(n: Int) = synchronized(screen) { screen.rowText(n) }
    private fun Session.awaitWelcome() = await("welcome (${statusMessage})") {
        if (state == Session.State.DISCONNECTED) throw AssertionError(statusMessage)
        row(0).startsWith("Welcome")
    }

    @Test fun savedPasswordDrawsTypesAndHangsUp() {
        val s = call(server { userAuthFactories = listOf(UserAuthPasswordFactory.INSTANCE) })
        s.awaitWelcome()
        assertEquals("Welcome ─", s.row(0))             // CP437 bytes arrive untouched
        assertEquals("ANSI", shells[0].env["TERM"])
        assertEquals("80", shells[0].env["COLUMNS"]); assertEquals("50", shells[0].env["LINES"])
        s.sendText("bye\n")
        await("hang-up") { s.state == Session.State.DISCONNECTED }
        assertTrue(s.hungUpByRemote)
        assertEquals("Disconnected by remote host", s.statusMessage)
    }

    /** PB-X and others let every SSH caller in; no password may be asked for or needed. */
    @Test fun openServerNeedsNoUserOrPassword() {
        val s = call(server { userAuthFactories = listOf(UserAuthNoneFactory.INSTANCE) }, user = "", pw = null)
        s.awaitWelcome()
        assertEquals("bbs", shells[0].user)
        assertNull(s.question)
    }

    @Test fun asksWhenNoPasswordIsSavedAndAgainWhenItIsWrong() {
        val s = call(server { userAuthFactories = listOf(UserAuthPasswordFactory.INSTANCE) }, pw = null)
        await("question") { s.question != null }
        assertEquals(SshQuestion.Password("Password for sysop", hidden = true, retry = false), s.question)
        s.answer("wrong")
        await("second question") { s.question != null }
        assertTrue((s.question as SshQuestion.Password).retry)
        s.answer("right")
        s.awaitWelcome()
    }

    @Test fun keyboardInteractive() {
        val s = call(server { userAuthFactories = listOf(UserAuthKeyboardInteractiveFactory.INSTANCE) })
        s.awaitWelcome()
    }

    @Test fun cancellingTheQuestionDisconnects() {
        for (kind in listOf(UserAuthPasswordFactory.INSTANCE, UserAuthKeyboardInteractiveFactory.INSTANCE)) {
            val s = call(server { userAuthFactories = listOf(kind) }, pw = null)
            await("question") { s.question != null }
            s.answer(null)
            await("disconnected") { s.state == Session.State.DISCONNECTED }
            assertEquals("Disconnected", s.statusMessage)
            assertFalse(s.hungUpByRemote)
        }
    }

    @Test fun hangingUpWhileAskedDoesNotHang() {
        val s = call(server { userAuthFactories = listOf(UserAuthPasswordFactory.INSTANCE) }, pw = null)
        await("question") { s.question != null }
        s.disconnect()
        await("disconnected") { s.state == Session.State.DISCONNECTED }
        assertTrue(s.hungUpByUser); assertNull(s.question)
    }

    @Test fun refusedLoginSaysSo() {
        val s = call(server { userAuthFactories = listOf(UserAuthPasswordFactory.INSTANCE) }, user = "nobody", pw = "x")
        repeat(2) { await("question") { s.question != null }; s.answer("y") }
        await("disconnected") { s.state == Session.State.DISCONNECTED }
        assertEquals("Could not connect: the BBS refused the SSH user name or password", s.statusMessage)
    }

    @Test fun changedHostKeyIsAskedAboutOnce() {
        val store = HostKeyStore.InMemory()
        val open: SshServer.() -> Unit = { userAuthFactories = listOf(UserAuthNoneFactory.INSTANCE) }
        val first = server(setup = open)
        val port = first.port
        call(first, store = store).run { awaitWelcome(); disconnect() }
        call(first, store = store).run { awaitWelcome(); assertNull(question); disconnect() }
        val old = store.get("127.0.0.1", port)
        first.stop(true)

        val second = server(port = port, setup = open)
        val no = call(second, store = store)
        await("key question") { no.question is SshQuestion.KeyChanged }
        no.answer(null)
        await("disconnected") { no.state == Session.State.DISCONNECTED }
        assertEquals(old, store.get("127.0.0.1", port))

        val yes = call(second, store = store)
        await("key question") { yes.question is SshQuestion.KeyChanged }
        assertTrue((yes.question as SshQuestion.KeyChanged).fingerprint.startsWith("SHA256:"))
        yes.answer("")
        yes.awaitWelcome(); yes.disconnect()
        call(second, store = store).run { awaitWelcome(); assertNull(question) }
    }

    /** A board that gains a second, preferred kind of key is still the same board. */
    @Test fun extraKeyTypeIsNotAChange() {
        val store = HostKeyStore.InMemory(); val key = rsa()
        val open: SshServer.() -> Unit = { userAuthFactories = listOf(UserAuthNoneFactory.INSTANCE) }
        val first = server(key, setup = open); val port = first.port
        call(first, store = store).run { awaitWelcome(); disconnect() }
        first.stop(true)
        val s = call(server(ec(), key, port = port, setup = open), store = store)
        s.awaitWelcome()
        assertNull(s.question)
    }

    /** What Mystic's and Synchronet's older SSH library offers. */
    @Test fun oldAlgorithms() {
        val s = call(server {
            userAuthFactories = listOf(UserAuthPasswordFactory.INSTANCE)
            keyExchangeFactories = NamedFactory.setUpTransformedFactories(false, listOf(BuiltinDHFactories.dhg14), ServerBuilder.DH2KEX)
            cipherFactories = listOf(BuiltinCiphers.aes128cbc)
            macFactories = listOf(BuiltinMacs.hmacsha1)
            signatureFactories = listOf(BuiltinSignatures.rsa)
        })
        s.awaitWelcome()
    }

    @Test fun droppedNetworkIsNotAHangUp() {
        val srv = server { userAuthFactories = listOf(UserAuthNoneFactory.INSTANCE) }
        // a relay in between that resets the connection
        val relay = java.net.ServerSocket(0)
        var near: java.net.Socket? = null
        thread(isDaemon = true) {
            val a = relay.accept(); near = a
            val b = java.net.Socket("127.0.0.1", srv.port)
            thread(isDaemon = true) { try { b.getInputStream().copyTo(a.getOutputStream()) } catch (_: Exception) {} }
            try { a.getInputStream().copyTo(b.getOutputStream()) } catch (_: Exception) {}
        }
        val s = Session(Entry(host = "127.0.0.1", port = relay.localPort, protocol = Entry.Protocol.SSH), null)
        sessions += s; s.connect(); s.awaitWelcome()
        assertNotNull(near); near!!.setSoLinger(true, 0); near!!.close()
        await("disconnected") { s.state == Session.State.DISCONNECTED }
        assertFalse(s.hungUpByRemote)
        assertTrue(s.statusMessage, s.statusMessage.startsWith("Connection lost"))
        relay.close()
    }

    @Test fun manyBytesArriveInOrder() {
        val s = call(server { userAuthFactories = listOf(UserAuthNoneFactory.INSTANCE) })
        s.awaitWelcome()
        repeat(3000) { s.sendText("0123456789") }      // more than one SSH window each way
        s.sendText("\r\u001b[2J\u001b[1;1Hend")
        await("echo") { s.row(0) == "end" }
        assertEquals(Session.State.CONNECTED, s.state)
    }
}

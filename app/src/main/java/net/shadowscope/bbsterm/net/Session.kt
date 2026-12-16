package net.shadowscope.bbsterm.net

import net.shadowscope.bbsterm.audio.SyncTermApc
import net.shadowscope.bbsterm.audio.TermCache
import net.shadowscope.bbsterm.data.Entry
import net.shadowscope.bbsterm.terminal.AnsiParser
import net.shadowscope.bbsterm.terminal.Cp437
import net.shadowscope.bbsterm.terminal.KImage
import net.shadowscope.bbsterm.terminal.KittyGraphics
import net.shadowscope.bbsterm.terminal.Screen
import net.shadowscope.bbsterm.transfer.DownloadSink
import net.shadowscope.bbsterm.transfer.Transfer
import net.shadowscope.bbsterm.transfer.UploadFile
import net.shadowscope.bbsterm.transfer.XmodemSender
import net.shadowscope.bbsterm.transfer.ZmodemSender
import net.shadowscope.bbsterm.transfer.XmodemReceiver
import net.shadowscope.bbsterm.transfer.ZmodemDetector
import net.shadowscope.bbsterm.transfer.ZmodemReceiver
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * One connection to one BBS: socket -> telnet -> ANSI parser -> screen.
 * Reading runs on its own thread; writing goes through a single-thread
 * executor so the UI thread never touches the network.
 */
class Session(val entry: Entry, private val password: String?) {
    enum class State { CONNECTING, CONNECTED, DISCONNECTED }

    @Volatile var state = State.CONNECTING; private set
    @Volatile var statusMessage = "Connecting to ${entry.host}:${entry.port}…"; private set

    val screen = Screen(entry.cols, entry.rows)

    /** Called (from any thread) when the screen or the state changes. */
    @Volatile var onChange: () -> Unit = {}
    @Volatile var onBell: () -> Unit = {}
    /** Called (from any thread) when connecting / connected / disconnected changes. */
    @Volatile var onStateChange: () -> Unit = {}

    /** Extra state listeners (the background service uses this). */
    private val stateListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    fun addStateListener(l: () -> Unit) { stateListeners += l }
    fun removeStateListener(l: () -> Unit) { stateListeners -= l }
    private fun fireState() { onStateChange(); stateListeners.forEach { it() } }

    /** True when the user hung up (as opposed to the BBS or network dropping). */
    val hungUpByUser get() = closing

    /** True when the BBS ended the call itself (logoff), not a dropped connection. */
    @Volatile var hungUpByRemote = false; private set

    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "bbs-writer").apply { isDaemon = true } }
    private var socket: Socket? = null
    private var out: OutputStream? = null
    private var telnet: Telnet? = null

    // ---- sound -------------------------------------------------------------------
    /** Play SyncTERM sound and ANSI music (set from the settings). */
    @Volatile var soundEnabled = true
    /**
     * Folder for the per-BBS SyncTERM file cache, and for temporary files while
     * decoding.  Set by the UI before [connect]; without it the cache and sound
     * files are off (ANSI music still plays).
     */
    @Volatile var cacheRoot: java.io.File? = null
    @Volatile var tempDir: java.io.File? = null
    private val apc: SyncTermApc by lazy {
        SyncTermApc(
            cache = cacheRoot?.let { TermCache.forHost(it, entry.host, entry.port) },
            respond = { sendRaw(it) },
            soundOn = { soundEnabled },
            tmpDir = tempDir,
            opusSupported = android.os.Build.VERSION.SDK_INT >= 29,   // Ogg Opus extractor: Android 10+
        )
    }

    /** Kitty graphics pictures (APC "G" strings), drawn over the text by TerminalView. */
    private val kitty = KittyGraphics(screen, respond = { sendRaw(it) }, decodePng = { decodePng(it) })

    val parser = AnsiParser(
        screen,
        utf8 = entry.encoding == Entry.Encoding.UTF8,
        respond = { sendRaw(it) },
        onBell = { onBell() },
        onMusic = { apc.music(it) },
        onApc = { b, n ->
            when {
                n > 0 && b[0] == 'G'.code.toByte() -> kitty.handle(b, n)                      // Kitty graphics
                n > 1 && b[0] == 'A'.code.toByte() && b[1] != ';'.code.toByte() -> apc.tap(b, n)   // TAP sound
                else -> apc.handle(b, n)                                                      // SyncTERM:
            }
        },
        onResize = { c, r -> resizeScreen(c, r) },
    )

    /** The BBS switched the screen size (e.g. 40 -> 80 columns for a door and back).
     *  Called with the screen locked (from the parser).  Clears the screen like a
     *  real mode change and tells the UI.  The BBS is NOT sent a telnet window-size
     *  update: it asked for the switch itself, and Mystic would otherwise take the
     *  80 as the caller's real size, skip the "back to 40" after the door and keep
     *  sending 80-column screens. */
    private fun resizeScreen(c: Int, r: Int) {
        if (!followModeSwitches) return
        if (c == screen.cols && r == screen.rows) return
        screen.resize(c, r)
        fireState()
    }

    /** Obey the BBS's screen-size switches (setting). */
    @Volatile var followModeSwitches = true

    fun connect() {
        thread(name = "bbs-reader", isDaemon = true) { run() }
    }

    private fun run() {
        var input: InputStream? = null
        try {
            val s = Socket()
            s.tcpNoDelay = true
            s.keepAlive = true
            s.connect(InetSocketAddress(entry.host, entry.port), 20_000)
            socket = s
            out = s.getOutputStream()
            input = s.getInputStream()
            if (entry.protocol == Entry.Protocol.TELNET) {
                telnet = Telnet(entry.terminalType.ifBlank { "ANSI" }, entry.cols, entry.rows) { writeNow(it) }
                    .also { it.start() }
            }
            state = State.CONNECTED
            statusMessage = "Connected"
            onChange(); fireState()
            val buf = ByteArray(16384)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                val t = telnet
                val data = if (t != null) t.receive(buf, n) else buf.copyOf(n)
                if (data.isNotEmpty()) deliver(data)
            }
            statusMessage = "Disconnected by remote host"
            if (!closing) hungUpByRemote = true
        } catch (e: Exception) {
            statusMessage = if (state == State.CONNECTING) "Could not connect: ${e.message ?: e.javaClass.simpleName}"
                            else if (closing) "Disconnected" else "Connection lost: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            transfer?.input?.close()
            uploadPending = false
            state = State.DISCONNECTED
            try { socket?.close() } catch (_: Exception) {}
            try { apc.close() } catch (_: Exception) {}
            writer.shutdown()
            onChange(); fireState()
        }
    }

    @Volatile private var closing = false

    fun disconnect() {
        closing = true
        statusMessage = "Disconnected"
        thread(isDaemon = true) { try { socket?.close() } catch (_: Exception) {} }
    }

    /** Raw bytes to the wire (already telnet-encoded or telnet replies). */
    private fun writeNow(b: ByteArray) {
        try { out?.write(b); out?.flush() } catch (_: Exception) {}
    }

    /** Terminal replies (cursor position reports etc.) */
    private fun sendRaw(b: ByteArray) = send(b)

    /** User data: telnet-escaped then written on the writer thread.  Ignored during a file transfer. */
    fun send(b: ByteArray) {
        if (transfer != null) return
        sendWire(b)
    }

    private fun sendWire(b: ByteArray) {
        if (state != State.CONNECTED || b.isEmpty()) return
        val data = telnet?.encode(b) ?: b
        try { writer.execute { writeNow(data) } } catch (_: Exception) {}
    }

    /** Typed text: Enter becomes CR, the rest is encoded for the BBS. */
    fun sendText(text: CharSequence) {
        val t = text.toString().replace("\r\n", "\r").replace('\n', '\r')
        send(if (entry.encoding == Entry.Encoding.UTF8) t.toByteArray(Charsets.UTF_8) else Cp437.encode(t))
    }

    // ---- file transfers ---------------------------------------------------------

    /** The transfer in progress, or null.  While set, incoming data goes to it, not the screen. */
    @Volatile var transfer: Transfer? = null; private set
    /** Where downloads are saved; set by the UI (it needs a Context).  No downloads until set. */
    @Volatile var downloadSink: (() -> DownloadSink)? = null
    /** Start Zmodem by itself: receive when the BBS begins sending, ask for files when it's ready to receive. */
    @Volatile var zmodemAutoStart = true
    /**
     * The BBS is ready to receive a Zmodem upload: the UI should ask for files and then
     * call [startUpload] or [cancelUploadRequest].  Called on the network thread.
     * Null = no UI to ask (the request is shown as text).
     */
    @Volatile var onUploadRequest: (() -> Unit)? = null
    /** Waiting for the user to pick files to upload; BBS data is held back meanwhile. */
    @Volatile var uploadPending = false; private set

    private val xferLock = Any()
    private val detector = ZmodemDetector()
    private val transferListeners = java.util.concurrent.CopyOnWriteArrayList<(Transfer) -> Unit>()
    /** Called (from any thread) when a transfer starts, progresses or ends. */
    fun addTransferListener(l: (Transfer) -> Unit) { transferListeners += l }
    fun removeTransferListener(l: (Transfer) -> Unit) { transferListeners -= l }
    private fun fireTransfer(t: Transfer) = transferListeners.forEach { it(t) }

    /** Data from the BBS: to the running transfer, or to the screen (watching for a Zmodem start). */
    private fun deliver(data: ByteArray) {
        var started: Transfer? = null
        var askUpload: (() -> Unit)? = null
        synchronized(xferLock) {
            val t = transfer
            if (t != null) { t.input.feed(data); return }
            if (uploadPending) {
                if (onUploadRequest != null) return     // the BBS repeats its ZRINIT while the user picks files
                uploadPending = false                   // the screen went away: show the BBS again
            }
            val end = if (zmodemAutoStart) detector.scan(data) else -1
            val kind = detector.kind
            val wanted = end >= 0 && when (kind) {
                ZmodemDetector.Kind.DOWNLOAD -> downloadSink != null
                ZmodemDetector.Kind.UPLOAD -> onUploadRequest != null
            }
            if (wanted) {
                // the screen gets what came before the Zmodem header ("rz" etc.)
                var before = (end - ZmodemDetector.LENGTH).coerceAtLeast(0)
                while (before > 0 && data[before - 1] == '*'.code.toByte()) before--
                if (before > 0) synchronized(screen) { parser.feed(data, 0, before) }
                if (kind == ZmodemDetector.Kind.DOWNLOAD) {
                    started = startReceiverLocked { sink, snd -> ZmodemReceiver(sink, snd, escape = zmodemEscapes()) }
                    started?.input?.feed(data.copyOfRange(end, data.size))
                } else {
                    uploadPending = true
                    askUpload = onUploadRequest
                }
            } else {
                synchronized(screen) { parser.feed(data) }
            }
        }
        onChange()
        started?.let { fireTransfer(it) }
        askUpload?.invoke()
    }

    /** The link isn't 8-bit clean when the telnet server refused BINARY: ask for control characters to be escaped. */
    private fun zmodemEscapes() = telnet?.binaryIn == false

    enum class Protocol(val label: String) { ZMODEM("Zmodem"), YMODEM("Ymodem"), YMODEM_G("Ymodem-G"), XMODEM("Xmodem") }

    /** Start receiving with [protocol] (after starting the download on the BBS).  Returns false if one is running. */
    fun startDownload(protocol: Protocol, xmodemName: String = "download.bin"): Boolean {
        val t = synchronized(xferLock) {
            val sink = downloadSink?.invoke() ?: return false
            startLocked { snd ->
                when (protocol) {
                    Protocol.ZMODEM -> ZmodemReceiver(sink, snd, escape = zmodemEscapes())
                    Protocol.YMODEM -> XmodemReceiver(sink, snd, XmodemReceiver.Mode.YMODEM)
                    Protocol.YMODEM_G -> XmodemReceiver(sink, snd, XmodemReceiver.Mode.YMODEM_G)
                    Protocol.XMODEM -> XmodemReceiver(sink, snd, XmodemReceiver.Mode.XMODEM, Transfer.cleanName(xmodemName))
                }
            }
        } ?: return false
        fireTransfer(t)
        return true
    }

    /**
     * Send [files] with [protocol] (Ymodem-G is chosen by the BBS, so YMODEM covers both).
     * Returns false if a transfer is running or not connected.
     */
    fun startUpload(protocol: Protocol, files: List<UploadFile>): Boolean {
        if (files.isEmpty()) { cancelUploadRequest(); return false }
        val t = synchronized(xferLock) {
            uploadPending = false
            startLocked { snd ->
                when (protocol) {
                    Protocol.ZMODEM -> ZmodemSender(snd, files, escapeAll = telnet?.binaryOut == false)
                    Protocol.YMODEM, Protocol.YMODEM_G -> XmodemSender(snd, files, batch = true)
                    Protocol.XMODEM -> XmodemSender(snd, files.take(1), batch = false)
                }
            }
        } ?: return false
        fireTransfer(t)
        return true
    }

    /** The user didn't pick any files for the BBS's Zmodem upload: tell the BBS to stop waiting. */
    fun cancelUploadRequest() {
        val was = synchronized(xferLock) { uploadPending.also { uploadPending = false; detector.reset() } }
        if (was) sendWire(ByteArray(10) { 0x18 } + ByteArray(10) { 0x08 })
    }

    private fun startLocked(make: ((ByteArray) -> Unit) -> Transfer): Transfer? {
        if (transfer != null || state != State.CONNECTED) return null
        val t = make { sendWire(it) }
        t.onProgress = { fireTransfer(t) }
        t.onFinished = { finishTransfer(t) }
        transfer = t
        t.start()
        return t
    }

    private fun startReceiverLocked(make: (DownloadSink, (ByteArray) -> Unit) -> Transfer): Transfer? {
        if (transfer != null || state != State.CONNECTED) return null
        val sink = downloadSink?.invoke() ?: return null
        return startLocked { snd -> make(sink, snd) }
    }

    private fun finishTransfer(t: Transfer) {
        synchronized(xferLock) {
            if (transfer !== t) return@synchronized
            transfer = null
            detector.reset()
            // whatever the BBS sent after the transfer goes back to the screen
            val rest = t.input.drain()
            if (rest.isNotEmpty()) synchronized(screen) { parser.feed(rest) }
        }
        onChange()
        fireTransfer(t)
    }

    fun cancelTransfer() { transfer?.cancel() }

    fun sendUserName() { if (entry.username.isNotEmpty()) sendText(entry.username + "\r") }
    fun sendPassword() { if (!password.isNullOrEmpty()) sendText(password + "\r") }
    val hasPassword get() = !password.isNullOrEmpty()

    /** PNG bytes to a Kitty picture (Android's decoder; ARGB, not premultiplied). */
    private fun decodePng(bytes: ByteArray): KImage? {
        val opts = android.graphics.BitmapFactory.Options().apply {
            inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
            inPremultiplied = false
        }
        val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        try {
            if (bmp.width.toLong() * bmp.height > KittyGraphics.MAX_PIXELS) return null
            val px = IntArray(bmp.width * bmp.height)
            bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
            return KImage(0, bmp.width, bmp.height, px)
        } finally { bmp.recycle() }
    }
}

/** The connection the terminal screen is showing (kept across screen rotation). */
object Sessions {
    @Volatile var current: Session? = null
}

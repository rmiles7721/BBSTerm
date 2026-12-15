package net.shadowscope.bbsterm.transfer

import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread

/** Where downloaded files are written. */
interface DownloadSink {
    /** Start a new file.  [name] is already cleaned up; [size] is -1 when unknown. */
    fun create(name: String, size: Long): SinkFile
}

/** One file being written. */
interface SinkFile {
    val out: OutputStream
    /** The file is complete: make it visible and say where it went. */
    fun commit(): SavedFile
    /** The transfer failed: remove the partial file. */
    fun abort()
}

/** A file to upload: [open] is called again whenever the protocol needs to restart from a position. */
class UploadFile(val name: String, val size: Long, val modified: Long = 0, val open: () -> InputStream)

/** A finished download (or, for uploads, a file that was sent; then [uri] is null).  [uri] opens it (content:// or file://); [location] is for display. */
data class SavedFile(val name: String, val size: Long, val location: String, val uri: String?)

data class Progress(
    val protocol: String,
    val status: Status = Status.WAITING,
    val fileName: String = "",
    /** -1 when the protocol doesn't say (Xmodem). */
    val fileSize: Long = -1,
    val bytes: Long = 0,
    val bytesPerSecond: Long = 0,
    /** 1-based number of the file being received. */
    val fileNumber: Int = 0,
    val errors: Int = 0,
    val message: String = "",
    val saved: List<SavedFile> = emptyList(),
    /** True for uploads (sending to the BBS). */
    val upload: Boolean = false,
) {
    enum class Status { WAITING, RECEIVING, DONE, FAILED, CANCELLED }
    val finished get() = status == Status.DONE || status == Status.FAILED || status == Status.CANCELLED
}

class TransferCancelled : Exception("Cancelled")
class TransferFailed(msg: String) : Exception(msg)

/**
 * A download or upload running on its own thread.  Incoming bytes arrive through [input];
 * replies go out through [send] (which telnet-encodes them).
 */
abstract class Transfer(
    val protocol: String,
    protected val sink: DownloadSink?,
    private val send: (ByteArray) -> Unit,
    val upload: Boolean = false,
) {
    val input = ByteQueue()

    @Volatile var progress = Progress(protocol, upload = upload,
        message = if (upload) "Waiting for the BBS to be ready…" else "Waiting for the BBS to start sending…"); private set
    /** Called from the transfer thread, at most a few times a second (always for state changes). */
    @Volatile var onProgress: (Progress) -> Unit = {}
    /** Called once, from the transfer thread, when it ends for any reason. */
    @Volatile var onFinished: (Transfer) -> Unit = {}

    @Volatile private var cancelled = false
    private var current: SinkFile? = null
    private var fileStarted = 0L
    private var lastReport = 0L
    private val saved = ArrayList<SavedFile>()

    protected abstract fun execute()

    fun start() { thread(name = "bbs-transfer", isDaemon = true) { run() } }

    /** Run on the calling thread (tests). */
    fun run() {
        try {
            execute()
            val n = saved.size
            report(progress.copy(status = Progress.Status.DONE,
                message = when {
                    n == 0 -> if (upload) "Nothing was sent" else "No files were sent"
                    upload -> "Sent $n file${if (n == 1) "" else "s"}"
                    else -> "Received $n file${if (n == 1) "" else "s"}"
                }), true)
        } catch (_: TransferCancelled) {
            sendCancel()
            report(progress.copy(status = Progress.Status.CANCELLED, message = "Cancelled"), true)
        } catch (e: Exception) {
            if (e !is RemoteCancelled) sendCancel()
            report(progress.copy(status = Progress.Status.FAILED, message = e.message ?: e.javaClass.simpleName), true)
        } finally {
            current?.let { try { it.out.close() } catch (_: Exception) {}; it.abort() }
            current = null
            onFinished(this)
        }
    }

    /** Stop the transfer (from the UI). */
    fun cancel() { cancelled = true; input.interrupt() }

    protected class RemoteCancelled(msg: String) : Exception(msg)

    // ---- reading --------------------------------------------------------------

    /** Next byte, or -1 on timeout.  Throws when cancelled or the connection closes. */
    protected fun read(timeoutMs: Long): Int = check(input.read(timeoutMs))
    protected fun peek(timeoutMs: Long): Int = check(input.peek(timeoutMs))

    private fun check(b: Int): Int = when (b) {
        ByteQueue.INTERRUPTED -> throw TransferCancelled()
        ByteQueue.CLOSED -> throw TransferFailed("Connection closed during the transfer")
        else -> { if (cancelled) throw TransferCancelled(); b }
    }

    /** Discard input until the line has been quiet for [quietMs]. */
    protected fun purge(quietMs: Long = 1000) { while (read(quietMs) >= 0) {} }

    protected fun send(b: ByteArray) = send.invoke(b)
    protected fun send(vararg b: Int) = send.invoke(ByteArray(b.size) { b[it].toByte() })

    /** The standard "abort" sequence: CANs then backspaces to erase them. */
    protected fun sendCancel() = send(ByteArray(10) { 0x18 } + ByteArray(10) { 0x08 })

    // ---- files ----------------------------------------------------------------

    protected fun openFile(rawName: String, size: Long): OutputStream {
        val name = cleanName(rawName)
        val f = try { sink!!.create(name, size) } catch (e: Exception) {
            throw TransferFailed("Could not create $name: ${e.message ?: e.javaClass.simpleName}")
        }
        current = f
        fileStarted = System.currentTimeMillis()
        report(progress.copy(status = Progress.Status.RECEIVING, fileName = name, fileSize = size, bytes = 0,
            bytesPerSecond = 0, fileNumber = progress.fileNumber + 1, message = "Receiving"), true)
        return f.out
    }

    protected fun closeFile() {
        val f = current ?: return
        try { f.out.close() } catch (e: Exception) { throw TransferFailed("Could not save ${progress.fileName}: ${e.message}") }
        val s = f.commit()
        current = null
        saved += s
        report(progress.copy(saved = saved.toList(), message = "Saved ${s.name}"), true)
    }

    /** Uploads: a file is starting. */
    protected fun beginSending(f: UploadFile) {
        fileStarted = System.currentTimeMillis()
        report(progress.copy(status = Progress.Status.RECEIVING, fileName = f.name, fileSize = f.size, bytes = 0,
            bytesPerSecond = 0, fileNumber = progress.fileNumber + 1, message = "Sending"), true)
    }

    /** Uploads: the BBS has the whole file. */
    protected fun fileSent(f: UploadFile, skipped: Boolean = false) {
        if (!skipped) saved += SavedFile(f.name, f.size, "", null)
        report(progress.copy(saved = saved.toList(), message = if (skipped) "The BBS skipped ${f.name}" else "Sent ${f.name}"), true)
    }

    protected fun bytesReceived(total: Long) {
        val secs = (System.currentTimeMillis() - fileStarted) / 1000.0
        report(progress.copy(bytes = total, bytesPerSecond = if (secs > 0.5) (total / secs).toLong() else 0))
    }

    protected fun error(msg: String) = report(progress.copy(errors = progress.errors + 1, message = msg), true)

    protected fun status(msg: String) = report(progress.copy(message = msg), true)

    private fun report(p: Progress, force: Boolean = false) {
        progress = p
        val now = System.currentTimeMillis()
        if (force || now - lastReport >= 250) { lastReport = now; onProgress(p) }
    }

    companion object {
        /** File name from the BBS made safe: no folders, no control or reserved characters. */
        fun cleanName(raw: String): String {
            var n = raw.replace('\\', '/').substringAfterLast('/')
            n = n.filter { it >= ' ' && it != '\u007f' && it !in "/\\:*?\"<>|" }.trim().trimStart('.')
            if (n.length > 120) {
                val ext = n.substringAfterLast('.', "").take(10)
                n = n.take(120 - ext.length - 1) + if (ext.isEmpty()) "" else ".$ext"
            }
            return n.ifEmpty { "download.bin" }
        }
    }
}

package net.shadowscope.bbsterm.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import android.widget.Toast
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import net.shadowscope.bbsterm.data.Settings
import net.shadowscope.bbsterm.net.Session
import net.shadowscope.bbsterm.net.SshQuestion
import net.shadowscope.bbsterm.transfer.AndroidDownloads
import net.shadowscope.bbsterm.transfer.AndroidUploads
import net.shadowscope.bbsterm.transfer.Progress
import net.shadowscope.bbsterm.transfer.SavedFile
import net.shadowscope.bbsterm.transfer.Transfer

private val BarBg = Color(0xFF101018)
private val KeyBg = Color(0xFF22222E)
private val KeyOn = Color(0xFF00AAAA)
private val KeyText = Color(0xFFDDDDDD)

@Composable
fun TerminalScreen(
    session: Session,
    settings: Settings,
    onClose: () -> Unit,
    onReconnect: () -> Unit,
) {
    val context = LocalContext.current
    var follow by remember { mutableStateOf(settings.followCursor) }
    /** Columns across the view for a screen [cols] wide: the whole width, or the
     *  readable pan size from the settings. */
    fun startCols(cols: Int): Float =
        if (settings.fitWideScreens) cols.toFloat() else settings.viewColumns.toFloat().coerceAtMost(cols.toFloat())
    var screenCols by remember { mutableStateOf(session.screen.cols) }
    var viewCols by remember { mutableStateOf(startCols(session.screen.cols)) }
    var ctrl by remember { mutableStateOf(false) }
    var state by remember { mutableStateOf(session.state) }
    var status by remember { mutableStateOf(session.statusMessage) }
    var question by remember { mutableStateOf(session.question) }
    var askDisconnect by remember { mutableStateOf(false) }
    var view: TerminalView? by remember { mutableStateOf(null) }
    var xfer: Progress? by remember { mutableStateOf(session.transfer?.progress) }
    var askDownload by remember { mutableStateOf(false) }
    var askUpload by remember { mutableStateOf(false) }
    /** Protocol for the files being picked (survives the picker even if the activity is recreated). */
    var uploadProto by rememberSaveable { mutableStateOf<Session.Protocol?>(null) }

    fun picked(uris: List<Uri>) {
        val proto = uploadProto ?: Session.Protocol.ZMODEM
        uploadProto = null
        if (uris.isEmpty()) { session.cancelUploadRequest(); return }
        val app = context.applicationContext
        kotlin.concurrent.thread {          // looking up sizes can touch the provider: not on the UI thread
            val files = AndroidUploads.from(app, uris)
            val ok = files.isNotEmpty() && session.startUpload(proto, files)
            if (!ok) {
                session.cancelUploadRequest()
                (context as? Activity)?.runOnUiThread {
                    Toast.makeText(context, when {
                        files.isEmpty() -> "Couldn't read the chosen file"
                        session.transfer != null -> "A transfer is already running"
                        else -> "Not connected"
                    }, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    val pickMany = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { picked(it) }
    val pickOne = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked(listOfNotNull(it)) }
    fun choose(proto: Session.Protocol) {
        uploadProto = proto
        try {
            if (proto == Session.Protocol.XMODEM) pickOne.launch(arrayOf("*/*")) else pickMany.launch(arrayOf("*/*"))
        } catch (_: Exception) {
            uploadProto = null
            session.cancelUploadRequest()
            Toast.makeText(context, "No file picker on this phone", Toast.LENGTH_SHORT).show()
        }
    }

    DisposableEffect(session) {
        session.followModeSwitches = settings.followModeSwitches
        session.onStateChange = {
            (context as? Activity)?.runOnUiThread {
                state = session.state; status = session.statusMessage; question = session.question
                val c = session.screen.cols
                if (c != screenCols) { screenCols = c; viewCols = startCols(c) }   // the BBS switched 40/80
            }
        }
        session.onBell = {
            if (settings.vibrateOnBell) vibrate(context)
        }
        state = session.state; status = session.statusMessage; question = session.question
        onDispose { session.onStateChange = {}; session.onBell = {} }
    }

    // downloads: where to save, auto-start, and progress updates
    DisposableEffect(session, settings.downloadFolder, settings.zmodemAutoStart) {
        val app = context.applicationContext
        val folder = settings.downloadFolder
        session.downloadSink = { AndroidDownloads(app, folder) }
        session.zmodemAutoStart = settings.zmodemAutoStart
        val l: (Transfer) -> Unit = { t -> (context as? Activity)?.runOnUiThread { xfer = t.progress } }
        session.addTransferListener(l)
        session.transfer?.let { xfer = it.progress }
        // the BBS started a Zmodem upload: open the file picker
        session.onUploadRequest = { (context as? Activity)?.runOnUiThread { choose(Session.Protocol.ZMODEM) } }
        onDispose {
            session.removeTransferListener(l)
            session.onUploadRequest = null
        }
    }

    if (askUpload) {
        UploadDialog(
            onDismiss = { askUpload = false },
            onPick = { askUpload = false; choose(it) },
        )
    }

    question?.let { SshQuestionDialog(it) { text -> session.answer(text) } }

    if (askDownload) {
        DownloadDialog(
            onDismiss = { askDownload = false },
            onStart = { proto, name ->
                askDownload = false
                if (!session.startDownload(proto, name))
                    Toast.makeText(context, if (session.transfer != null) "A transfer is already running" else "Not connected", Toast.LENGTH_SHORT).show()
            },
        )
    }

    // keep the screen awake while connected
    DisposableEffect(state, settings.keepScreenOn) {
        val w = (context as? Activity)?.window
        if (settings.keepScreenOn && state != Session.State.DISCONNECTED) w?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { w?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // the BBS ended the call (logoff): give the goodbye screen a moment, then close
    LaunchedEffect(state) {
        if (state == Session.State.DISCONNECTED && session.hungUpByRemote && settings.closeOnHangup) {
            kotlinx.coroutines.delay(1500)
            Toast.makeText(context, "Disconnected from ${session.entry.name.ifBlank { session.entry.host }}", Toast.LENGTH_SHORT).show()
            onClose()
        }
    }

    BackHandler {
        if (state == Session.State.DISCONNECTED) onClose() else askDisconnect = true
    }

    if (askDisconnect) {
        AlertDialog(
            onDismissRequest = { askDisconnect = false },
            title = { Text("Disconnect?") },
            text = { Text("Hang up on ${session.entry.name.ifBlank { session.entry.host }}?") },
            confirmButton = { TextButton(onClick = { askDisconnect = false; session.disconnect(); onClose() }) { Text("Disconnect") } },
            dismissButton = { TextButton(onClick = { askDisconnect = false }) { Text("Stay") } },
        )
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .windowInsetsPadding(WindowInsets.safeDrawing)   // includes the keyboard
    ) {
        if (state != Session.State.CONNECTED) {
            Row(
                Modifier.fillMaxWidth().background(Color(0xFF0000AA)).padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(status, color = Color.White, fontSize = 13.sp, modifier = Modifier.weight(1f))
                if (state == Session.State.DISCONNECTED) {
                    TextButton(onClick = onReconnect) { Text("Reconnect", color = Color(0xFFFFFF55)) }
                    TextButton(onClick = onClose) { Text("Close", color = Color.White) }
                }
            }
        }

        AndroidView(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            factory = { ctx ->
                TerminalView(ctx).also { tv ->
                    tv.preferredFont = settings.font
                    tv.smoothScaling = settings.smoothScaling
                    tv.viewColumns = viewCols
                    tv.panColumns = settings.viewColumns.toFloat()
                    tv.followCursor = follow
                    attach(tv, session, settings)
                    tv.onViewStateChanged = { f, c -> follow = f; viewCols = c }
                    tv.onCtrlConsumed = { ctrl = false }
                    view = tv
                    tv.post { tv.showKeyboard() }
                }
            },
            update = { tv ->
                if (tv.session !== session) attach(tv, session, settings)
                tv.followCursor = follow
                tv.viewColumns = viewCols
                tv.ctrlLatched = ctrl
            },
        )

        xfer?.let { p ->
            TransferPanel(
                p,
                onCancel = { session.cancelTransfer() },
                onClose = { xfer = null },
                onOpen = { openFile(context, it) },
            )
        }

        if (settings.showKeyBar) {
            KeyBar(
                session = session,
                settings = settings,
                follow = follow,
                viewCols = viewCols,
                ctrl = ctrl,
                onKeyboard = { view?.let { if (it.isKeyboardShowing()) it.hideKeyboard() else it.showKeyboard() } },
                onZoom = {
                    val cols = session.screen.cols.toFloat()
                    val pan = settings.viewColumns.toFloat().coerceAtMost(cols).let { if (it >= cols - 0.5f) minOf(40f, cols) else it }
                    viewCols = if (viewCols >= cols - 0.5f) pan else cols
                },
                onFollow = { follow = !follow },
                onCtrl = { ctrl = !ctrl },
                onSeq = { view?.sendSequence(it) },
                onBackspace = { view?.sendBackspace() },
                onHangUp = { askDisconnect = true },
                onDownload = { if (session.transfer == null) askDownload = true },
                onUpload = { if (session.transfer == null) askUpload = true },
            )
        }
    }
}

/** The SSH login needs a password, or the board's key changed.  [onAnswer] null = don't connect. */
@Composable
private fun SshQuestionDialog(q: SshQuestion, onAnswer: (String?) -> Unit) {
    var text by remember(q) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = {},      // a stray tap outside must not hang up
        title = { Text(if (q is SshQuestion.KeyChanged) "This board's SSH key changed" else "SSH login") },
        text = {
            when (q) {
                is SshQuestion.Password -> Column {
                    if (q.retry) Text("The BBS didn't accept that. Try again.", fontSize = 13.sp)
                    OutlinedTextField(
                        text, { text = it }, singleLine = true, label = { Text(q.prompt) },
                        visualTransformation = if (q.hidden) PasswordVisualTransformation() else VisualTransformation.None,
                        keyboardOptions = KeyboardOptions(keyboardType = if (q.hidden) KeyboardType.Password else KeyboardType.Text),
                    )
                }
                is SshQuestion.KeyChanged -> Text(
                    "It isn't the key this board had last time. That's normal if the board moved to another " +
                        "computer or changed its software. If you don't know of a change, someone could be " +
                        "posing as the board.\n\nNew key: ${q.fingerprint}", fontSize = 14.sp)
            }
        },
        confirmButton = { TextButton(onClick = { onAnswer(text) }) { Text("Connect") } },
        dismissButton = { TextButton(onClick = { onAnswer(null) }) { Text("Cancel") } },
    )
}

/** Pick a protocol for a download the BBS is about to send. */
@Composable
private fun DownloadDialog(onDismiss: () -> Unit, onStart: (Session.Protocol, String) -> Unit) {
    var xname by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Download") },
        text = {
            Column {
                Text("Start the download on the BBS, then pick the same protocol here. " +
                    "Zmodem usually starts by itself.", fontSize = 13.sp)
                Spacer(Modifier.height(8.dp))
                for (p in listOf(Session.Protocol.ZMODEM, Session.Protocol.YMODEM, Session.Protocol.YMODEM_G)) {
                    TextButton(onClick = { onStart(p, "") }) { Text(p.label) }
                }
                Spacer(Modifier.height(4.dp))
                Text("Xmodem doesn't send the file name:", fontSize = 13.sp)
                OutlinedTextField(xname, { xname = it }, singleLine = true, label = { Text("Save as") })
                TextButton(onClick = { onStart(Session.Protocol.XMODEM, xname.ifBlank { "download.bin" }) }) { Text("Xmodem") }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Pick a protocol, then the files, for an upload the BBS is waiting for. */
@Composable
private fun UploadDialog(onDismiss: () -> Unit, onPick: (Session.Protocol) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Upload") },
        text = {
            Column {
                Text("Start the upload on the BBS, then pick the same protocol and choose the files. " +
                    "Zmodem usually opens the file picker by itself.", fontSize = 13.sp)
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { onPick(Session.Protocol.ZMODEM) }) { Text("Zmodem (one or more files)") }
                TextButton(onClick = { onPick(Session.Protocol.YMODEM) }) { Text("Ymodem / Ymodem-G (one or more files)") }
                TextButton(onClick = { onPick(Session.Protocol.XMODEM) }) { Text("Xmodem (one file)") }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Progress of a running transfer, then the result (with Open buttons for downloads). */
@Composable
private fun TransferPanel(p: Progress, onCancel: () -> Unit, onClose: () -> Unit, onOpen: (SavedFile) -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(Color(0xFF0000AA)).padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val title = when {
                p.status == Progress.Status.WAITING || p.fileName.isEmpty() -> "${p.protocol} ${if (p.upload) "upload" else "download"}"
                else -> (if (p.upload) "Sending " else "${p.protocol}: ") + p.fileName + if (p.fileNumber > 1) " (file ${p.fileNumber})" else ""
            }
            Text(title, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            if (p.finished) TextButton(onClick = onClose) { Text("Close", color = Color(0xFFFFFF55)) }
            else TextButton(onClick = onCancel) { Text("Cancel", color = Color(0xFFFFFF55)) }
        }
        if (!p.finished) {
            if (p.status == Progress.Status.RECEIVING && p.fileSize > 0)
                LinearProgressIndicator(progress = { (p.bytes.toFloat() / p.fileSize).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
            else
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            val line = buildString {
                if (p.status == Progress.Status.RECEIVING) {
                    append(size(p.bytes))
                    if (p.fileSize >= 0) append(" of ${size(p.fileSize)}")
                    if (p.bytesPerSecond > 0) append(" · ${size(p.bytesPerSecond)}/s")
                    if (p.errors > 0) append(" · ${p.errors} error${if (p.errors == 1) "" else "s"}")
                } else append(p.message)
            }
            Text(line, color = Color(0xFFDDDDDD), fontSize = 12.sp)
        } else {
            val color = if (p.status == Progress.Status.DONE) Color(0xFF55FF55) else Color(0xFFFF5555)
            Text(p.message, color = color, fontSize = 13.sp)
            for (f in p.saved) Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${f.name} (${size(f.size)})" + if (f.location.isNotEmpty()) " in ${f.location}" else "", color = Color.White, fontSize = 12.sp, modifier = Modifier.weight(1f))
                if (f.uri?.startsWith("content:") == true) TextButton(onClick = { onOpen(f) }) { Text("Open", color = Color(0xFF55FFFF)) }
            }
        }
    }
}

private fun size(b: Long): String = when {
    b < 1024 -> "$b B"
    b < 1024 * 1024 -> "%.1f KB".format(b / 1024.0)
    else -> "%.2f MB".format(b / 1048576.0)
}

private fun openFile(context: Context, f: SavedFile) {
    val uri = Uri.parse(f.uri ?: return)
    val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.name.substringAfterLast('.', "").lowercase())
        ?: context.contentResolver.getType(uri) ?: "*/*"
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "No app on this phone opens ${f.name.substringAfterLast('.', "this kind of")} files", Toast.LENGTH_LONG).show()
    }
}

@Composable
private fun KeyBar(
    session: Session,
    settings: Settings,
    follow: Boolean,
    viewCols: Float,
    ctrl: Boolean,
    onKeyboard: () -> Unit,
    onZoom: () -> Unit,
    onFollow: () -> Unit,
    onCtrl: () -> Unit,
    onSeq: (String) -> Unit,
    onBackspace: () -> Unit,
    onHangUp: () -> Unit,
    onDownload: () -> Unit,
    onUpload: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().background(BarBg)) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 2.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Key("⌨") { onKeyboard() }
            val cols = session.screen.cols
            Key(if (viewCols >= cols - 0.5f) "$cols" else "${viewCols.toInt()}", on = false) { onZoom() }
            Key("Follow", on = follow) { onFollow() }
            Key("Esc") { onSeq("\u001b") }
            Key("[") { onSeq("[") }
            Key("]") { onSeq("]") }
            Key("←") { onSeq(Keys.LEFT) }
            Key("↑") { onSeq(Keys.UP) }
            Key("↓") { onSeq(Keys.DOWN) }
            Key("→") { onSeq(Keys.RIGHT) }
            Key("Bksp") { onBackspace() }
            Key("Home") { onSeq(Keys.HOME) }
            Key("End") { onSeq(Keys.END) }
            Key("PgUp") { onSeq(Keys.PGUP) }
            Key("PgDn") { onSeq(Keys.PGDN) }
            Key("Ins") { onSeq(Keys.INS) }
            Key("Del") { onSeq(Keys.DEL) }
            Key("Tab") { onSeq("\t") }
            Key("Ctrl", on = ctrl) { onCtrl() }
            if (session.entry.username.isNotEmpty()) Key("User") { session.sendUserName() }
            if (session.hasPassword) Key("Pass") { session.sendPassword() }
            Key("Download") { onDownload() }
            Key("Upload") { onUpload() }
            Key("Hang up") { onHangUp() }
        }
        if (settings.showFunctionKeys) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 2.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                for (i in 0 until 12) Key("F${i + 1}") { onSeq(Keys.F[i]) }
            }
        }
        Spacer(Modifier.height(1.dp))
    }
}

@Composable
private fun Key(label: String, on: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier
            .widthIn(min = 40.dp)
            .height(38.dp)
            .background(if (on) KeyOn else KeyBg, RoundedCornerShape(5.dp))
            .border(1.dp, Color(0xFF3A3A4A), RoundedCornerShape(5.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (on) Color.Black else KeyText,
            fontSize = 14.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
        )
    }
}

private fun attach(tv: TerminalView, session: Session, settings: Settings) {
    synchronized(session.screen) { if (settings.iceColors) session.screen.iceColors = true }
    session.parser.musicOnCsiM = settings.musicOnCsiM
    session.soundEnabled = settings.playSounds
    tv.session = session
}

private fun vibrate(context: Context) {
    try {
        val v = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
        v.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
    } catch (_: Exception) {}
}

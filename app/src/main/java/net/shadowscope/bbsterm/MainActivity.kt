package net.shadowscope.bbsterm

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import net.shadowscope.bbsterm.data.Entry
import net.shadowscope.bbsterm.data.HostKeys
import net.shadowscope.bbsterm.data.PhoneBook
import net.shadowscope.bbsterm.data.Settings
import net.shadowscope.bbsterm.data.SynctermList
import net.shadowscope.bbsterm.net.ConnectionService
import net.shadowscope.bbsterm.net.Session
import net.shadowscope.bbsterm.net.Sessions
import net.shadowscope.bbsterm.ui.EntryEditor
import net.shadowscope.bbsterm.ui.PhoneBookScreen
import net.shadowscope.bbsterm.ui.SettingsScreen
import net.shadowscope.bbsterm.ui.TerminalScreen

class MainActivity : ComponentActivity() {
    override fun onStart() { super.onStart(); ConnectionService.appVisible = true }
    override fun onStop() { ConnectionService.appVisible = false; super.onStop() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ConnectionService.ensureChannels(this)
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC   // volume keys set the sound volume
        setContent {
            MaterialTheme(colorScheme = Colors) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { App() }
            }
        }
    }
}

private val Colors = darkColorScheme(
    primary = Color(0xFF55FFFF),
    onPrimary = Color(0xFF000000),
    secondary = Color(0xFFFFFF55),
    background = Color(0xFF0A0A12),
    surface = Color(0xFF0A0A12),
    surfaceVariant = Color(0xFF1A1A26),
    onSurfaceVariant = Color(0xFFAAAAAA),
)

private sealed interface Page {
    data object Book : Page
    data class Edit(val entry: Entry?) : Page
    data object Prefs : Page
    data object Term : Page
}

@Composable
private fun App() {
    val ctx = LocalContext.current
    val book = remember { PhoneBook(ctx) }
    var entries by remember { mutableStateOf(book.load().sortedBy { it.name.lowercase() }) }
    var settings by remember { mutableStateOf(Settings.load(ctx)) }
    var page: Page by remember { mutableStateOf(if (Sessions.current != null) Page.Term else Page.Book) }
    var session by remember { mutableStateOf(Sessions.current) }

    fun saveAll(list: List<Entry>) {
        entries = list.sortedBy { it.name.lowercase() }
        book.save(entries)
    }

    // Android 13+: the "connected" notification needs permission to show.
    // The connection is kept in the background either way.
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun askNotificationsOnce() {
        if (Build.VERSION.SDK_INT < 33) return
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val prefs = ctx.getSharedPreferences("app", 0)
        if (prefs.getBoolean("askedNotifications", false)) return
        prefs.edit().putBoolean("askedNotifications", true).apply()
        notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    fun connect(e: Entry) {
        Sessions.current?.disconnect()
        val updated = e.copy(lastConnected = System.currentTimeMillis(), calls = e.calls + 1)
        saveAll(entries.map { if (it.id == e.id) updated else it })
        val s = Session(updated, book.password(e.id))
        val app = ctx.applicationContext
        val folder = settings.downloadFolder
        s.downloadSink = { net.shadowscope.bbsterm.transfer.AndroidDownloads(app, folder) }
        s.zmodemAutoStart = settings.zmodemAutoStart
        s.soundEnabled = settings.playSounds
        s.cacheRoot = java.io.File(app.filesDir, "syncterm-cache")
        s.tempDir = app.cacheDir
        s.hostKeys = HostKeys(app)
        Sessions.current = s
        session = s
        s.connect()
        ConnectionService.start(ctx)
        askNotificationsOnce()
        page = Page.Term
    }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            val bytes = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            val text = String(bytes, Charsets.UTF_8)
            val found = SynctermList.parse(text)
            val have = entries.map { it.host.lowercase() to it.port }.toHashSet()
            val fresh = found.filter { (it.entry.host.lowercase() to it.entry.port) !in have }
            fresh.forEach { if (it.password != null) book.setPassword(it.entry.id, it.password) }
            saveAll(entries + fresh.map { it.entry })
            Toast.makeText(ctx, "Imported ${fresh.size} boards (${found.size - fresh.size} already listed)", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(ctx, "Could not read that file: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            ctx.contentResolver.openOutputStream(uri)!!.use { it.write(SynctermList.write(entries).toByteArray(Charsets.UTF_8)) }
            Toast.makeText(ctx, "Exported ${entries.size} boards (passwords are not exported)", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(ctx, "Could not write: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    when (val p = page) {
        Page.Book -> Box(Modifier.fillMaxSize()) {
            PhoneBookScreen(
                entries = entries,
                onConnect = { connect(it) },
                onEdit = { page = Page.Edit(it) },
                onImport = { importer.launch(arrayOf("*/*")) },
                onExport = { exporter.launch("syncterm.lst") },
                onSettings = { page = Page.Prefs },
            )
        }
        is Page.Edit -> {
            BackHandler { page = Page.Book }
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                EntryEditor(
                    original = p.entry,
                    hasPassword = p.entry?.let { book.password(it.id) != null } ?: false,
                    onSave = { e, pw ->
                        if (pw != null) book.setPassword(e.id, pw.ifEmpty { null })
                        saveAll(if (entries.any { it.id == e.id }) entries.map { if (it.id == e.id) e else it } else entries + e)
                        page = Page.Book
                    },
                    onDelete = p.entry?.let { old -> {
                        book.setPassword(old.id, null)
                        saveAll(entries.filter { it.id != old.id })
                        page = Page.Book
                    } },
                    onCancel = { page = Page.Book },
                )
            }
        }
        Page.Prefs -> {
            BackHandler { page = Page.Book }
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                SettingsScreen(settings, onChange = { settings = it; Settings.save(ctx, it) }, onDone = { page = Page.Book })
            }
        }
        Page.Term -> {
            val s = session
            if (s == null) page = Page.Book
            else TerminalScreen(
                session = s,
                settings = settings,
                onClose = { Sessions.current = null; session = null; page = Page.Book },
                onReconnect = { connect(s.entry) },
            )
        }
    }
}

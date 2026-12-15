package net.shadowscope.bbsterm.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.shadowscope.bbsterm.data.Settings
import net.shadowscope.bbsterm.terminal.BitmapFont
import net.shadowscope.bbsterm.transfer.AndroidDownloads

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(s: Settings, onChange: (Settings) -> Unit, onDone: () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineSmall)

        Heading("Display")
        Text("Columns across the phone when a session starts. 40 gives big, readable text and pans to follow the cursor; 80 shows the whole screen. Pinch or double-tap the screen to change it while connected.", fontSize = 13.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (c in listOf(40, 50, 64, 80)) FilterChip(selected = s.viewColumns == c, onClick = { onChange(s.copy(viewColumns = c)) }, label = { Text("$c") })
        }
        Toggle("Show wide screens whole", "On: an 80-column screen is shrunk to fit the phone. Off: the text stays the size chosen above and you drag the screen sideways to pan. The zoom key and a double-tap switch between the two while connected.", s.fitWideScreens) { onChange(s.copy(fitWideScreens = it)) }
        Toggle("Let the BBS switch 40/80 columns", "A BBS can switch the screen to 80 columns for a door and back to 40 afterwards (ESC[=3h / ESC[=1h).", s.followModeSwitches) { onChange(s.copy(followModeSwitches = it)) }
        Toggle("Follow the cursor sideways", "Pan the view to keep the cursor visible. Dragging the screen turns this off until you tap Follow.", s.followCursor) { onChange(s.copy(followCursor = it)) }
        Text("Font (25-row screens; 50-row screens use the 8x8 font)", fontSize = 13.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (f in BitmapFont.BUILT_IN.keys) FilterChip(selected = s.font == f, onClick = { onChange(s.copy(font = f)) }, label = { Text(f) })
        }
        Toggle("Smooth scaling", "Blend pixels when zoomed instead of keeping them sharp.", s.smoothScaling) { onChange(s.copy(smoothScaling = it)) }
        Toggle("iCE colours", "Show blinking text as a bright background (for ANSI art). BBSes can also switch this on themselves.", s.iceColors) { onChange(s.copy(iceColors = it)) }

        Heading("Keyboard")
        Toggle("Show the key bar", "Esc, Ctrl, arrows, PgUp/PgDn and more above the keyboard.", s.showKeyBar) { onChange(s.copy(showKeyBar = it)) }
        Toggle("Function keys row", "Adds F1–F12 to the key bar.", s.showFunctionKeys) { onChange(s.copy(showFunctionKeys = it)) }

        Heading("File transfers")
        Toggle("Start Zmodem automatically", "When the BBS starts sending with Zmodem, receive right away; when it's ready to receive, open the file picker. Ymodem and Xmodem are started from the Download and Upload keys.", s.zmodemAutoStart) { onChange(s.copy(zmodemAutoStart = it)) }
        DownloadFolder(s, onChange)

        Heading("Sound")
        Toggle("Play BBS sounds and music", "Sound effects and music sent the SyncTERM way (login sounds, door game sound) and ANSI music. Uses the media volume.", s.playSounds) { onChange(s.copy(playSounds = it)) }
        Toggle("ESC[M starts ANSI music", "Older boards send music as ESC[M. Leave off unless a board's music shows up as garbage; ESC[| and ESC[N music always work.", s.musicOnCsiM) { onChange(s.copy(musicOnCsiM = it)) }

        Heading("Other")
        Toggle("Vibrate on bell", null, s.vibrateOnBell) { onChange(s.copy(vibrateOnBell = it)) }
        Toggle("Keep the screen on while connected", null, s.keepScreenOn) { onChange(s.copy(keepScreenOn = it)) }
        Toggle("Close when the BBS hangs up", "After you log off (the BBS ends the call), go back to the phone book by itself. A dropped connection still stays open with Reconnect.", s.closeOnHangup) { onChange(s.copy(closeOnHangup = it)) }

        Row(Modifier.fillMaxWidth()) {
            TextButton(onClick = onDone) { Text("Done") }
        }
    }
}

@Composable
private fun Heading(t: String) {
    Text(t, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
}

@Composable
private fun Toggle(title: String, sub: String?, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!value) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title)
            if (sub != null) Text(sub, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = value, onCheckedChange = onChange)
    }
}

@Composable
private fun DownloadFolder(s: Settings, onChange: (Settings) -> Unit) {
    val ctx = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            ctx.contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: Exception) {}
        onChange(s.copy(downloadFolder = uri.toString()))
    }
    val current = when {
        s.downloadFolder.isNotBlank() -> AndroidDownloads.folderLabel(Uri.parse(s.downloadFolder))
        Build.VERSION.SDK_INT >= 29 -> "Download/BBSTerm"
        else -> "the app's folder (Android/data/net.shadowscope.bbsterm/files/Download)"
    }
    Text("Save downloads to: $current", fontSize = 13.sp)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        TextButton(onClick = { picker.launch(null) }) { Text("Choose folder…") }
        if (s.downloadFolder.isNotBlank()) TextButton(onClick = {
            try { ctx.contentResolver.releasePersistableUriPermission(Uri.parse(s.downloadFolder),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (_: Exception) {}
            onChange(s.copy(downloadFolder = ""))
        }) { Text(if (Build.VERSION.SDK_INT >= 29) "Use Download/BBSTerm" else "Use the default") }
    }
}

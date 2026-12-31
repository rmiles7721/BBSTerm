package net.shadowscope.bbsterm.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.shadowscope.bbsterm.data.Entry
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhoneBookScreen(
    entries: List<Entry>,
    onConnect: (Entry) -> Unit,
    onEdit: (Entry?) -> Unit,
    onImport: () -> Unit,
    onExport: () -> Unit,
    onSettings: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("BBS Phone Book") },
                actions = {
                    Box {
                        TextButton(onClick = { menu = true }) { Text("Menu") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text("Import SyncTERM / BBS Guide list…") }, onClick = { menu = false; onImport() })
                            DropdownMenuItem(text = { Text("Export as syncterm.lst…") }, onClick = { menu = false; onExport() })
                            DropdownMenuItem(text = { Text("Settings") }, onClick = { menu = false; onSettings() })
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { onEdit(null) }) { Text("+", fontSize = 26.sp) }
        },
    ) { pad ->
        if (entries.isEmpty()) {
            Column(Modifier.padding(pad).fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
                Text("No boards yet.", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(8.dp))
                Text("Tap + to add a BBS, or use Menu → Import to load a SyncTERM dialing directory or the Telnet BBS Guide list (syncterm.lst).")
            }
        } else {
            LazyColumn(Modifier.padding(pad).fillMaxSize()) {
                items(entries, key = { it.id }) { e ->
                    Row(
                        Modifier.fillMaxWidth().clickable { onConnect(e) }.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(e.name.ifBlank { e.host }, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                            Text("${e.host}:${e.port}", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            val last = if (e.lastConnected > 0) " · last called " + DateFormat.getDateInstance(DateFormat.SHORT).format(Date(e.lastConnected)) else ""
                            Text("${e.protocol.label} · ${e.cols}x${e.rows} · ${e.encoding.label}$last", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = { onEdit(e) }) { Text("Edit") }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}

private val SIZES = listOf(80 to 25, 80 to 50, 40 to 25, 40 to 50, 80 to 24, 132 to 37)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EntryEditor(
    original: Entry?,
    hasPassword: Boolean,
    onSave: (Entry, String?) -> Unit,   // password: null = unchanged, "" = remove
    onDelete: (() -> Unit)?,
    onCancel: () -> Unit,
) {
    val e0 = original ?: Entry()
    var name by remember { mutableStateOf(e0.name) }
    var host by remember { mutableStateOf(e0.host) }
    var port by remember { mutableStateOf(e0.port.toString()) }
    var protocol by remember { mutableStateOf(e0.protocol) }
    var size by remember { mutableStateOf(e0.cols to e0.rows) }
    var custom by remember { mutableStateOf((e0.cols to e0.rows) !in SIZES) }
    var customCols by remember { mutableStateOf(e0.cols.toString()) }
    var customRows by remember { mutableStateOf(e0.rows.toString()) }
    var encoding by remember { mutableStateOf(e0.encoding) }
    var backspace by remember { mutableStateOf(e0.backspace) }
    var termType by remember { mutableStateOf(e0.terminalType) }
    var user by remember { mutableStateOf(e0.username) }
    var pass by remember { mutableStateOf("") }
    var clearPass by remember { mutableStateOf(false) }
    var notes by remember { mutableStateOf(e0.notes) }
    var confirmDelete by remember { mutableStateOf(false) }

    val portNum = port.toIntOrNull()
    val cc = customCols.toIntOrNull(); val cr = customRows.toIntOrNull()
    val sizeOk = !custom || (cc != null && cc in 20..255 && cr != null && cr in 10..100)
    val valid = host.isNotBlank() && portNum != null && portNum in 1..65535 && sizeOk
    val finalSize = if (custom && cc != null && cr != null) cc to cr else size

    if (confirmDelete && onDelete != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete ${name.ifBlank { host }}?") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; onDelete() }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }

    Column(
        Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(if (original == null) "Add a BBS" else "Edit BBS", style = MaterialTheme.typography.headlineSmall)
        OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(host, { host = it.trim() }, label = { Text("Address (host name or IP)") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
        OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())

        Label("Connection")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Entry.Protocol.entries.forEach { p ->
                FilterChip(selected = protocol == p, onClick = {
                    if (port.toIntOrNull() == protocol.defaultPort) port = p.defaultPort.toString()
                    protocol = p
                }, label = { Text(p.label) })
            }
        }
        if (protocol == Entry.Protocol.SSH) {
            Text("SSH sends the user name and saved password below if the BBS wants them to connect. " +
                "Many boards don't, and ask you to log on as usual.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Label("Screen size the BBS sees (columns x rows)")
        Text("Sent to the BBS when you connect; Mystic and others lay out their menus for it.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SIZES.forEach { s ->
                FilterChip(selected = !custom && size == s, onClick = { custom = false; size = s }, label = { Text("${s.first}x${s.second}") })
            }
            FilterChip(selected = custom, onClick = {
                custom = true; customCols = size.first.toString(); customRows = size.second.toString()
            }, label = { Text("Custom") })
        }
        if (custom) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(customCols, { customCols = it.filter(Char::isDigit).take(3) }, label = { Text("Columns (20-255)") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
                OutlinedTextField(customRows, { customRows = it.filter(Char::isDigit).take(3) }, label = { Text("Rows (10-100)") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f))
            }
        }
        Label("Character set")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Entry.Encoding.entries.forEach { c ->
                FilterChip(selected = encoding == c, onClick = { encoding = c }, label = { Text(c.label) })
            }
        }
        Label("Backspace key sends")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Entry.Backspace.entries.forEach { b ->
                FilterChip(selected = backspace == b, onClick = { backspace = b }, label = { Text(b.label) })
            }
        }
        OutlinedTextField(termType, { termType = it.trim() }, label = { Text("Terminal type sent to the BBS") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(user, { user = it }, label = { Text("User name (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            pass, { pass = it; clearPass = false },
            label = { Text(if (hasPassword && !clearPass) "Password (saved – type to replace)" else "Password (optional)") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        if (hasPassword && !clearPass && pass.isEmpty()) {
            TextButton(onClick = { clearPass = true }) { Text("Remove saved password") }
        }
        Text("Passwords are encrypted with a key kept in the phone's Android Keystore. The key bar's User and Pass buttons type them for you.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedTextField(notes, { notes = it }, label = { Text("Notes") }, modifier = Modifier.fillMaxWidth())

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (onDelete != null) TextButton(onClick = { confirmDelete = true }) { Text("Delete") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onCancel) { Text("Cancel") }
            TextButton(enabled = valid, onClick = {
                val e = e0.copy(
                    name = name.trim().ifBlank { host }, host = host, port = portNum ?: 23, protocol = protocol,
                    cols = finalSize.first, rows = finalSize.second, encoding = encoding, backspace = backspace,
                    terminalType = termType.ifBlank { "ANSI" }, username = user, notes = notes,
                )
                onSave(e, if (pass.isNotEmpty()) pass else if (clearPass) "" else null)
            }) { Text("Save") }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun Label(text: String) {
    Text(text, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 4.dp))
}

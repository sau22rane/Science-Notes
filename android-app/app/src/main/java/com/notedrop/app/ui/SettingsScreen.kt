package com.notedrop.app.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.notedrop.app.sync.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { Prefs(ctx) }
    val scope = rememberCoroutineScope()

    var vault by remember { mutableStateOf(prefs.vaultUri) }
    var apiKey by remember { mutableStateOf(prefs.apiKey) }
    var fingerDraws by remember { mutableStateOf(prefs.fingerDraws) }
    var templateDialog by remember { mutableStateOf(false) }

    val vaultPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            prefs.vaultUri = uri; vault = uri
            com.notedrop.app.sync.Vault.forgetCourses()
            // Offer the vault's course folders as NoteDrop folders, then put every note into the vault once.
            scope.launch(Dispatchers.IO) {
                com.notedrop.app.sync.Vault.courses(ctx).forEach { com.notedrop.app.model.NoteStore.addFolder(it) }
                com.notedrop.app.model.Exporter.catchUp(ctx)
            }
            com.notedrop.app.sync.SyncEvents.post("Vault set · copying your notes into it")
        }
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Settings") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
        )
    }) { pad ->
        Column(
            Modifier.padding(pad).padding(horizontal = 24.dp).verticalScroll(rememberScrollState()).widthIn(max = 680.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Section("Appearance")
            SingleChoiceSegmentedButtonRow {
                listOf("dark" to "Dark", "light" to "Light", "system" to "System").forEachIndexed { i, (key, label) ->
                    SegmentedButton(
                        selected = Appearance.theme == key,
                        onClick = { Appearance.theme = key; prefs.theme = key },
                        shape = SegmentedButtonDefaults.itemShape(i, 3),
                    ) { Text(label) }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(Appearance.darkPages, { Appearance.darkPages = it; prefs.darkPages = it })
                Spacer(Modifier.width(12.dp))
                Column {
                    Text("Dark pages")
                    Text("In the dark theme, show paper dark and ink light. PDFs sent to the Mac stay white.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (!Appearance.pagesDark()) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Paper")
                SingleChoiceSegmentedButtonRow {
                    listOf("white" to "White", "cream" to "Cream", "sepia" to "Sepia").forEachIndexed { i, (key, label) ->
                        SegmentedButton(
                            selected = Appearance.paperTone == key,
                            onClick = { Appearance.paperTone = key; prefs.paperTone = key },
                            shape = SegmentedButtonDefaults.itemShape(i, 3),
                            icon = {
                                Box(Modifier.size(14.dp).clip(androidx.compose.foundation.shape.CircleShape)
                                    .background(androidx.compose.ui.graphics.Color(when (key) { "cream" -> 0xFFFBF6EA; "sepia" -> 0xFFF3E7CF; else -> 0xFFFFFFFF }))
                                    .border(1.dp, MaterialTheme.colorScheme.outline, androidx.compose.foundation.shape.CircleShape))
                            },
                        ) { Text(label) }
                    }
                }
                Text("Tints the paper on screen, like a reading app. PDFs sent to the Mac stay white.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = { templateDialog = true }) { Text("Default template…") }
                val bg = runCatching { com.notedrop.app.model.Background.valueOf(prefs.defaultTemplate) }.getOrDefault(com.notedrop.app.model.Background.GRID)
                val sp = if (prefs.defaultSpacing > 0f) prefs.defaultSpacing else com.notedrop.app.model.defaultSpacing(bg)
                Text("${bg.label().replaceFirstChar { it.uppercase() }}" +
                    if (bg != com.notedrop.app.model.Background.PLAIN) String.format(java.util.Locale.US, " · %.1f mm", sp * com.notedrop.app.model.MM_PER_UNIT) else "",
                    style = MaterialTheme.typography.bodyMedium)
            }

            HorizontalDivider()
            Section("Sync with Mac (Syncthing)")
            Text("Each note is saved as a PDF into your Obsidian vault on this tablet; Syncthing keeps the vault " +
                "the same on your Mac. A note in a SciNotes folder named like a folder of the vault (a course, " +
                "e.g. QM) goes into <course>/Handwritten; other notes go into Handwritten. A book's notes go next to the book.",
                style = MaterialTheme.typography.bodyMedium)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = { vaultPicker.launch(vault) }) { Text(if (vault == null) "Choose vault folder" else "Change vault folder") }
                Text(vault?.let { DocumentFile.fromTreeUri(ctx, it)?.name } ?: "None chosen yet",
                    style = MaterialTheme.typography.bodyMedium)
            }
            if (vault != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(onClick = {
                    prefs.vaultExported = null
                    com.notedrop.app.model.Exporter.catchUp(ctx)
                    com.notedrop.app.sync.SyncEvents.post("Saving every note into the vault…")
                }) { Text("Save all notes into the vault again") }
            }

            HorizontalDivider()
            Section("Handwriting → LaTeX")
            Text("Uses Claude (claude-opus-5-5) through your own Anthropic API key. Only the selection or page you " +
                "convert is sent. Each conversion is billed to your API account (typically a few cents per page).",
                style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(apiKey, { apiKey = it; prefs.apiKey = it },
                label = { Text("Anthropic API key") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.widthIn(min = 420.dp))
            ConvertAllRow(apiKey)

            HorizontalDivider()
            Section("Pen")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(fingerDraws, { fingerDraws = it; prefs.fingerDraws = it })
                Spacer(Modifier.width(12.dp))
                Text("Draw with finger (otherwise fingers scroll and zoom, and only the S Pen writes)")
            }
            Text("Tip: hold the S Pen side button to erase while writing.", style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(24.dp))
        }
    }

    if (templateDialog) {
        TemplateDialog(
            title = "Default template",
            initial = runCatching { com.notedrop.app.model.Background.valueOf(prefs.defaultTemplate) }.getOrDefault(com.notedrop.app.model.Background.GRID),
            initialSpacing = prefs.defaultSpacing, showPageTargets = false, initialTabletSize = prefs.pageSize != "A4",
            onDismiss = { templateDialog = false },
        ) { bg, sp, _, _, tablet ->
            prefs.defaultTemplate = bg.name; prefs.defaultSpacing = sp; prefs.pageSize = if (tablet) "TABLET" else "A4"
            templateDialog = false
        }
    }
}

@Composable
private fun Section(title: String) = Text(title, style = MaterialTheme.typography.titleMedium)

/** "Convert all notes": every handwritten page not yet converted, with progress and a Stop button. */
@Composable
private fun ConvertAllRow(apiKey: String) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val view = androidx.compose.ui.platform.LocalView.current
    var plan by remember { mutableStateOf<List<com.notedrop.app.latex.BatchLatex.Todo>?>(null) }
    var running by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var status by remember { mutableStateOf("") }
    var finished by remember { mutableStateOf<String?>(null) }

    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(enabled = apiKey.isNotBlank() && running == null, onClick = {
            scope.launch { plan = kotlinx.coroutines.withContext(Dispatchers.IO) { com.notedrop.app.latex.BatchLatex.plan() } }
        }) { Text("Convert all notes to LaTeX") }
        Text("Every handwritten page not converted yet, one request per page.", style = MaterialTheme.typography.bodySmall)
    }

    plan?.let { todo ->
        val pages = todo.sumOf { it.pages.size }
        AlertDialog(
            onDismissRequest = { if (running == null) plan = null },
            title = { Text("Convert all notes to LaTeX") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    when {
                        running != null -> {
                            Text(status)
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text("Keep SciNotes open; Stop keeps the pages done so far, and the next run continues from there.",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        finished != null -> Text(finished!!)
                        pages == 0 -> Text("Every handwritten page is already converted.")
                        else -> {
                            Text("$pages pages in ${todo.size} notes will be sent to Claude, one request each, billed to your API key.")
                            todo.forEach { Text("• ${it.title}: ${it.pages.size} page${if (it.pages.size == 1) "" else "s"}", style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
            },
            confirmButton = {
                when {
                    running != null -> TextButton({ running?.cancel() }) { Text("Stop") }
                    finished != null || pages == 0 -> TextButton({ plan = null; finished = null }) { Text("Done") }
                    else -> TextButton({
                        view.keepScreenOn = true
                        status = "Starting…"
                        running = scope.launch {
                            val msg = try {
                                val n = com.notedrop.app.latex.BatchLatex.run(ctx, apiKey, todo) { done, total, title ->
                                    status = if (title.isEmpty()) "Finishing…" else "Page ${done + 1} of $total · $title"
                                }
                                "Converted $n page${if (n == 1) "" else "s"}. Each note's LaTeX is saved next to its PDF in the vault (.tex)."
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                "Stopped. The pages converted so far are saved."
                            } catch (e: com.notedrop.app.latex.LatexClient.LatexException) {
                                "Stopped: ${e.message} The pages converted so far are saved."
                            } catch (e: Exception) {
                                "Stopped: ${e.message ?: "conversion failed"}. The pages converted so far are saved."
                            }
                            view.keepScreenOn = false
                            finished = msg
                            running = null
                        }
                    }) { Text("Convert $pages pages") }
                }
            },
            dismissButton = { if (running == null && finished == null && pages > 0) TextButton({ plan = null }) { Text("Cancel") } },
        )
    }
}

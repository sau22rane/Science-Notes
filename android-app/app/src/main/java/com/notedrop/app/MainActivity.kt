package com.notedrop.app

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.notedrop.app.model.NoteStore
import com.notedrop.app.sync.Prefs
import com.notedrop.app.ui.EditorScreen
import com.notedrop.app.ui.LibraryScreen
import com.notedrop.app.ui.SettingsScreen

class NoteDropApp : Application() {
    override fun onCreate() {
        super.onCreate()
        NoteStore.init(this)
        com.notedrop.app.render.PageRenderer.init(this)
        com.notedrop.app.model.BookStore.init(this)
        com.notedrop.app.sync.MacLink.init(this)
        val prefs = Prefs(this)
        com.notedrop.app.ui.Appearance.load(prefs)
        // Syncthing syncs the vault now; drop the old Mac-upload jobs if any are still scheduled.
        androidx.work.WorkManager.getInstance(this).cancelAllWork()
        com.notedrop.app.model.Exporter.catchUp(this)
        // Handwriting recognition (ML Kit) was removed: delete its downloaded model and caches.
        Thread {
            listOf("mlkit_digital_ink_recognition", "mdd_pds_config").forEach { java.io.File(filesDir, it).deleteRecursively() }
            noBackupFilesDir.listFiles()?.filter { it.name.contains("mlkit", true) || it.name.startsWith("com.google.mlkit") }?.forEach { it.deleteRecursively() }
        }.start()
    }
}

class MainActivity : ComponentActivity() {
    /** A notedrop:// link to open, as a screen route ("note:<id>#<page id>"). */
    private val deepLink = mutableStateOf<String?>(null)

    private fun handle(intent: android.content.Intent?) {
        val uri = intent?.data ?: return
        if (uri.scheme != "notedrop" || uri.host != "open") return
        val id = uri.getQueryParameter("note")?.takeIf { it.isNotBlank() } ?: return
        if (com.notedrop.app.model.NoteStore.index.value.notes.none { it.id == id }) return
        val page = uri.getQueryParameter("page")?.takeIf { it.isNotBlank() }
        deepLink.value = "note:$id" + (page?.let { "#$it" } ?: "")
    }

    // The Mac app can reach the tablet while SciNotes is on screen (and a minute after).
    override fun onStart() { super.onStart(); com.notedrop.app.sync.MacLink.onForeground(this) }
    override fun onStop() { super.onStop(); com.notedrop.app.sync.MacLink.onBackground() }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
        setContent {
            val dark = com.notedrop.app.ui.Appearance.isDark()
            DisposableEffect(dark) {
                val style = if (dark) androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                            else androidx.activity.SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
                onDispose {}
            }
            com.notedrop.app.ui.NoteDropTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
                        App(deepLink)
                        com.notedrop.app.ui.SyncToast(Modifier.align(androidx.compose.ui.Alignment.BottomCenter))
                    }
                }
            }
        }
    }
}

/** Tiny navigator: "library", "settings", "note:<id>" or "note:<id>@<page>". */
@Composable
private fun App(deepLink: MutableState<String?>) {
    var screen by rememberSaveable { mutableStateOf("library") }
    // A notedrop:// link (e.g. tapped in Obsidian) opens its note and page.
    LaunchedEffect(deepLink.value) { deepLink.value?.let { screen = it; deepLink.value = null } }
    // A book opened on the Mac: its notes open here (unless they already are).
    val macOpen by com.notedrop.app.sync.MacLink.openRequest.collectAsState()
    LaunchedEffect(macOpen) {
        val (notes, bookId) = macOpen ?: return@LaunchedEffect
        if (!screen.startsWith("note:$notes") && !screen.startsWith("book:$bookId")) screen = "note:$notes"
        com.notedrop.app.sync.MacLink.opened()
    }
    when {
        screen == "settings" -> {
            BackHandler { screen = "library" }
            SettingsScreen(onBack = { screen = "library" })
        }
        screen.startsWith("note:") -> {
            // "note:<id>", "note:<id>@<page index>" (search result) or "note:<id>#<page id>" (link)
            val rest = screen.removePrefix("note:")
            val id = rest.substringBefore("@").substringBefore("#")
            val page = rest.substringAfter("@", "").toIntOrNull() ?: -1
            val pageId = rest.substringAfter("#", "").ifBlank { null }
            // key(): following a link to another note starts a fresh editor for it.
            key(rest) {
                EditorScreen(noteId = id, startPage = page, startPageId = pageId, onClose = { screen = "library" },
                    onOpenNote = { other, p -> screen = "note:$other@$p" },
                    onOpenBook = { b, p -> screen = "book:$b@$p" })
            }
        }
        screen.startsWith("book:") -> {
            // "book:<id>" or "book:<id>@<book page>": the book with its notes beside it.
            val rest = screen.removePrefix("book:")
            val id = rest.substringBefore("@")
            val bp = rest.substringAfter("@", "").toIntOrNull() ?: -1
            val notesId = remember(id) { com.notedrop.app.model.BookStore.notesFor(id) }
            if (notesId == null) LaunchedEffect(Unit) { screen = "library" }
            else key(rest) {
                EditorScreen(noteId = notesId, showBook = true, bookStartPage = bp, bookId = id, onClose = { screen = "library" },
                    onOpenNote = { other, p -> screen = "note:$other@$p" },
                    onOpenBook = { b, p -> screen = "book:$b@$p" })
            }
        }
        screen == "review" -> {
            BackHandler { screen = "library" }
            com.notedrop.app.ui.ReviewScreen(onBack = { screen = "library" }, onOpenPage = { id, p -> screen = "note:$id@$p" })
        }
        else -> LibraryScreen(
            onOpen = { screen = "note:$it" },
            onSettings = { screen = "settings" },
            onReview = { screen = "review" },
            onOpenBook = { screen = "book:$it" },
        )
    }
}

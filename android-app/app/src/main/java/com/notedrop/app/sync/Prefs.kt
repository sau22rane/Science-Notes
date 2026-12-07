package com.notedrop.app.sync

import android.content.Context
import android.net.Uri

/** Small wrapper around SharedPreferences for settings. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("notedrop", Context.MODE_PRIVATE)

    /** Your Anthropic API key, for handwriting -> LaTeX. Stored only in this app's private storage. */
    var apiKey: String
        get() = sp.getString("api_key", "") ?: ""
        set(v) = sp.edit().putString("api_key", v.trim()).apply()

    /** Type as you write: each finished word is read on the Tab and replaced by text if the model is sure. */
    var liveType: Boolean
        get() = sp.getBoolean("live_type", false)
        set(v) = sp.edit().putBoolean("live_type", v).apply()

    var fingerDraws: Boolean
        get() = sp.getBoolean("finger_draws", false)
        set(v) = sp.edit().putBoolean("finger_draws", v).apply()

    /** "dark" (default), "light" or "system". */
    var theme: String
        get() = sp.getString("theme", "dark") ?: "dark"
        set(v) = sp.edit().putString("theme", v).apply()

    /** In a dark theme, show pages inverted (dark paper). */
    var darkPages: Boolean
        get() = sp.getBoolean("dark_pages", true)
        set(v) = sp.edit().putBoolean("dark_pages", v).apply()

    /** On-screen paper tone for light pages: "white", "cream" or "sepia". */
    var paperTone: String
        get() = sp.getString("paper_tone", "white") ?: "white"
        set(v) = sp.edit().putString("paper_tone", v).apply()

    /** Template for new notes. */
    var defaultTemplate: String
        get() = sp.getString("template", "GRID") ?: "GRID"
        set(v) = sp.edit().putString("template", v).apply()

    /** Ruling spacing for new notes, in page units (0 = template default). */
    var defaultSpacing: Float
        // New key: the 5.5 mm default replaces whatever the old default was.
        get() = sp.getFloat("spacing_v2", 0f)
        set(v) = sp.edit().putFloat("spacing_v2", v).apply()

    /** "TABLET" (pages shaped like the screen, default) or "A4". */
    var pageSize: String
        get() = sp.getString("page_size", "TABLET") ?: "TABLET"
        set(v) = sp.edit().putString("page_size", v).apply()

    /** "VERTICAL" (scroll) or "HORIZONTAL" (flip left/right like a book). */
    var pageLayout: String
        get() = sp.getString("page_layout", "VERTICAL") ?: "VERTICAL"
        set(v) = sp.edit().putString("page_layout", v).apply()

    /** Book mode: turn pages with a page curl (true) or slide one page (false). */
    var pageCurl: Boolean
        get() = sp.getBoolean("page_curl", true)
        set(v) = sp.edit().putBoolean("page_curl", v).apply()
    /** The code in the book-on-laptop address: made once and kept, so the laptop's bookmark keeps working. */
    val shareToken: String
        get() = sp.getString("share_token", null) ?: com.notedrop.app.sync.BookShare.newToken().also { sp.edit().putString("share_token", it).apply() }
    /** Books: turn pages (true) or scroll (false). */
    var bookPaged: Boolean
        get() = sp.getBoolean("book_paged", true)
        set(v) = sp.edit().putBoolean("book_paged", v).apply()

    /** Last pen and highlighter sizes: the next note starts with them. */
    var penWidth: Float
        get() = sp.getFloat("pen_width", 3.5f)
        set(v) = sp.edit().putFloat("pen_width", v).apply()
    /** Last pen colour, and the pen colours picked most recently (newest first, as RRGGBB). */
    var penColor: Int
        get() = sp.getInt("pen_color", 0xFF1A1A1A.toInt())
        set(v) = sp.edit().putInt("pen_color", v).apply()
    var recentPenColors: String
        get() = sp.getString("recent_pen_colors", "") ?: ""
        set(v) = sp.edit().putString("recent_pen_colors", v).apply()
    var highlighterWidth: Float
        get() = sp.getFloat("hl_width", 24f)
        set(v) = sp.edit().putFloat("hl_width", v).apply()

    /** The Obsidian vault folder on this tablet (Syncthing syncs it with the Mac); PDFs are written into it. */
    var vaultUri: Uri?
        get() = sp.getString("vault", null)?.let(Uri::parse)
        set(v) = sp.edit().putString("vault", v?.toString()).apply()

    /** The vault every note has been exported to (a new vault gets all notes once). */
    var vaultExported: String?
        get() = sp.getString("vault_exported", null)
        set(v) = sp.edit().putString("vault_exported", v).apply()

    /** Open notes in reading mode (no edits) — the last choice is kept. */
    var readingMode: Boolean
        get() = sp.getBoolean("reading_mode", false)
        set(v) = sp.edit().putBoolean("reading_mode", v).apply()
}

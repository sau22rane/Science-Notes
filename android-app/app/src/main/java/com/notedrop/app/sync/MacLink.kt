package com.notedrop.app.sync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.notedrop.app.model.A4_HEIGHT
import com.notedrop.app.model.Background
import com.notedrop.app.model.Book
import com.notedrop.app.model.BookStore
import com.notedrop.app.model.Ink
import com.notedrop.app.model.PinRef
import com.notedrop.app.model.Stroke
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The Mac link's message format, kept pure so it can be unit-tested. */
object MacProtocol {
    /** Where the shared key lives in the vault (Syncthing carries it to the Mac). */
    const val KEY_PATH = ".scinotes/link.key"

    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    fun unhex(s: String): ByteArray? = runCatching { ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }.getOrNull()

    /** The Mac proves it can read the vault: HMAC-SHA256 of the tablet's nonce with the key. */
    fun proof(key: ByteArray, nonce: String): String =
        hex(Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(nonce.toByteArray()))

    fun checkProof(key: ByteArray, nonce: String, proof: String): Boolean =
        MessageDigest.isEqual(proof(key, nonce).toByteArray(), proof.lowercase().toByteArray())

    /** A stroke for the Mac: highlighter or not, colour, width and x,y pairs (book units, 1000 across). */
    fun stroke(s: Stroke): JsonObject = buildJsonObject {
        put("id", s.id.toString()); put("h", s.ink == Ink.HIGHLIGHTER); put("c", s.color); put("w", s.width)
        put("p", buildJsonArray {
            for (i in 0 until s.pointCount) {
                add(JsonPrimitive(Math.round(s.points[i * 3] * 10) / 10f)); add(JsonPrimitive(Math.round(s.points[i * 3 + 1] * 10) / 10f))
            }
        })
    }

    /** A stroke made on the Mac (a highlight): x,y pairs in book units. */
    fun parseStroke(o: JsonObject): Stroke? {
        val p = (o["p"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.content.toFloatOrNull() } ?: return null
        if (p.size < 4 || p.size % 2 != 0 || p.size > 20_000) return null
        val n = p.size / 2
        val pts = FloatArray(n * 3) { i -> when (i % 3) { 0 -> p[i / 3 * 2]; 1 -> p[i / 3 * 2 + 1]; else -> 0.5f } }
        val hl = o["h"]?.jsonPrimitive?.content != "false"
        val color = o["c"]?.jsonPrimitive?.content?.toLongOrNull()?.toInt() ?: 0x55FFD54F
        val width = o["w"]?.jsonPrimitive?.content?.toFloatOrNull()?.coerceIn(0.5f, 120f) ?: 24f
        return Stroke(com.notedrop.app.model.newId(), if (hl) Ink.HIGHLIGHTER else Ink.PEN, color, width, pts)
    }

    fun inkMessage(pages: Map<Int, List<Stroke>>): JsonObject = buildJsonObject {
        put("t", "ink")
        putJsonObject("pages") { pages.forEach { (p, list) -> put(p.toString(), JsonArray(list.map { stroke(it) })) } }
    }

    fun pinsMessage(pins: Map<Int, List<PinRef>>): JsonObject = buildJsonObject {
        put("t", "pins")
        putJsonObject("badges") { pins.forEach { (p, refs) -> put(p.toString(), refs.size) } }
        putJsonObject("rects") {
            pins.forEach { (p, refs) ->
                val r = refs.mapNotNull { it.pin.rect }
                if (r.isNotEmpty()) put(p.toString(), JsonArray(r.map { q -> JsonArray(q.map { JsonPrimitive(it) }) }))
            }
        }
    }

    /** The course a vault path belongs to: its top folder, if that's one of the vault's courses. */
    fun courseOf(path: String, courses: List<String>): String =
        path.split('/').takeIf { it.size > 1 }?.first()?.takeIf { it in courses } ?: ""

    fun titleOf(path: String): String = path.substringAfterLast('/').let { if (it.endsWith(".pdf", true)) it.dropLast(4) else it }
}

/**
 * The link to the Science Notes Mac app. While Science Notes is open (and for a minute after), it listens on
 * the Wi‑Fi and announces itself ("_scinotes._tcp"), so the Mac finds it without an address.
 * The Mac proves it shares the vault by answering a challenge with the key in .scinotes/link.key.
 * When the Mac opens a PDF from the vault, its notes open here (the book is added first if it's
 * new) and the two stay in step through a [MacSession].
 */
object MacLink {
    const val TYPE = "_scinotes._tcp."
    const val PORT = 8766

    private val main = Handler(Looper.getMainLooper())
    private val stopTask = Runnable { stop() }
    private var server: ServerSocket? = null
    private var nsd: NsdManager? = null
    private var registration: NsdManager.RegistrationListener? = null
    @Volatile private var conn: Conn? = null

    private val _session = MutableStateFlow<MacSession?>(null)
    /** The book the Mac has open with its notes here, if any. */
    val session: StateFlow<MacSession?> = _session
    private val _open = MutableStateFlow<Pair<String, String>?>(null)
    /** Notes (id, book id) the Mac asked for: the app opens them, then calls [opened]. */
    val openRequest: StateFlow<Pair<String, String>?> = _open
    fun opened() { _open.value = null }

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * The open note, ready to take a picture cut out of the Mac's screen ("Send to Notes" after the
     * Mac's screen lasso). Set by the editor while it's on screen; it gets the image bytes (PNG)
     * on the main thread and returns false if it couldn't place them.
     */
    @Volatile var shotReceiver: ((ByteArray) -> Boolean)? = null

    /** The largest picture the Mac may send, as base64 in one line. */
    const val MAX_SHOT_CHARS = 24_000_000

    /** Science Notes came to the screen. */
    fun onForeground(ctx: Context) {
        main.removeCallbacks(stopTask)
        if (server == null) start(ctx.applicationContext)
    }

    /** Science Notes left the screen: stop listening after a minute (a quick switch keeps the link). */
    fun onBackground() { main.removeCallbacks(stopTask); main.postDelayed(stopTask, 60_000) }

    @Synchronized private fun start(ctx: Context) {
        if (server != null || Vault.root(ctx) == null) return
        val ss = runCatching {
            ServerSocket().apply { reuseAddress = true; runCatching { bind(InetSocketAddress(PORT)) }.getOrElse { bind(InetSocketAddress(0)) } }
        }.getOrNull() ?: return
        server = ss
        Thread({
            val key = runCatching { loadOrMakeKey(ctx) }.getOrNull()
            if (key == null) { stop(); return@Thread }
            advertise(ctx, ss.localPort)
            while (!ss.isClosed) {
                val s = runCatching { ss.accept() }.getOrNull() ?: break
                Conn(s, key).start()
            }
        }, "mac-link").apply { isDaemon = true }.start()
    }

    @Synchronized fun stop() {
        main.removeCallbacks(stopTask)
        runCatching { registration?.let { nsd?.unregisterService(it) } }
        registration = null
        runCatching { server?.close() }
        server = null
        conn?.close()
    }

    private fun advertise(ctx: Context, port: Int) {
        val mgr = ctx.getSystemService(NsdManager::class.java) ?: return
        val info = NsdServiceInfo().apply { serviceName = "Science Notes on ${Build.MODEL}"; serviceType = TYPE; this.port = port }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) {}
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        synchronized(this) {
            if (server == null) return
            nsd = mgr; registration = l
            runCatching { mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, l) }
        }
    }

    /** The shared key, from the vault, or a new one written there for the Mac to pick up. */
    private fun loadOrMakeKey(ctx: Context): ByteArray? {
        Vault.readText(ctx, MacProtocol.KEY_PATH)?.trim()?.takeIf { it.length >= 32 }?.let { MacProtocol.unhex(it)?.let { k -> return k } }
        val k = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return if (Vault.writeText(ctx, MacProtocol.KEY_PATH, MacProtocol.hex(k) + "\n")) k else null
    }

    /** One connection from a Mac. */
    class Conn(private val s: Socket, private val key: ByteArray) : Thread("mac-conn") {
        private val out = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
        private val nonce = MacProtocol.hex(ByteArray(16).also { SecureRandom().nextBytes(it) })
        @Volatile var authed = false; private set
        @Volatile var macName = "the Mac"; private set
        @Volatile var alive = true; private set

        init { isDaemon = true }

        /** Messages go out on their own thread: the screen calls [send], and Android forbids network use on its thread. */
        private val writer = java.util.concurrent.Executors.newSingleThreadExecutor()

        fun send(o: JsonObject) = send { o }

        /** Builds the message on the writer thread too, so packing a page's ink never costs the screen a frame. */
        fun send(build: () -> JsonObject) {
            if (!alive) return
            runCatching {
                writer.execute {
                    if (alive) runCatching { val text = build().toString(); out.write(text); out.write("\n"); out.flush() }.onFailure { close() }
                }
            }
        }

        fun close() { alive = false; runCatching { s.close() }; writer.shutdown() }

        override fun run() {
            runCatching {
                s.soTimeout = 75_000 // the Mac says something at least every 20 s
                val input = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                send(buildJsonObject { put("t", "hello"); put("nonce", nonce); put("device", Build.MODEL); put("v", 1) })
                while (alive) {
                    val line = input.readLine() ?: break
                    if (line.length > MAX_SHOT_CHARS) break
                    val m = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                    handle(m)
                }
            }
            close()
            if (conn === this) conn = null
            _session.value?.takeIf { it.conn === this }?.ended("The Mac disconnected")
        }

        private fun str(m: JsonObject, k: String) = m[k]?.jsonPrimitive?.content
        private fun int(m: JsonObject, k: String) = m[k]?.jsonPrimitive?.intOrNull

        private fun handle(m: JsonObject) {
            val t = str(m, "t")
            if (!authed) {
                if (t == "auth" && MacProtocol.checkProof(key, nonce, str(m, "proof") ?: "")) {
                    authed = true; macName = str(m, "name")?.take(60) ?: macName
                    conn?.takeIf { it !== this }?.close() // one Mac at a time: the newest wins
                    conn = this
                    send(buildJsonObject { put("t", "ready"); put("device", Build.MODEL) })
                } else {
                    send(buildJsonObject { put("t", "error"); put("msg", "The link key doesn't match. Let Syncthing finish syncing the vault, then try again.") })
                    close()
                }
                return
            }
            when (t) {
                "ping" -> send(buildJsonObject { put("t", "pong") })
                "shot" -> shot(m)
                "open" -> {
                    val path = str(m, "path") ?: return
                    val page = int(m, "page") ?: 0
                    openFromMac(path, page)
                }
                "page" -> int(m, "p")?.let { p -> _session.value?.takeIf { it.conn === this }?.fromMac(p) }
                "notes" -> int(m, "p")?.let { p -> _session.value?.takeIf { it.conn === this }?.notesFromMac(p) }
                "close" -> _session.value?.takeIf { it.conn === this }?.ended("The Mac closed the book")
                "ink+" -> {
                    val p = int(m, "p") ?: return
                    val list = (m["strokes"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(MacProtocol::parseStroke) } ?: return
                    _session.value?.takeIf { it.conn === this }?.inkFromMac(p, list)
                }
                "unink" -> {
                    val p = int(m, "p") ?: return
                    val id = str(m, "id")?.toLongOrNull() ?: return
                    _session.value?.takeIf { it.conn === this }?.uninkFromMac(p, id)
                }
                "passage" -> {
                    val p = int(m, "p") ?: return
                    val r = (m["rect"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.content.toFloatOrNull() }
                        ?.takeIf { it.size == 4 && it.all { v -> v in -0.01f..1.01f } } ?: return
                    _session.value?.takeIf { it.conn === this }?.passageFromMac(p, r.map { it.coerceIn(0f, 1f) })
                }
            }
        }

        /** A picture from the Mac's screen lasso: placed on the page open here, and the Mac is told. */
        private fun shot(m: JsonObject) {
            val id = str(m, "id") ?: ""
            fun reply(ok: Boolean, msg: String) = send(buildJsonObject { put("t", "shot-done"); put("id", id); put("ok", ok); put("msg", msg) })
            val bytes = runCatching { java.util.Base64.getDecoder().decode(str(m, "png") ?: "") }.getOrNull()
            if (bytes == null || bytes.size < 8) { reply(false, "The picture didn't arrive whole. Try again."); return }
            main.post {
                val r = shotReceiver
                when {
                    r == null -> reply(false, "Open a note on the tablet first, then send it again.")
                    runCatching { r(bytes) }.getOrDefault(false) -> reply(true, "Sent to the page open on the tablet.")
                    else -> reply(false, "The tablet couldn't place the picture (switch out of reading mode?).")
                }
            }
        }

        private fun openFromMac(path: String, page: Int) {
            val ctx = appCtx ?: return
            val book = runCatching { resolve(ctx, path) }.getOrNull()
            if (book == null) {
                send(buildJsonObject { put("t", "error"); put("msg", "The tablet can't find $path in its copy of the vault yet. Let Syncthing finish syncing it, then open it again.") })
                return
            }
            val notes = BookStore.notesFor(book.id) ?: return
            val sess = MacSession(book, this, page.coerceIn(0, (book.pageCount - 1).coerceAtLeast(0)))
            _session.value?.let { if (it !== sess) it.replaced() }
            _session.value = sess
            _open.value = notes to book.id
            send(buildJsonObject { put("t", "opened"); put("path", path); put("title", book.title); put("page", sess.startPage); put("count", book.pageCount) })
        }
    }

    private fun sameBytes(ctx: Context, uri: android.net.Uri, file: java.io.File): Boolean {
        fun digest(open: () -> java.io.InputStream) = open().use { input ->
            val md = MessageDigest.getInstance("SHA-256"); val buf = ByteArray(1 shl 16)
            while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            md.digest()
        }
        return digest { ctx.contentResolver.openInputStream(uri)!! }.contentEquals(digest { file.inputStream() })
    }

    internal fun clear(s: MacSession) { if (_session.value === s) _session.value = null }

    @Volatile private var appCtx: Context? = null
    fun init(ctx: Context) { appCtx = ctx.applicationContext }

    /** The book for a vault path: one already added from there, or a new one added from the vault now. */
    fun resolve(ctx: Context, path: String): Book? {
        BookStore.books.value.filter { it.vaultPath == path || path in it.alsoAt }.minByOrNull { it.created }?.let { return it }
        val f = Vault.find(ctx, path) ?: return null
        // The same PDF may already be a book from another place (e.g. its copy in Books/): same
        // size first (cheap), then the same bytes. Remember this place so the check runs once.
        val len = f.length()
        BookStore.books.value.filter { BookStore.pdf(it.id).length() == len }.sortedBy { it.created }
            .firstOrNull { b -> runCatching { sameBytes(ctx, f.uri, BookStore.pdf(b.id)) }.getOrDefault(false) }
            ?.let { b -> BookStore.save(b.copy(alsoAt = b.alsoAt + path)); return BookStore.get(b.id) }
        val prefs = Prefs(ctx)
        val bg = runCatching { Background.valueOf(prefs.defaultTemplate) }.getOrDefault(Background.GRID)
        val h = if (prefs.pageSize != "A4") com.notedrop.app.ui.tabletHeight(ctx) else A4_HEIGHT
        val b = BookStore.import(ctx, f.uri, MacProtocol.titleOf(path), MacProtocol.courseOf(path, Vault.courses(ctx)), bg, prefs.defaultSpacing, h)
        BookStore.save(b.copy(vaultPath = path))
        return BookStore.get(b.id)
    }
}

/** A book open on the Mac with its notes on the tablet. */
class MacSession(override val book: Book, internal val conn: MacLink.Conn, override val startPage: Int) : BookRemote {
    override var listener: BookRemote.Listener? = null
    override val url: String? = null
    override val connected: Boolean get() = conn.alive
    override val where: String get() = conn.macName
    private val main = Handler(Looper.getMainLooper())
    private var ink: Map<Int, List<Stroke>> = emptyMap()
    private var pins: Map<Int, List<PinRef>>? = null
    @Volatile private var over = false

    override fun update(ink: Map<Int, List<Stroke>>, pins: Map<Int, List<PinRef>>) {
        if (over) return
        val changed = (this.ink.keys + ink.keys).filter { this.ink[it].orEmpty() != ink[it].orEmpty() }
        this.ink = ink
        if (changed.isNotEmpty()) conn.send { MacProtocol.inkMessage(changed.associateWith { ink[it].orEmpty() }) }
        updatePins(pins)
    }

    override fun updatePins(pins: Map<Int, List<PinRef>>) {
        if (over || pins == this.pins) return
        this.pins = pins
        conn.send { MacProtocol.pinsMessage(pins) }
    }

    override fun show(p: Int) { if (!over) conn.send(buildJsonObject { put("t", "goto"); put("p", p) }) }

    internal fun fromMac(p: Int) = main.post { if (!over) listener?.onPage(p) }
    internal fun notesFromMac(p: Int) = main.post { if (!over) listener?.onOpen(p) }
    internal fun inkFromMac(p: Int, list: List<Stroke>) = main.post { if (!over) listener?.onAddInk(p, list) }
    internal fun uninkFromMac(p: Int, id: Long) = main.post { if (!over) listener?.onRemoveInk(p, id) }
    internal fun passageFromMac(p: Int, rect: List<Float>) = main.post { if (!over) listener?.onPassage(p, rect) }

    /** Ended from the Mac's side. */
    internal fun ended(reason: String) {
        if (over) return
        over = true
        clearIfCurrent()
        main.post { listener?.onStopped(reason) }
    }

    /** Another book took its place (no message to the Mac: it asked for that). */
    internal fun replaced() {
        if (over) return
        over = true
        main.post { listener?.onStopped("") } // quietly: the other book's notes open next
    }

    /** Ended on the tablet (Stop, or leaving the notes): the Mac is told. */
    override fun close() {
        if (over) return
        over = true
        conn.send(buildJsonObject { put("t", "closed") })
        clearIfCurrent()
    }

    private fun clearIfCurrent() = MacLink.clear(this)
}

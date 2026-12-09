package com.notedrop.app.sync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.net.ConnectivityManager
import android.os.Handler
import android.os.Looper
import com.notedrop.app.model.Book
import com.notedrop.app.model.BookStore
import com.notedrop.app.model.Ink
import com.notedrop.app.model.PinRef
import com.notedrop.app.model.Stroke
import com.notedrop.app.render.PageRenderer
import com.notedrop.app.render.PdfPages
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.Executors

/** A request from the laptop: "GET /<token>/<what>?<query> HTTP/1.1". Pure, so it can be tested. */
sealed class ShareRoute {
    data object Viewer : ShareRoute()
    data object Info : ShareRoute()
    data class Wait(val rev: Long) : ShareRoute()
    data class Page(val index: Int, val width: Int) : ShareRoute()
    data class At(val page: Int) : ShareRoute()
    data class Open(val page: Int) : ShareRoute()
    data object NotFound : ShareRoute()

    companion object {
        fun parse(requestLine: String, token: String): ShareRoute {
            val parts = requestLine.split(' ')
            if (parts.size < 2 || parts[0] != "GET") return NotFound
            val path = parts[1].substringBefore('?')
            val query = parts[1].substringAfter('?', "").split('&').filter { '=' in it }
                .associate { it.substringBefore('=') to it.substringAfter('=') }
            if (path != "/$token" && !path.startsWith("/$token/")) return NotFound
            fun int(k: String) = query[k]?.toIntOrNull()
            return when (val rest = path.removePrefix("/$token")) {
                "", "/" -> Viewer
                "/info" -> Info
                "/wait" -> Wait(query["r"]?.toLongOrNull() ?: 0L)
                "/at" -> int("p")?.let { At(it) } ?: NotFound
                "/open" -> int("p")?.let { Open(it) } ?: NotFound
                else -> {
                    val i = rest.removePrefix("/p/").takeIf { rest.startsWith("/p/") }?.toIntOrNull()
                    // Widths come in steps, so a few renders serve every window size.
                    if (i == null) NotFound else Page(i, ((int("w") ?: 1200).coerceIn(400, 2400) + 199) / 200 * 200)
                }
            }
        }
    }
}

/**
 * Shows a book in a laptop's browser over Wi‑Fi while its notes stay on the tablet.
 *
 * A small web server on the tablet: the laptop opens http://<tablet>:<port>/<token>/ and gets a
 * page viewer. Turning pages there tells the tablet which page is open, so writing is pinned to it
 * as when the book is on the tablet; the tablet can send the laptop to a page; and the book's ink
 * and highlighted passages are drawn into the pages. Built to cost little: one long-poll instead
 * of polling, pages rendered on request at a few fixed widths, and it stops itself after
 * [IDLE_MS] without a visit from the laptop.
 */
class BookShare(ctx: Context, override val book: Book, val token: String, override var listener: BookRemote.Listener?) : BookRemote {
    override val where = "your laptop's browser"

    private val server = ServerSocket().apply {
        reuseAddress = true
        runCatching { bind(InetSocketAddress(PORT)) }.getOrElse { bind(InetSocketAddress(0)) }
        soTimeout = 60_000
    }
    val port: Int get() = server.localPort
    /** The address to type on the laptop, or null without Wi‑Fi. */
    override val url: String? = wifiAddress(ctx)?.let { "http://$it:$port/$token/" }

    private val pdf = PdfPages(BookStore.pdf(book.id), 1)
    private val sizes by lazy { pdf.sizesCached(File(BookStore.dir(book.id), "sizes.txt")) }
    private val pool = Executors.newFixedThreadPool(6)
    private val main = Handler(Looper.getMainLooper())
    private val lock = Object()
    private var rev = 1L
    private var page = book.lastPage
    private var gotoPage = -1
    private var gotoSeq = 0
    private var ink: Map<Int, List<Stroke>> = emptyMap()
    private var rects: Map<Int, List<List<Float>>> = emptyMap()
    private var badges: Map<Int, Int> = emptyMap()
    /** Bumped per page when its ink or highlights change, so the laptop refetches just that page. */
    private val vers = HashMap<Int, Int>()
    private val jpegs = object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?) = size > 8
    }
    @Volatile private var lastSeen = System.currentTimeMillis()
    @Volatile private var closed = false

    /** Whether the laptop has been in touch lately (its long-poll comes back every 25 s). */
    override val connected: Boolean get() = System.currentTimeMillis() - lastSeen < 40_000 && seenOnce
    @Volatile private var seenOnce = false

    init { Thread(::acceptLoop, "book-share").apply { isDaemon = true }.start() }

    /** The book's ink and the notes' pins changed (main thread). */
    override fun update(newInk: Map<Int, List<Stroke>>, pins: Map<Int, List<PinRef>>) = synchronized(lock) {
        val newRects = pins.mapValues { (_, refs) -> refs.mapNotNull { it.pin.rect } }.filterValues { it.isNotEmpty() }
        val newBadges = pins.mapValues { it.value.size }
        var changed = newBadges != badges
        (ink.keys + newInk.keys + rects.keys + newRects.keys).forEach { p ->
            if (ink[p].orEmpty() != newInk[p].orEmpty() || rects[p].orEmpty() != newRects[p].orEmpty()) { vers[p] = (vers[p] ?: 0) + 1; changed = true }
        }
        ink = newInk; rects = newRects; badges = newBadges
        if (changed) { rev++; lock.notifyAll() }
    }

    /** The notes' pins changed; the book's ink stays as it was. */
    override fun updatePins(pins: Map<Int, List<PinRef>>) = update(synchronized(lock) { ink }, pins)

    /** Sends the laptop to [p] (a pin was tapped on the tablet). */
    override fun show(p: Int) = synchronized(lock) { gotoPage = p; gotoSeq++; page = p; rev++; lock.notifyAll() }

    override fun close() {
        if (closed) return
        closed = true
        synchronized(lock) { lock.notifyAll() }
        runCatching { server.close() }
        pool.shutdown() // requests already running finish
        Thread { runCatching { pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS) }; pdf.close() }.start()
    }

    private fun acceptLoop() {
        while (!closed) {
            val s = try { server.accept() } catch (e: SocketTimeoutException) {
                if (System.currentTimeMillis() - lastSeen > IDLE_MS) { main.post { close(); listener?.onStopped("Stopped showing the book on the laptop (not used for 20 min)") }; return }
                continue
            } catch (e: IOException) { return }
            runCatching { pool.execute { handle(s) } }.onFailure { runCatching { s.close() } }
        }
    }

    private fun handle(sock: Socket) = runCatching {
        sock.use { s ->
            s.soTimeout = 10_000
            val input = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val line = input.readLine() ?: return@use
            while (true) { val h = input.readLine() ?: break; if (h.isEmpty()) break }
            val route = ShareRoute.parse(line, token)
            if (route != ShareRoute.NotFound) { lastSeen = System.currentTimeMillis(); seenOnce = true }
            val out = BufferedOutputStream(s.getOutputStream())
            when (route) {
                ShareRoute.Viewer -> send(out, 200, "text/html; charset=utf-8", VIEWER_HTML.toByteArray(), "no-store")
                ShareRoute.Info -> send(out, 200, JSON, info().toByteArray(), "no-store")
                is ShareRoute.Wait -> {
                    synchronized(lock) {
                        val end = System.currentTimeMillis() + 25_000
                        while (rev <= route.rev && !closed) {
                            val left = end - System.currentTimeMillis(); if (left <= 0) break
                            lock.wait(left)
                        }
                    }
                    send(out, 200, JSON, info().toByteArray(), "no-store")
                }
                is ShareRoute.Page -> {
                    val bytes = jpeg(route.index, route.width)
                    if (bytes == null) send(out, 404, "text/plain", "No such page".toByteArray(), "no-store")
                    else send(out, 200, "image/jpeg", bytes, "max-age=86400") // the URL carries the page's version
                }
                is ShareRoute.At -> {
                    val p = route.page.coerceIn(0, (sizes.size - 1).coerceAtLeast(0))
                    synchronized(lock) { page = p }
                    main.post { if (!closed) listener?.onPage(p) }
                    send(out, 204, "text/plain", ByteArray(0), "no-store")
                }
                is ShareRoute.Open -> {
                    main.post { if (!closed) listener?.onOpen(route.page) }
                    send(out, 204, "text/plain", ByteArray(0), "no-store")
                }
                ShareRoute.NotFound -> send(out, 404, "text/plain", "Not found".toByteArray(), "no-store")
            }
        }
    }

    private fun send(out: OutputStream, code: Int, type: String, body: ByteArray, cache: String) {
        val status = when (code) { 200 -> "OK"; 204 -> "No Content"; else -> "Not Found" }
        out.write(("HTTP/1.1 $code $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: $cache\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
        out.write(body); out.flush()
    }

    private fun info(): String = synchronized(lock) {
        buildJsonObject {
            put("id", book.id); put("title", book.title); put("count", sizes.size); put("rev", rev); put("page", page)
            put("goto", gotoPage); put("gotoSeq", gotoSeq)
            put("sizes", buildJsonArray { sizes.forEach { (w, h) -> add(buildJsonArray { add(JsonPrimitive(w)); add(JsonPrimitive(h)) }) } })
            putJsonObject("badges") { badges.forEach { (p, n) -> put(p.toString(), n) } }
            putJsonObject("vers") { vers.forEach { (p, v) -> put(p.toString(), v) } }
        }.toString()
    }

    private val hl = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x55FFD54F }
    private val hlStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.BUTT; strokeJoin = Paint.Join.ROUND
        xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
    }
    private val hlPath = android.graphics.Path()

    /** The page as a JPEG, with its writing, highlights and noted passages drawn in. */
    private fun jpeg(i: Int, w: Int): ByteArray? {
        if (i !in sizes.indices) return null
        val (key, strokes, boxes) = synchronized(lock) { Triple("$i@$w@${vers[i] ?: 0}", ink[i].orEmpty(), rects[i].orEmpty()) }
        synchronized(jpegs) { jpegs[key]?.let { return it } }
        val bmp = runCatching { pdf.renderSync(i, w) }.getOrNull() ?: return null
        val c = Canvas(bmp)
        val h = bmp.height.toFloat()
        boxes.forEach { q -> c.drawRoundRect(q[0] * w, q[1] * h, q[2] * w, q[3] * h, 6f, 6f, hl) }
        if (strokes.isNotEmpty()) synchronized(hlPath) {
            c.save(); c.scale(w / 1000f, w / 1000f)
            strokes.filter { it.ink == Ink.HIGHLIGHTER }.forEach { s ->
                if (s.pointCount == 0) return@forEach
                hlStroke.color = (s.color and 0x00FFFFFF) or 0xC0000000.toInt(); hlStroke.strokeWidth = s.width
                hlPath.rewind(); hlPath.moveTo(s.points[0], s.points[1])
                if (s.pointCount == 1) hlPath.lineTo(s.points[0] + 0.1f, s.points[1])
                for (k in 1 until s.pointCount) hlPath.lineTo(s.points[k * 3], s.points[k * 3 + 1])
                c.drawPath(hlPath, hlStroke)
            }
            strokes.filter { it.ink != Ink.HIGHLIGHTER }.forEach { PageRenderer.drawStroke(c, it.ink, it.color, it.width, it.points, it.pointCount) }
            c.restore()
        }
        val bytes = ByteArrayOutputStream(256 * 1024).also { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }.toByteArray()
        bmp.recycle()
        synchronized(jpegs) { jpegs[key] = bytes }
        return bytes
    }

    companion object {
        const val PORT = 8765
        const val IDLE_MS = 20 * 60_000L
        private const val JSON = "application/json; charset=utf-8"
        private const val ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"

        /** A random code for the address (kept in the settings, so the address stays the same). */
        fun newToken(): String = SecureRandom().let { r -> (1..6).map { ALPHABET[r.nextInt(ALPHABET.length)] }.joinToString("") }

        fun wifiAddress(ctx: Context): String? {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
            val nets = listOfNotNull(cm.activeNetwork) + cm.allNetworks.toList()
            return nets.asSequence().mapNotNull { cm.getLinkProperties(it) }.flatMap { it.linkAddresses.asSequence() }
                .map { it.address }.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
        }
    }
}

/** The laptop's page viewer: plain HTML and script, no downloads. */
private val VIEWER_HTML = """
<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Science Notes book</title>
<style>
:root{--desk:#202124;--bar:#2b2c30;--fg:#e8eaed;--muted:#9aa0a6;--accent:#39ff14}
*{box-sizing:border-box}html,body{margin:0;height:100%;background:var(--desk);color:var(--fg);font:14px system-ui,-apple-system,Segoe UI,sans-serif;overflow:hidden}
#bar{position:fixed;top:0;left:0;right:0;height:44px;display:flex;align-items:center;gap:10px;padding:0 12px;background:var(--bar);z-index:3;user-select:none}
#title{font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;flex:1}
#bar button{background:none;border:1px solid #5f6368;color:var(--fg);border-radius:16px;padding:4px 12px;cursor:pointer;font:inherit}
#bar button.on{border-color:var(--accent);color:var(--accent)}
#num{width:56px;background:#1b1c1f;color:var(--fg);border:1px solid #5f6368;border-radius:6px;padding:3px 6px;font:inherit;text-align:right}
#bar{transition:transform .2s}
.fs #bar{transform:translateY(-100%)}.fs.peek #bar{transform:none}
.fs #desk{top:0}
#desk{position:fixed;top:44px;left:0;right:0;bottom:0;display:flex;align-items:center;justify-content:center;gap:0}
.page{position:relative;background:#fff;box-shadow:0 2px 8px #0008}
.page img{display:block;width:100%;height:100%}
.dark .page img{filter:invert(1) hue-rotate(180deg)}
.dark .page{background:#2a2b2e}
.badge{position:absolute;top:8px;right:8px;background:#3d6fe0f0;color:#fff;font-weight:700;border-radius:14px;padding:3px 10px;cursor:pointer;border:0;font:inherit}
.spine{position:absolute;top:0;bottom:0;width:36px;margin-left:-18px;background:linear-gradient(90deg,#0000,#0003,#0000);pointer-events:none}
#msg{position:fixed;bottom:16px;left:50%;transform:translateX(-50%);background:#000c;padding:8px 14px;border-radius:8px;display:none;z-index:4}
.hint{color:var(--muted);white-space:nowrap}
</style></head><body>
<div id="bar"><span id="title">Loading…</span>
<button id="prev" title="Previous (←)">‹</button><span>p. <input id="num" inputmode="numeric"> <span id="of" class="hint"></span></span><button id="next" title="Next (→)">›</button>
<button id="two" title="Two pages side by side">Two pages</button><button id="drk" title="Dark pages">Dark</button><button id="fsb" title="Full screen (F)">Full screen</button>
<span class="hint">Writing on the tablet is pinned to this page</span></div>
<div id="desk"></div><div id="msg"></div>
<script>
const base=location.pathname.replace(/\/?$/,'/');
let info=null,page=0,two=localStorage.two!=='0',dark=localStorage.dark==='1',seq=-1,sent=-1,timer=0,shownVers='';
const ${'$'}=id=>document.getElementById(id), desk=${'$'}('desk');
function units(){const n=info.count;if(!two)return [...Array(n).keys()].map(i=>[i]);const u=[[0]];for(let i=1;i<n;i+=2)u.push(i+1<n?[i,i+1]:[i]);return u}
function unitOf(p){return units().findIndex(u=>u.includes(p))}
function wide(){return two&&innerWidth>innerHeight*1.05}
function render(){
  if(!info)return;const us=wide()?units():[...Array(info.count).keys()].map(i=>[i]);
  let ui=us.findIndex(u=>u.includes(page));if(ui<0)ui=0;const pages=us[ui];
  const fs=document.body.classList.contains('fs');
  const m=fs?6:16,aw=innerWidth-2*m,ah=innerHeight-(fs?0:44)-2*m;
  const asp=i=>{const s=info.sizes[i]||[1,1.4];return s[0]/s[1]};
  const slots=wide()?2:1;const sum=slots==2?Math.max(pages.reduce((a,i)=>a+asp(i),0),asp(pages[0])*2):asp(pages[0]);
  const h=Math.min(ah,aw/sum);
  const vers=pages.map(i=>i+':'+(info.vers[i]||0)+':'+(info.badges[i]||0)).join(',')+'|'+h+'|'+dark;
  if(vers===shownVers)return;shownVers=vers;
  desk.className=dark?'dark':'';desk.innerHTML='';
  // A lone page in a two-page view sits on its side of the spine: the cover right, the last page left.
  const pad=document.createElement('div');pad.style.width=(asp(pages[0])*h)+'px';const lone=slots==2&&pages.length==1;
  if(lone&&pages[0]===0)desk.appendChild(pad);
  pages.forEach((i,k)=>{const d=document.createElement('div');d.className='page';const w=asp(i)*h;d.style.width=w+'px';d.style.height=h+'px';
    const img=new Image();img.src=base+'p/'+i+'?w='+Math.ceil(w*devicePixelRatio)+'&v='+(info.vers[i]||0);img.alt='Page '+(i+1);d.appendChild(img);
    const n=info.badges[i];if(n){const b=document.createElement('button');b.className='badge';b.textContent='✎ '+n;b.title='Show these notes on the tablet';b.onclick=e=>{e.stopPropagation();fetch(base+'open?p='+i)};d.appendChild(b)}
    if(slots==2&&k==0&&pages.length==2){const s=document.createElement('div');s.className='spine';s.style.left=w+'px';d.appendChild(s)}
    desk.appendChild(d)});
  if(lone&&pages[0]!==0)desk.appendChild(pad);
  ${'$'}('num').value=page+1;${'$'}('of').textContent='of '+info.count;
  // Fetch the next pages ahead, at the same size, so turning is instant.
  const nx=us[ui+1];if(nx)nx.forEach(i=>{new Image().src=base+'p/'+i+'?w='+Math.ceil(asp(i)*h*devicePixelRatio)+'&v='+(info.vers[i]||0)});
  ${'$'}('two').classList.toggle('on',two);${'$'}('drk').classList.toggle('on',dark);
}
function go(p,tell=true){if(!info)return;page=Math.max(0,Math.min(info.count-1,p));shownVers='';render();
  if(tell){clearTimeout(timer);timer=setTimeout(()=>{if(sent!==page){sent=page;fetch(base+'at?p='+page).catch(()=>{})}},250)}}
function step(d){const us=wide()?units():null;if(!us)return go(page+d);const ui=unitOf(page)+d;if(ui>=0&&ui<us.length)go(us[ui][0])}
function msg(t){const e=${'$'}('msg');e.textContent=t||'';e.style.display=t?'block':'none'}
function apply(j){if(info&&j.id!==info.id){location.reload();return} // another book is shared at this address now
  const first=!info;info=j;if(first){${'$'}('title').textContent=j.title;document.title=j.title;page=j.page;seq=j.gotoSeq;sent=page;shownVers=''}
  if(j.gotoSeq!==seq){seq=j.gotoSeq;if(j.goto>=0){page=j.goto;sent=page;shownVers=''}}render()}
async function poll(){let r=0,fails=0;for(;;){try{const res=await fetch(base+(info?'wait?r='+r:'info'),{cache:'no-store'});if(!res.ok)throw 0;const j=await res.json();r=j.rev;fails=0;msg('');apply(j)}
  catch(e){fails++;msg('Can’t reach the tablet. Is Science Notes still sharing the book on the same Wi‑Fi? Retrying…');await new Promise(z=>setTimeout(z,Math.min(30000,2000*fails)))}}}
${'$'}('prev').onclick=()=>step(-1);${'$'}('next').onclick=()=>step(1);
${'$'}('two').onclick=()=>{two=!two;localStorage.two=two?'1':'0';shownVers='';render()};
${'$'}('drk').onclick=()=>{dark=!dark;localStorage.dark=dark?'1':'0';shownVers='';render()};
${'$'}('num').onchange=e=>{const v=parseInt(e.target.value);if(v)go(v-1)};
addEventListener('keydown',e=>{if(e.target.tagName==='INPUT')return;
  if(['ArrowRight','PageDown',' '].includes(e.key)){e.preventDefault();step(1)}else if(['ArrowLeft','PageUp'].includes(e.key)){e.preventDefault();step(-1)}
  else if(e.key==='Home')go(0);else if(e.key==='End')go(info.count-1);
  else if(e.key==='f'||e.key==='F')toggleFs()});
// Full screen: the pages fill the laptop's screen; the bar slides in when the mouse goes to the top.
function setFs(on){document.body.classList.toggle('fs',on);${'$'}('fsb').classList.toggle('on',on);${'$'}('fsb').textContent=on?'Exit full screen':'Full screen';shownVers='';render()}
// The pages fill the window at once; the browser's own full screen is asked for too (where allowed).
function toggleFs(){const on=!document.body.classList.contains('fs');setFs(on);
  if(on){if(document.fullscreenEnabled)document.documentElement.requestFullscreen().catch(()=>{})}
  else if(document.fullscreenElement)document.exitFullscreen().catch(()=>{})}
// Esc leaves the browser's full screen: leave ours with it.
document.addEventListener('fullscreenchange',()=>{if(!document.fullscreenElement&&document.body.classList.contains('fs'))setFs(false)});
${'$'}('fsb').onclick=toggleFs;
let peekT=0;addEventListener('mousemove',e=>{if(!document.body.classList.contains('fs'))return;
  if(e.clientY<48){document.body.classList.add('peek');clearTimeout(peekT);peekT=setTimeout(()=>document.body.classList.remove('peek'),2500)}});
desk.addEventListener('click',e=>{if(e.target.closest('.badge'))return;step(e.clientX>innerWidth/2?1:-1)});
let wheelAt=0;addEventListener('wheel',e=>{const t=Date.now();if(t-wheelAt<350||Math.abs(e.deltaY)<20)return;wheelAt=t;step(e.deltaY>0?1:-1)},{passive:true});
let rz=0;addEventListener('resize',()=>{clearTimeout(rz);rz=setTimeout(()=>{shownVers='';render()},200)});
poll();
</script></body></html>
""".trimIndent()

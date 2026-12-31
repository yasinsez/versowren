package com.leafmark.reader.reader

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.leafmark.reader.core.Book
import com.leafmark.reader.core.Content
import com.leafmark.reader.core.Engine
import com.leafmark.reader.core.Hit
import com.leafmark.reader.core.Mark
import com.leafmark.reader.core.TocItem
import com.leafmark.reader.core.objects
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLConnection

private const val ORIGIN = "https://book.leafmark.invalid"

/** The system's floating copy/share bar is replaced by the reader's own, so give it nothing to show. */
class BookWebView(c: Context) : WebView(c) {
    override fun startActionMode(cb: ActionMode.Callback, type: Int): ActionMode? = super.startActionMode(object : ActionMode.Callback2() {
        override fun onCreateActionMode(m: ActionMode, menu: Menu) = cb.onCreateActionMode(m, menu).also { menu.clear() }
        override fun onPrepareActionMode(m: ActionMode, menu: Menu): Boolean { cb.onPrepareActionMode(m, menu); menu.clear(); return true }
        override fun onActionItemClicked(m: ActionMode, i: MenuItem) = false
        override fun onDestroyActionMode(m: ActionMode) = cb.onDestroyActionMode(m)
    }, type)
}

@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class HtmlView(private val ctx: Context, book: Book, scope: CoroutineScope, private val dir: File, private val content: Content, private val dark: () -> Boolean) : ReadView(book, scope), Speaker.Source {
    override val toc = content.toc.filter { chapterOf(it.href) >= 0 }
    override val canSearch = true
    override val canSpeak = true
    private val before = content.chapters.runningFold(0) { a, c -> a + c.chars }
    private val total = before.last().coerceAtLeast(1)
    private var speed = 1100
    private var loaded = -1
    private var pageReady = false
    /** Set once the script runs in the page last asked for; anything heard before that is from the page being left. */
    private var begun = false
    /** The chapter being opened was asked for by the reader or the voice, so arriving there counts as reading. */
    private var arriving = false
    private var lastPlace = -1
    private var speakNext = false
    var failed: (String) -> Unit = {}

    val web = BookWebView(ctx).apply {
        settings.apply { javaScriptEnabled = true; blockNetworkLoads = true; allowFileAccess = false; allowContentAccess = false; setSupportZoom(false); domStorageEnabled = false }
        addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (or > ol && (r - l != or - ol || b - t != ob - ot)) post { restyle() } }
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addJavascriptInterface(Host(), "Host")
        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest) = serve(r.url)
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) = true
            override fun onPageFinished(v: WebView, url: String) { if (url.startsWith("$ORIGIN/b/") && loaded == chapter) begin() }
            override fun onRenderProcessGone(v: WebView, d: RenderProcessGoneDetail): Boolean { failed("The page could not be displayed. Please open the book again."); return true }
        }
    }

    init {
        chapter = chapter.coerceIn(content.chapters.indices)
        scope.launch { speed = withContext(Dispatchers.IO) { lib.db.speed(book.id) } }
        loadMarks()
    }
    fun start() { if (loaded < 0) load(chapter, offset, false) }

    private fun chapterOf(href: String): Int { val p = href.substringBefore('#'); return content.chapters.indexOfFirst { it.href == p }.let { if (it >= 0) it else content.chapters.indexOfFirst { c -> c.href.equals(p, true) } } }
    private fun blocked() = WebResourceResponse("text/plain", "utf-8", 404, "Not found", emptyMap(), ByteArrayInputStream(ByteArray(0)))

    private fun serve(u: Uri): WebResourceResponse {
        if (u.host != Uri.parse(ORIGIN).host) return blocked()
        val p = u.path.orEmpty()
        val (base, rel) = when { p.startsWith("/b/") -> File(dir, "r") to p.drop(3); p.startsWith("/font/") -> lib.fonts to p.drop(6); else -> return blocked() }
        var f = File(base, rel)
        if (!f.exists()) f = findIgnoringCase(base, rel) ?: return blocked()
        if (!f.canonicalPath.startsWith(base.canonicalPath + "/") || !f.isFile) return blocked()
        val ext = f.extension.lowercase()
        val mime = when (ext) { "html", "htm", "xhtml", "xml" -> "text/html"; "css" -> "text/css"; "svg" -> "image/svg+xml"; "ttf", "otf", "woff", "woff2" -> "font/$ext"; "webp" -> "image/webp"; else -> URLConnection.guessContentTypeFromName(f.name) ?: "application/octet-stream" }
        // Books are untrusted: their own scripts, frames, forms and any network access are refused.
        val csp = "default-src 'none'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; font-src 'self' data:; media-src 'self'; connect-src 'self'; form-action 'none'; base-uri 'none'"
        return WebResourceResponse(mime, if (mime.startsWith("text/")) "utf-8" else null, 200, "OK", mapOf("Content-Security-Policy" to csp, "Access-Control-Allow-Origin" to ORIGIN), f.inputStream())
    }
    private fun findIgnoringCase(base: File, rel: String): File? = rel.split('/').filter { it.isNotEmpty() && it != ".." }.fold(base as File?) { d, n -> d?.listFiles()?.firstOrNull { it.name.equals(n, true) } }

    // ---- page setup ----

    private var target: Any = 0
    private fun load(ch: Int, at: Any, reading: Boolean = true) {
        chapter = ch
        loaded = ch
        target = at
        arriving = reading
        begun = false
        pageReady = false
        clearSelection()
        val c = theme()
        web.setBackgroundColor(c.bg)
        web.settings.textZoom = 100
        web.loadUrl("$ORIGIN/b/" + Uri.encode(content.chapters[ch].href, "/"))
    }
    private fun theme() = pageTheme(prefs, dark())
    private fun js(s: String, cb: ((String) -> Unit)? = null) = web.evaluateJavascript(s, cb)
    private fun hex(c: Int) = "#%06x".format(c and 0xffffff)

    private var laidOut = 0 to 0
    private fun style(): JSONObject {
        val d = web.resources.displayMetrics.density
        val t = theme()
        val wide = web.width > web.height && web.width / d > 600
        val custom = prefs.font.removePrefix("file:").takeIf { prefs.font.startsWith("file:") }
        web.settings.textZoom = prefs.fontSize
        laidOut = web.width to web.height
        return JSONObject().put("width", (web.width / d).toDouble()).put("height", (web.height / d).toDouble()).put("paged", prefs.mode == "paged").put("columns", if (prefs.mode == "paged" && wide && prefs.twoColumns) 2 else 1).put("margin", prefs.margin)
            .put("top", 14).put("bottom", if (prefs.showFooter) 30 else 14)
            .put("bg", hex(t.bg)).put("fg", hex(t.fg)).put("accent", hex(t.accent)).put("light", !t.dark && prefs.theme == "day").put("dim", t.dark)
            .put("font", if (custom != null) "'lm-custom'" else when (prefs.font) { "sans" -> "sans-serif"; "mono" -> "monospace"; "condensed" -> "sans-serif-condensed"; "casual" -> "casual"; else -> "serif" })
            .put("line", prefs.lineHeight.toDouble()).put("gap", prefs.paragraphGap.toDouble()).put("indent", prefs.indent.toDouble()).put("spacing", prefs.letterSpacing.toDouble())
            .put("align", prefs.align).put("hyphens", prefs.hyphens).put("bold", prefs.bold).put("publisher", prefs.publisherStyle).put("animate", prefs.animate).put("edge", prefs.edgeBrightness).put("lang", book.language)
    }
    private fun fontCss(): String {
        val n = prefs.font.removePrefix("file:").takeIf { prefs.font.startsWith("file:") } ?: return ""
        val css = "@font-face{font-family:'lm-custom';src:url('$ORIGIN/font/${Uri.encode(n)}')}"
        return "(()=>{let e=document.getElementById('lm-font')||document.head.appendChild(Object.assign(document.createElement('style'),{id:'lm-font'}));if(e.textContent!==${JSONObject.quote(css)})e.textContent=${JSONObject.quote(css)}})();"
    }
    private fun marksJson() = JSONArray(marks.filter { it.kind == 1 && it.chapter == chapter }.map { JSONObject().put("id", it.id).put("start", it.start).put("end", it.end).put("color", it.color) })

    private fun begin() {
        if (web.width == 0) { web.post { begin() }; return }
        val script = ctx.assets.open("reader.js").use { it.readBytes().decodeToString() }
        begun = true
        js(fontCss() + script + ";LM.init(${style()},${target},${marksJson()});")
    }
    override fun restyle() { web.setBackgroundColor(theme().bg); if (pageReady) js(fontCss() + "LM.style(${style()})") }
    override fun marksChanged() { if (pageReady) js("LM.marks(${marksJson()})") }
    override fun clearSelection() { super.clearSelection(); if (pageReady) js("LM.clearSel()") }
    fun autoScroll(on: Boolean) { auto = on; js("LM.auto(${if (on && prefs.mode == "scroll") prefs.autoSpeed * 12 else 0})") }

    // ---- moving ----

    override fun turn(d: Int) { if (pageReady) js("LM.turn($d)") }
    private fun edge(d: Int) {
        val n = chapter + d
        if (n !in content.chapters.indices) { if (d > 0) { progress = 1f; footer = "The end"; read() }; return }
        load(n, if (d < 0) -1 else 0)
    }
    override fun go(chapter: Int, offset: Int, reading: Boolean) { val c = chapter.coerceIn(content.chapters.indices); if (c == this.chapter && pageReady) js("LM.goto($offset,$reading)") else load(c, offset, reading) }
    override fun goProgress(p: Float) {
        val want = (p * total).toInt()
        val c = before.indexOfLast { it <= want }.coerceIn(content.chapters.indices)
        // Offsets count raw characters, so scale through the chapter's own length once it is loaded.
        val f = if (content.chapters[c].chars > 0) (want - before[c]).toFloat() / content.chapters[c].chars else 0f
        pendingFraction = f.coerceIn(0f, 1f)
        if (c == chapter && pageReady) applyFraction() else load(c, 0)
    }
    private var pendingFraction = -1f
    private var chapterLength = 0
    private fun applyFraction() { val f = pendingFraction; pendingFraction = -1f; if (f >= 0) js("LM.goto(${(f * chapterLength).toInt()})") }
    private fun open(href: String) {
        val c = chapterOf(href); if (c < 0) return
        val id = href.substringAfter('#', "")
        if (c == chapter && pageReady) js(if (id.isEmpty()) "LM.goto(0)" else "LM.gotoId(${JSONObject.quote(id)})") else load(c, if (id.isEmpty()) 0 else JSONObject().put("id", id))
    }
    override fun goToc(t: TocItem) = jump { open(t.href) }
    override fun goHit(h: Hit, query: String) = jump { if (h.chapter == chapter && pageReady) js("LM.find(${JSONObject.quote(query)},${h.nth})") else load(h.chapter, JSONObject().put("find", query).put("nth", h.nth)) }
    override fun tocIndex() = toc.indexOfLast { chapterOf(it.href) <= chapter }
    override suspend fun search(q: String) = withContext(Dispatchers.IO) { Engine.search(dir.path, q) }

    // The letters on the page shown; the place being read is among them.
    private var pageTop by mutableIntStateOf(offset)
    private var pageEnd = 0
    override fun bookmarkHere() = marks.firstOrNull { it.kind == 0 && it.chapter == chapter && it.start in pageTop..maxOf(pageTop, pageEnd) }
    override fun addBookmark() = js("LM.snippet()") { s -> val t = runCatching { JSONArray("[$s]").getString(0) }.getOrDefault(""); val (c, o) = chapter to pageTop; change { addMark(book.id, 0, c, o, o, t, 0) } }

    fun followNote(n: Note) { note = null; jump { val u = Uri.parse(n.link); open(u.path.orEmpty().removePrefix("/b/") + (u.fragment?.let { "#$it" } ?: "")) } }

    // ---- reading aloud ----

    override val title get() = book.title
    override val subtitle get() = place.ifEmpty { book.author }
    override val language get() = book.language
    override val reopen get() = ReaderActivity.intent(ctx, book.id)
    override fun speak() {
        if (!pageReady) { speakNext = true; return } // an empty page would be taken for one that is already read
        js("LM.speech()") { s ->
            val o = runCatching { JSONObject(JSONArray("[$s]").getString(0)) }.getOrNull() ?: return@js
            val a = o.getJSONArray("list")
            Speaker.play(ctx, this, (0 until a.length()).map { a.getJSONArray(it).let { x -> Sentence(x.getInt(0), x.getInt(1), x.getString(2)) } }, o.getInt("from"))
        }
    }
    override fun highlight(s: Int, e: Int) { if (pageReady) js("LM.speakAt($s,$e)") }
    override fun word(s: Int, k: Int) { if (pageReady) js("LM.follow($s,$k)") }
    override fun advance(): Boolean { if (chapter + 1 >= content.chapters.size) return false; speakNext = true; load(chapter + 1, 0); return true }

    override fun close() { if (Speaker.source === this) Speaker.stop(); web.removeJavascriptInterface("Host"); web.destroy() }

    /** Called by reader.js on a WebView thread. */
    private inner class Host {
        private fun ui(f: () -> Unit) { web.post { f() } }
        @JavascriptInterface fun ready() = ui { pageReady = true; if (laidOut != web.width to web.height) restyle(); if (pendingFraction >= 0) applyFraction() else if (arriving) read(); arriving = false; marksChanged(); if (auto) autoScroll(true); if (speakNext) { speakNext = false; speak() } }
        @JavascriptInterface fun position(o: Int, top: Int, page: Int, pages: Int, len: Int, end: Boolean, moved: Boolean) = ui {
            if (!begun) return@ui
            chapterLength = len
            offset = o
            pageEnd = if (page + 1 >= pages) len else top + (len / pages.coerceAtLeast(1)) * 3 / 4
            pageTop = top
            val ch = content.chapters[chapter].chars
            val within = if (end) ch else if (len > 0) (o.toLong() * ch / len).toInt() else 0
            val now = before[chapter] + within
            progress = if (end && chapter == content.chapters.lastIndex) 1f else (now.toFloat() / total).coerceIn(0f, 0.999f)
            tick(if (lastPlace >= 0) now - lastPlace else 0)
            lastPlace = now
            place = toc.getOrNull(tocIndex())?.title.orEmpty()
            footer = "${page + 1} / $pages   ·   ${"%.1f".format(progress * 100)}%   ·   ${duration(((before[chapter + 1] - now).coerceAtLeast(0) / speed) + 1)} left in chapter"
            if (pageReady && moved) read()
        }
        @JavascriptInterface fun edge(d: Int) = ui { this@HtmlView.edge(d) }
        @JavascriptInterface fun tap(x: Float, y: Float) = ui { if (selection != null) clearSelection() else when (zone(prefs.tapZones, x, y, menu)) { 0 -> menu = !menu; else -> turn(zone(prefs.tapZones, x, y, menu)) } }
        @JavascriptInterface fun pull() = ui { toggleBookmark() }
        @JavascriptInterface fun mark(id: Int) = ui { editing = marks.firstOrNull { it.id == id.toLong() } }
        @JavascriptInterface fun note(t: String, link: String) = ui { this@HtmlView.note = Note(t, link) }
        @JavascriptInterface fun image(u: String) = ui { image = File(File(dir, "r"), Uri.parse(u).path.orEmpty().removePrefix("/b/")).path }
        @JavascriptInterface fun selection(t: String, s: Int, e: Int, top: Float, bottom: Float) = ui { selection = if (t.isEmpty()) null else Selection(t, s, e, top, bottom) }
        @JavascriptInterface fun link(u: String) = ui {
            val uri = Uri.parse(u)
            if (u.startsWith("$ORIGIN/b/")) jump { open(uri.path.orEmpty().removePrefix("/b/") + (uri.fragment?.let { "#$it" } ?: "")) }
            else if (uri.scheme in setOf("http", "https", "mailto")) runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
        }
    }
}

/** -1 back, 1 forward, 0 toggles the controls. */
fun zone(mode: String, x: Float, y: Float, menu: Boolean): Int = when {
    menu -> 0
    mode == "off" -> 0
    mode == "right" -> if (x < .25f) -1 else if (x > .4f || y > .7f) { if (x < .6f && y in .3f..(.7f)) 0 else 1 } else 0
    mode == "vertical" -> if (y < .3f) -1 else if (y > .7f) 1 else 0
    else -> if (x < .3f) -1 else if (x > .7f) 1 else 0
}

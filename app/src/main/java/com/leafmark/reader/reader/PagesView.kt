package com.leafmark.reader.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.leafmark.reader.core.Book
import com.leafmark.reader.core.Hit
import com.leafmark.reader.core.TocItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

/** PDF, DjVu and comics. The "chapter" of a position is the page number. */
class PagesView(private val ctx: Context, book: Book, scope: CoroutineScope, val doc: PageDoc) : ReadView(book, scope), Speaker.Source {
    override val toc = doc.toc
    override val canSearch = doc.hasText
    override val canSpeak = doc.hasText
    val list = LazyListState(book.chapter.coerceIn(0, (doc.count - 1).coerceAtLeast(0)), book.offset)
    var pager: PagerState? = null
    var spread by mutableIntStateOf(1)
    var scale by mutableFloatStateOf(1f)
    var pan by mutableStateOf(Offset.Zero)
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 4).coerceAtMost(256L shl 20).toInt()) { override fun sizeOf(k: String, v: Bitmap) = v.allocationByteCount }
    private val boxes = java.util.concurrent.ConcurrentHashMap<Int, RectF>()
    var pageText by mutableStateOf<String?>(null)

    init { chapter = chapter.coerceIn(0, (doc.count - 1).coerceAtLeast(0)); loadMarks(); moved(chapter, offset, false) }

    fun peek(i: Int, width: Int) = cache.get("$i@$width")
    suspend fun bitmap(i: Int, width: Int): Bitmap? = withContext(Dispatchers.IO) {
        peek(i, width) ?: run { coroutineContext.ensureActive(); doc.render(i, width)?.also { cache.put("$i@$width", it) } }
    }
    suspend fun box(i: Int): RectF = boxes[i] ?: withContext(Dispatchers.IO) { (doc.render(i, 240)?.let(::contentBox) ?: RectF(0f, 0f, 1f, 1f)).also { boxes[i] = it } }

    /** Set by a touch or a page turn. Without it the list only moved because pages were measured or the screen turned. */
    var touched = false
    /** The list or pager came to rest somewhere. */
    fun settled(page: Int, off: Int) { if (touched && (page != chapter || off != offset)) moved(page, off) }
    private fun moved(page: Int, off: Int, reading: Boolean = true) {
        tick(0)
        chapter = page
        offset = off
        progress = if (doc.count <= 1) 1f else page.toFloat() / (doc.count - 1)
        place = toc.getOrNull(tocIndex())?.title.orEmpty()
        footer = "${page + 1} / ${doc.count}   ·   ${(progress * 100).toInt()}%"
        if (reading) read()
    }

    override fun turn(d: Int) {
        touched = true
        scope.launch {
            val p = pager
            if (prefs.pagedMode == "scroll") list.scrollBy(d * list.layoutInfo.viewportSize.height * .9f / scale)
            else if (p != null) { val t = (p.currentPage + if (prefs.mangaOrder) d else d).coerceIn(0, p.pageCount - 1); if (prefs.animate) p.animateScrollToPage(t) else p.scrollToPage(t) }
        }
    }
    override fun go(chapter: Int, offset: Int, reading: Boolean) { val c = chapter.coerceIn(0, doc.count - 1); touched = false; moved(c, offset, reading); scope.launch { list.scrollToItem(c, offset); pager?.scrollToPage(c / spread) } }
    // How far down a page is differs from screen to screen, so other devices agree on the page only.
    override fun isAt(b: Book) = b.chapter == chapter
    override fun goProgress(p: Float) = go((p * (doc.count - 1) + .5f).toInt(), 0)
    override fun goToc(t: TocItem) = jump { go(t.href.toIntOrNull() ?: 0, 0) }
    override fun goHit(h: Hit, query: String) = jump { go(h.chapter, 0) }
    override fun tocIndex() = toc.indexOfLast { (it.href.toIntOrNull() ?: 0) <= chapter }
    override suspend fun search(q: String): List<Hit> = withContext(Dispatchers.IO) {
        val out = mutableListOf<Hit>()
        val want = q.trim().replace(Regex("\\s+"), " ")
        for (i in 0 until doc.count) {
            coroutineContext.ensureActive()
            val t = doc.text(i).replace(Regex("\\s+"), " ")
            var k = t.indexOf(want, 0, true); var n = 0
            while (k >= 0 && out.size < 500) { out += Hit(i, n++, t.substring(maxOf(0, k - 40), k), t.substring(k, k + want.length), t.substring(k + want.length, minOf(t.length, k + want.length + 60))); k = t.indexOf(want, k + want.length, true) }
        }
        out
    }
    override fun bookmarkHere() = marks.firstOrNull { it.kind == 0 && it.chapter == chapter }
    override fun addBookmark() { val c = chapter; change { addMark(book.id, 0, c, 0, 0, "Page ${c + 1}", 0) } }
    override fun restyle() {}
    fun showText() = scope.launch { val c = chapter; pageText = withContext(Dispatchers.IO) { doc.text(c) }.ifBlank { "This page has no text layer. It is probably a scanned picture." } }

    override val title get() = book.title
    override val subtitle get() = "Page ${chapter + 1}"
    override val language get() = book.language
    override val reopen get() = ReaderActivity.intent(ctx, book.id)
    private var spoken = -1
    override fun speak() { spoken = chapter; speakPage() }
    private fun speakPage() = scope.launch {
        var list = emptyList<Sentence>()
        withContext(Dispatchers.IO) { while (spoken < doc.count) { list = split(doc.text(spoken)); if (list.isNotEmpty()) break; spoken++ } }
        if (list.isEmpty()) { Speaker.error = "No readable text was found from this page on."; Speaker.stop(); return@launch }
        if (spoken != chapter) go(spoken, 0)
        Speaker.play(ctx, this@PagesView, list, 0)
    }
    private fun split(t: String): List<Sentence> {
        val s = t.replace(Regex("-\\s*\\n\\s*(?=\\p{Ll})"), "").replace(Regex("\\s+"), " ")
        val it = java.text.BreakIterator.getSentenceInstance().apply { setText(s) }
        val out = mutableListOf<Sentence>(); var a = it.first(); var b = it.next()
        while (b != java.text.BreakIterator.DONE) { val x = s.substring(a, b); if (x.any(Char::isLetterOrDigit)) x.chunked(1500).forEach { c -> out += Sentence(a, b, c) }; a = b; b = it.next() }
        return out
    }
    override fun highlight(s: Int, e: Int) {}
    override fun advance(): Boolean { spoken++; if (spoken >= doc.count) return false; speakPage(); return true }
    override fun close() { if (Speaker.source === this) Speaker.stop(); scope.launch(Dispatchers.IO) { doc.close() } }
}

private fun tint(t: PageTheme): ColorFilter? {
    if (t.id == "day") return null
    // White paper maps to the theme background and black ink to its text colour.
    fun ch(v: Int, s: Int) = (v shr s and 255).toFloat()
    val m = ColorMatrix()
    for (r in 0..2) { val s = 16 - 8 * r; val bg = ch(t.bg, s); val fg = ch(t.fg, s); val k = (bg - fg) / 255f
        if (t.dark) { m[r, 0] = k * .3f; m[r, 1] = k * .59f; m[r, 2] = k * .11f } else { m[r, 0] = 0f; m[r, 1] = 0f; m[r, 2] = 0f; m[r, r] = k }
        m[r, 4] = fg }
    return ColorFilter.colorMatrix(m)
}

@Composable
fun PagesSurface(v: PagesView, dark: Boolean) {
    val theme = pageTheme(v.prefs, dark)
    val filter = remember(theme, v.prefs.tintPages) { if (v.prefs.tintPages) tint(theme) else null }
    var size by remember { mutableStateOf(IntSize.Zero) }
    fun clamp(o: Offset, s: Float) = Offset(o.x.coerceIn(-(s - 1) * size.width / 2f, (s - 1) * size.width / 2f), o.y.coerceIn(-(s - 1) * size.height / 2f, (s - 1) * size.height / 2f))
    val scroll = v.prefs.pagedMode == "scroll"
    Box(Modifier.fillMaxSize().clipToBounds().onSizeChanged { size = it }
        .pointerInput(scroll) {
            awaitEachGesture {
                awaitFirstDown(false, PointerEventPass.Initial)
                do {
                    val e = awaitPointerEvent(PointerEventPass.Initial)
                    val fingers = e.changes.count { it.pressed }
                    if (fingers > 1) {
                        val z = (v.scale * e.calculateZoom()).coerceIn(1f, 6f)
                        val c = e.calculateCentroid(false) - Offset(size.width / 2f, size.height / 2f)
                        val f = z / v.scale
                        v.pan = clamp((v.pan - c) * f + c + e.calculatePan(), z)
                        v.scale = z
                        e.changes.forEach { it.consume() }
                    } else if (v.scale > 1.01f && fingers == 1) {
                        val p = e.calculatePan()
                        val n = clamp(v.pan + p, v.scale)
                        // In a zoomed scroll, vertical movement is left to the list so reading can continue.
                        v.pan = if (scroll) Offset(n.x, v.pan.y) else n
                        if (!scroll) e.changes.forEach { if (it.positionChanged()) it.consume() }
                    }
                } while (e.changes.any { it.pressed })
            }
        }
        .pointerInput(Unit) {
            detectTapGestures(
                onDoubleTap = { at -> if (v.scale > 1.05f) { v.scale = 1f; v.pan = Offset.Zero } else { v.scale = 2.2f; v.pan = clamp((Offset(size.width / 2f, size.height / 2f) - at) * 1.2f, 2.2f) } },
                onLongPress = { if (v.doc.hasText) v.showText() },
                onTap = { val z = zone(v.prefs.tapZones, it.x / size.width, it.y / size.height, v.menu); if (z == 0) v.menu = !v.menu else v.turn(if (v.prefs.mangaOrder && !scroll) -z else z) },
            )
        }) {
        if (size.width == 0) return@Box
        // Re-render sharply once zooming settles.
        var sharp by remember { mutableFloatStateOf(1f) }
        LaunchedEffect(v.scale) { delay(180); sharp = if (v.scale < 1.2f) 1f else if (v.scale < 2.4f) 2f else 3f }
        val layer = Modifier.fillMaxSize().graphicsLayer { scaleX = v.scale; scaleY = v.scale; translationX = v.pan.x; translationY = v.pan.y }
        if (scroll) {
            val gap = with(LocalDensity.current) { 6.dp }
            LazyColumn(layer, v.list, verticalArrangement = Arrangement.spacedBy(gap)) { items(v.doc.count) { PageImage(v, it, size.width, null, sharp, filter) } }
            LaunchedEffect(v.list) { v.list.interactionSource.interactions.collect { if (it is DragInteraction.Start) v.touched = true } }
            LaunchedEffect(v.list) { snapshotFlow { v.list.firstVisibleItemIndex to v.list.firstVisibleItemScrollOffset }.distinctUntilChanged().collect { (i, o) ->
                delay(120)
                val last = !v.list.canScrollForward
                v.settled(if (last) v.doc.count - 1 else i, if (last) 0 else o) } }
            LaunchedEffect(v.auto) { if (v.auto) v.touched = true; while (v.auto) { v.list.scrollBy(v.prefs.autoSpeed * .8f); delay(16); if (!v.list.canScrollForward) v.auto = false } }
        } else {
            val spread = if (size.width > size.height && v.prefs.twoColumns) 2 else 1
            val state = remember(spread) { PagerState(v.chapter / spread) { (v.doc.count + spread - 1) / spread } }
            SideEffect { v.pager = state; v.spread = spread }
            HorizontalPager(state, layer, beyondViewportPageCount = 1, reverseLayout = v.prefs.mangaOrder, userScrollEnabled = v.scale < 1.05f) { p ->
                Row(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterVertically) {
                    val order = (p * spread until minOf(v.doc.count, (p + 1) * spread)).toList().let { if (v.prefs.mangaOrder) it.reversed() else it }
                    order.forEach { PageImage(v, it, size.width / spread, size.height, sharp, filter) }
                }
            }
            LaunchedEffect(state) { state.interactionSource.interactions.collect { if (it is DragInteraction.Start) v.touched = true } }
            LaunchedEffect(state) { snapshotFlow { state.settledPage }.collect { v.scale = 1f; v.pan = Offset.Zero; v.settled((it * spread).coerceAtMost(v.doc.count - 1), 0) } }
            LaunchedEffect(v.auto) { while (v.auto) { delay(60_000L / (v.prefs.autoSpeed + 1)); if (!state.canScrollForward) v.auto = false else v.turn(1) } }
        }
    }
}

@Composable
private fun PageImage(v: PagesView, i: Int, maxW: Int, maxH: Int?, sharp: Float, filter: ColorFilter?) {
    val full = remember { RectF(0f, 0f, 1f, 1f) }
    val crop = v.prefs.cropMargins
    val box by produceState(full, i, crop) { value = if (crop) v.box(i) else full }
    val pageRatio by produceState(1.41f, i) { value = withContext(Dispatchers.IO) { v.doc.ratio(i) } }
    val ratio = pageRatio * box.height() / box.width()
    val w = if (maxH != null && maxW * ratio > maxH) (maxH / ratio).toInt() else maxW
    // Bitmaps are capped so one page can never exhaust memory.
    val px = (w / box.width() * sharp).toInt().coerceIn(64, 3200)
    val bmp by produceState(v.peek(i, px), i, px) { v.bitmap(i, px)?.let { value = it } }
    val d = LocalDensity.current
    Canvas(with(d) { Modifier.size(w.toDp(), (w * ratio).toDp()) }.semantics { contentDescription = "Page ${i + 1}" }) {
        drawRect(Color.White, colorFilter = filter)
        bmp?.let { b -> drawImage(b.asImageBitmap(), IntOffset((box.left * b.width).toInt(), (box.top * b.height).toInt()), IntSize((box.width() * b.width).toInt().coerceAtLeast(1), (box.height() * b.height).toInt().coerceAtLeast(1)),
            dstSize = IntSize(size.width.toInt(), size.height.toInt()), colorFilter = filter, filterQuality = FilterQuality.Medium) }
    }
}

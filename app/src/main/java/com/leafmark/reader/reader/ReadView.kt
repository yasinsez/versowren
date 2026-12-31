package com.leafmark.reader.reader

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.leafmark.reader.core.App
import com.leafmark.reader.core.Book
import com.leafmark.reader.core.Hit
import com.leafmark.reader.core.Mark
import com.leafmark.reader.core.TocItem
import com.leafmark.reader.core.objects
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class Selection(val text: String, val start: Int, val end: Int, val top: Float, val bottom: Float)
data class Note(val text: String, val link: String)

/** What the reader controls need, whichever kind of book is open. */
abstract class ReadView(val book: Book, val scope: CoroutineScope) {
    val lib = App.library
    val prefs = App.prefs
    abstract val toc: List<TocItem>
    abstract val canSearch: Boolean
    abstract val canSpeak: Boolean

    var chapter by mutableIntStateOf(book.chapter)
    var offset by mutableIntStateOf(book.offset)
    var progress by mutableFloatStateOf(book.progress)
    var footer by mutableStateOf("")
    var place by mutableStateOf("")
    var marks by mutableStateOf<List<Mark>>(emptyList())
    var selection by mutableStateOf<Selection?>(null)
    var note by mutableStateOf<Note?>(null)
    var editing by mutableStateOf<Mark?>(null)
    var image by mutableStateOf<String?>(null)
    var menu by mutableStateOf(false)
    var auto by mutableStateOf(false)
    var canGoBack by mutableStateOf(false)
    protected val history = ArrayDeque<Pair<Int, Int>>()

    abstract fun turn(d: Int)
    /** [reading] is false when a sync moves the page, which must not count as reading. */
    abstract fun go(chapter: Int, offset: Int, reading: Boolean = true)
    abstract fun goProgress(p: Float)
    abstract fun goToc(t: TocItem)
    abstract fun goHit(h: Hit, query: String)
    abstract fun tocIndex(): Int
    abstract suspend fun search(q: String): List<Hit>
    abstract fun speak()
    abstract fun bookmarkHere(): Mark?
    abstract fun addBookmark()
    abstract fun restyle()
    open fun marksChanged() {}
    open fun clearSelection() { selection = null }
    abstract fun close()

    fun jump(f: () -> Unit) { history.addLast(chapter to offset); if (history.size > 50) history.removeFirst(); canGoBack = true; f() }
    fun back(): Boolean { val (c, o) = history.removeLastOrNull() ?: return false; canGoBack = history.isNotEmpty(); go(c, o); return true }

    fun loadMarks() = scope.launch { marks = withContext(Dispatchers.IO) { lib.db.marks(book.id) }; marksChanged() }
    fun change(f: com.leafmark.reader.core.Db.() -> Unit) = scope.launch { withContext(Dispatchers.IO) { lib.db.f() }; loadMarks() }
    fun toggleBookmark() { val b = bookmarkHere(); if (b != null) change { deleteMark(b.id) } else addBookmark() }

    // Reading time: gaps longer than three minutes count as being away.
    private var lastTick = 0L
    private var seconds = 0L
    private var chars = 0
    protected fun tick(advanced: Int) {
        val now = System.currentTimeMillis()
        if (lastTick != 0L) { val d = (now - lastTick) / 1000; if (d in 0..180) { seconds += d; if (d >= 2 && advanced in 1..6000) chars += advanced } }
        lastTick = now
    }
    private var shown = false
    fun resumed() { lastTick = System.currentTimeMillis(); shown = true }
    /** When the place shown here was reached, on this device or another. */
    private var known = book.moved
    /** Notes that the book was opened, without claiming that its place was read just now. */
    fun save() = lib.savePosition(book.id, chapter, offset, progress, 0)
    /** The reader or the voice has moved to the current place. */
    protected fun read() {
        // Always later than the place it follows, even if the other device's clock runs ahead.
        known = maxOf(System.currentTimeMillis(), known + 1)
        // Page turns that arrive after the screen was left are sent at once; the system may soon stop the app.
        lib.savePosition(book.id, chapter, offset, progress, known)
        lib.cloudSoon(if (shown || Speaker.playing) 15_000 else 300)
    }
    fun paused(): kotlinx.coroutines.Job { shown = false; tick(0); lib.logSession(book.id, seconds, chars); seconds = 0; chars = 0; lastTick = 0; return save() }

    /** Take over a newer place or newer notes that a sync brought in while this book was open. */
    fun synced(b: Book): Boolean {
        loadMarks()
        if (b.moved <= known) return false
        known = b.moved
        if (isAt(b)) return false
        jump { go(b.chapter, b.offset, false) }
        return true
    }
    protected open fun isAt(b: Book) = b.chapter == chapter && b.offset == offset
}

fun duration(minutes: Int) = if (minutes >= 60) "${minutes / 60} h ${minutes % 60} min" else "$minutes min"

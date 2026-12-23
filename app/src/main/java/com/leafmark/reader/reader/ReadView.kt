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
    abstract fun go(chapter: Int, offset: Int)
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
    fun resumed() { lastTick = System.currentTimeMillis() }
    /** True once the reader has turned a page since the book was opened or brought back. */
    protected var hasMoved = false
    /** Where the book was put without the reader turning a page. */
    protected var home = book.chapter to book.offset
    /** Set while the page is being moved by a sync, which must not count as reading. */
    protected var quiet = false
    fun save() = lib.savePosition(book.id, chapter, offset, progress, hasMoved)
    fun paused(): kotlinx.coroutines.Job { tick(0); lib.logSession(book.id, seconds, chars); seconds = 0; chars = 0; lastTick = 0; return save().also { hasMoved = false } }

    /** Take over a newer place or newer notes that a sync brought in while this book was open. */
    fun synced(b: Book): Boolean {
        loadMarks()
        if (hasMoved || b.moved <= known || (b.chapter == chapter && b.offset == offset)) return false
        known = b.moved
        home = b.chapter to b.offset
        quiet = true
        jump { go(b.chapter, b.offset) }
        return true
    }
    private var known = book.moved
}

fun duration(minutes: Int) = if (minutes >= 60) "${minutes / 60} h ${minutes % 60} min" else "$minutes min"

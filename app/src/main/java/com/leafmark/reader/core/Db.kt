package com.leafmark.reader.core

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID

object Status { const val NONE = 0; const val TO_READ = 1; const val READING = 2; const val DONE = 3 }

data class Book(
    val id: Long, val path: String, val hash: String, val title: String, val author: String, val series: String,
    val seriesIndex: Float, val language: String, val description: String, val publisher: String, val year: String,
    val format: String, val size: Long, val added: Long, val opened: Long, val modified: Long, val cover: Boolean,
    val chapter: Int, val offset: Int, val progress: Float, val status: Int, val favorite: Boolean, val rating: Int,
    val review: String, val seconds: Long, val trashed: Boolean,
    /** When the place in the book last changed. Merely opening a book does not count, so a stale device never wins a sync. */
    val moved: Long,
) {
    val folder get() = path.substringBeforeLast('/')
    val isPaged get() = format in setOf("pdf", "djvu", "cbz", "cbr")
}

/** kind 0 is a bookmark, kind 1 a highlighted quote. A quote may carry a note. */
data class Mark(
    val id: Long, val uid: String, val book: Long, val kind: Int, val chapter: Int, val start: Int, val end: Int,
    val text: String, val note: String, val color: Int, val created: Long,
)
data class Shelf(val id: Long, val name: String, val count: Int)
data class Catalog(val id: Long, val title: String, val url: String, val user: String, val pass: String)

class Db(ctx: Context) : SQLiteOpenHelper(ctx, "leafmark.db", null, 2) {
    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true); db.enableWriteAheadLogging() }
    override fun onCreate(db: SQLiteDatabase) {
        listOf(
            """CREATE TABLE books(id INTEGER PRIMARY KEY, path TEXT UNIQUE NOT NULL, hash TEXT NOT NULL DEFAULT '', title TEXT NOT NULL, author TEXT NOT NULL DEFAULT '',
               series TEXT NOT NULL DEFAULT '', series_index REAL NOT NULL DEFAULT 0, language TEXT NOT NULL DEFAULT '', description TEXT NOT NULL DEFAULT '', publisher TEXT NOT NULL DEFAULT '',
               year TEXT NOT NULL DEFAULT '', format TEXT NOT NULL, size INTEGER NOT NULL, added INTEGER NOT NULL, opened INTEGER NOT NULL DEFAULT 0, modified INTEGER NOT NULL, cover INTEGER NOT NULL DEFAULT 0,
               chapter INTEGER NOT NULL DEFAULT 0, pos INTEGER NOT NULL DEFAULT 0, progress REAL NOT NULL DEFAULT 0, status INTEGER NOT NULL DEFAULT 0, favorite INTEGER NOT NULL DEFAULT 0,
               rating INTEGER NOT NULL DEFAULT 0, review TEXT NOT NULL DEFAULT '', seconds INTEGER NOT NULL DEFAULT 0, trashed INTEGER NOT NULL DEFAULT 0, moved INTEGER NOT NULL DEFAULT 0)""",
            "CREATE INDEX books_hash ON books(hash)",
            "CREATE TABLE shelves(id INTEGER PRIMARY KEY, name TEXT UNIQUE NOT NULL)",
            "CREATE TABLE shelf_books(shelf INTEGER NOT NULL REFERENCES shelves(id) ON DELETE CASCADE, book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE, PRIMARY KEY(shelf, book))",
            """CREATE TABLE marks(id INTEGER PRIMARY KEY, uid TEXT UNIQUE NOT NULL, book INTEGER NOT NULL REFERENCES books(id) ON DELETE CASCADE, kind INTEGER NOT NULL, chapter INTEGER NOT NULL,
               start INTEGER NOT NULL, stop INTEGER NOT NULL, text TEXT NOT NULL, note TEXT NOT NULL DEFAULT '', color INTEGER NOT NULL DEFAULT 0, created INTEGER NOT NULL, updated INTEGER NOT NULL, deleted INTEGER NOT NULL DEFAULT 0)""",
            "CREATE INDEX marks_book ON marks(book)",
            "CREATE TABLE sessions(id INTEGER PRIMARY KEY, book INTEGER REFERENCES books(id) ON DELETE SET NULL, day INTEGER NOT NULL, seconds INTEGER NOT NULL, chars INTEGER NOT NULL DEFAULT 0)",
            "CREATE INDEX sessions_day ON sessions(day)",
            "CREATE TABLE catalogs(id INTEGER PRIMARY KEY, title TEXT NOT NULL, url TEXT NOT NULL, user TEXT NOT NULL DEFAULT '', pass TEXT NOT NULL DEFAULT '')",
            "INSERT INTO catalogs(title, url) VALUES('Project Gutenberg', 'https://www.gutenberg.org/ebooks.opds/')",
        ).forEach(db::execSQL)
    }
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        if (old < 2) { db.execSQL("ALTER TABLE books ADD COLUMN moved INTEGER NOT NULL DEFAULT 0"); db.execSQL("UPDATE books SET moved=opened") }
    }

    private fun <T> q(sql: String, vararg a: Any, f: (Cursor) -> T): List<T> =
        readableDatabase.rawQuery(sql, a.map { it.toString() }.toTypedArray()).use { c -> buildList { while (c.moveToNext()) add(f(c)) } }
    private fun x(sql: String, vararg a: Any) = writableDatabase.execSQL(sql, a)
    fun <T> tx(f: () -> T): T { val d = writableDatabase; d.beginTransaction(); try { return f().also { d.setTransactionSuccessful() } } finally { d.endTransaction() } }

    private fun book(c: Cursor) = Book(
        c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getFloat(6), c.getString(7), c.getString(8), c.getString(9), c.getString(10),
        c.getString(11), c.getLong(12), c.getLong(13), c.getLong(14), c.getLong(15), c.getInt(16) != 0, c.getInt(17), c.getInt(18), c.getFloat(19), c.getInt(20), c.getInt(21) != 0,
        c.getInt(22), c.getString(23), c.getLong(24), c.getInt(25) != 0, c.getLong(26),
    )
    fun books() = q("SELECT * FROM books", f = ::book)
    fun book(id: Long) = q("SELECT * FROM books WHERE id=?", id, f = ::book).firstOrNull()
    fun byPath(p: String) = q("SELECT * FROM books WHERE path=?", p, f = ::book).firstOrNull()
    fun byHash(h: String) = if (h.isEmpty()) emptyList() else q("SELECT * FROM books WHERE hash=?", h, f = ::book)
    fun insert(v: ContentValues) = writableDatabase.insertOrThrow("books", null, v)
    fun update(id: Long, vararg v: Pair<String, Any>) {
        val cv = ContentValues()
        v.forEach { (k, x) -> when (x) { is String -> cv.put(k, x); is Int -> cv.put(k, x); is Long -> cv.put(k, x); is Float -> cv.put(k, x); is Boolean -> cv.put(k, if (x) 1 else 0); else -> error("type") } }
        writableDatabase.update("books", cv, "id=?", arrayOf(id.toString()))
    }
    fun delete(id: Long) = x("DELETE FROM books WHERE id=?", id)

    fun shelves() = q("SELECT s.id, s.name, COUNT(b.id) FROM shelves s LEFT JOIN shelf_books x ON x.shelf=s.id LEFT JOIN books b ON b.id=x.book AND b.trashed=0 GROUP BY s.id ORDER BY s.name COLLATE NOCASE") { Shelf(it.getLong(0), it.getString(1), it.getInt(2)) }
    fun shelfBooks(id: Long) = q("SELECT book FROM shelf_books WHERE shelf=?", id) { it.getLong(0) }.toSet()
    fun shelvesOf(book: Long) = q("SELECT shelf FROM shelf_books WHERE book=?", book) { it.getLong(0) }.toSet()
    fun shelfLinks(): Map<Long, List<Long>> = q("SELECT book, shelf FROM shelf_books") { it.getLong(0) to it.getLong(1) }.groupBy({ it.first }, { it.second })
    fun addShelf(name: String): Long { x("INSERT OR IGNORE INTO shelves(name) VALUES(?)", name); return q("SELECT id FROM shelves WHERE name=?", name) { it.getLong(0) }.first() }
    fun renameShelf(id: Long, name: String) = x("UPDATE OR IGNORE shelves SET name=? WHERE id=?", name, id)
    fun deleteShelf(id: Long) = x("DELETE FROM shelves WHERE id=?", id)
    fun setShelf(shelf: Long, book: Long, on: Boolean) = if (on) x("INSERT OR IGNORE INTO shelf_books VALUES(?,?)", shelf, book) else x("DELETE FROM shelf_books WHERE shelf=? AND book=?", shelf, book)

    private fun mark(c: Cursor) = Mark(c.getLong(0), c.getString(1), c.getLong(2), c.getInt(3), c.getInt(4), c.getInt(5), c.getInt(6), c.getString(7), c.getString(8), c.getInt(9), c.getLong(10))
    fun marks(book: Long) = q("SELECT * FROM marks WHERE book=? AND deleted=0 ORDER BY chapter, start", book, f = ::mark)
    fun allMarks() = q("SELECT * FROM marks WHERE deleted=0 ORDER BY created DESC", f = ::mark)
    fun addMark(book: Long, kind: Int, chapter: Int, start: Int, end: Int, text: String, color: Int, note: String = "") {
        val now = System.currentTimeMillis()
        x("INSERT INTO marks(uid,book,kind,chapter,start,stop,text,note,color,created,updated) VALUES(?,?,?,?,?,?,?,?,?,?,?)", UUID.randomUUID().toString(), book, kind, chapter, start, end, text, note, color, now, now)
    }
    fun editMark(id: Long, note: String, color: Int) = x("UPDATE marks SET note=?, color=?, updated=? WHERE id=?", note, color, System.currentTimeMillis(), id)
    /** Kept as a tombstone so a sync does not bring it back. */
    fun deleteMark(id: Long) = x("UPDATE marks SET deleted=1, updated=? WHERE id=?", System.currentTimeMillis(), id)

    data class RawMark(val mark: Mark, val updated: Long, val deleted: Boolean)
    fun rawMarks(book: Long) = q("SELECT * FROM marks WHERE book=?", book) { RawMark(mark(it), it.getLong(11), it.getInt(12) != 0) }
    fun everyMark() = q("SELECT * FROM marks ORDER BY uid") { RawMark(mark(it), it.getLong(11), it.getInt(12) != 0) }
    /** Store a mark exactly as merged elsewhere. */
    fun putMark(m: Mark, updated: Long, deleted: Boolean) {
        x("INSERT OR IGNORE INTO marks(uid,book,kind,chapter,start,stop,text,created,updated) VALUES(?,?,?,?,?,?,?,?,?)", m.uid, m.book, m.kind, m.chapter, m.start, m.end, m.text, m.created, updated)
        x("UPDATE marks SET kind=?, chapter=?, start=?, stop=?, text=?, note=?, color=?, created=?, updated=?, deleted=? WHERE uid=?", m.kind, m.chapter, m.start, m.end, m.text, m.note, m.color, m.created, updated, if (deleted) 1 else 0, m.uid)
    }
    fun mergeMark(book: Long, m: Mark, updated: Long, deleted: Boolean) {
        val mine = q("SELECT updated FROM marks WHERE uid=?", m.uid) { it.getLong(0) }.firstOrNull()
        if (mine == null) x("INSERT INTO marks(uid,book,kind,chapter,start,stop,text,note,color,created,updated,deleted) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)", m.uid, book, m.kind, m.chapter, m.start, m.end, m.text, m.note, m.color, m.created, updated, if (deleted) 1 else 0)
        else if (updated > mine) x("UPDATE marks SET note=?, color=?, updated=?, deleted=? WHERE uid=?", m.note, m.color, updated, if (deleted) 1 else 0, m.uid)
    }

    fun addSession(book: Long, day: Long, seconds: Long, chars: Int) {
        x("INSERT INTO sessions(book,day,seconds,chars) VALUES(?,?,?,?)", book, day, seconds, chars)
        x("UPDATE books SET seconds=seconds+? WHERE id=?", seconds, book)
    }
    fun days(): Map<Long, Long> = q("SELECT day, SUM(seconds) FROM sessions GROUP BY day") { it.getLong(0) to it.getLong(1) }.toMap()
    /** Characters read per minute, from this book if there is enough data, else from all reading. */
    fun speed(book: Long): Int {
        fun f(w: String, vararg a: Any) = q("SELECT SUM(chars), SUM(seconds) FROM sessions WHERE chars>0 $w", *a) { it.getLong(0) to it.getLong(1) }.first()
        val (c, s) = f("AND book=?", book).takeIf { it.second > 300 } ?: f("")
        return if (s > 120) (c * 60 / s).toInt().coerceIn(200, 5000) else 1100
    }

    fun catalogs() = q("SELECT * FROM catalogs ORDER BY id") { Catalog(it.getLong(0), it.getString(1), it.getString(2), it.getString(3), it.getString(4)) }
    fun addCatalog(t: String, u: String, user: String, pass: String) = x("INSERT INTO catalogs(title,url,user,pass) VALUES(?,?,?,?)", t, u, user, pass)
    fun deleteCatalog(id: Long) = x("DELETE FROM catalogs WHERE id=?", id)
}

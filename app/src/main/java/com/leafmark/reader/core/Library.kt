package com.leafmark.reader.core

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.LocalDate

class Library(private val ctx: Context) {
    val db = Db(ctx)
    val cloud = Cloud(ctx, db)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val books = MutableStateFlow<List<Book>>(emptyList())
    val shelves = MutableStateFlow<List<Shelf>>(emptyList())
    /** Text to show while scanning, or null when idle. */
    val scanning = MutableStateFlow<String?>(null)
    private val scanLock = Mutex()
    private val syncLock = Mutex()

    private val covers = File(ctx.filesDir, "covers").apply { mkdirs() }
    private val imported = File(ctx.filesDir, "books").apply { mkdirs() }
    private val cache = File(ctx.cacheDir, "books").apply { mkdirs() }
    val fonts = File(ctx.filesDir, "fonts").apply { mkdirs() }

    init { scope.launch { refresh() } }

    fun refresh() { books.value = db.books(); shelves.value = db.shelves() }
    fun edit(f: Db.() -> Unit) = scope.launch { db.f(); refresh() }
    fun coverFile(id: Long) = File(covers, "$id")

    // ---- finding books ----

    fun hasAccess() = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ctx.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun roots(): List<File> {
        App.prefs.scanFolder.takeIf { it.isNotEmpty() }?.let { return listOf(File(it)) }
        val sm = ctx.getSystemService(StorageManager::class.java)
        return if (Build.VERSION.SDK_INT >= 30) sm.storageVolumes.mapNotNull { it.directory } else listOf(Environment.getExternalStorageDirectory())
    }

    private fun wanted(f: File): Boolean {
        val n = f.name.lowercase()
        val e = n.substringAfterLast('.', "")
        return when {
            n.endsWith(".fb2.zip") -> true
            e in BOOK_EXT -> f.length() > 0
            e in TEXT_EXT -> App.prefs.includeText && f.length() > 2048
            else -> false
        }
    }

    fun scan() = scope.launch {
        if (!hasAccess() || !scanLock.tryLock()) return@launch
        try {
            scanning.value = "Looking for books…"
            val known = db.books().associateBy { it.path }
            val found = roots().flatMap { r ->
                r.walkTopDown().onEnter { d -> !d.name.startsWith(".") && !(d.name == "Android" && d.parentFile == r) }.filter { it.isFile && wanted(it) }.toList()
            }
            val fresh = found.filter { f -> known[f.path].let { it == null || it.modified != f.lastModified() || it.size != f.length() } }
            fresh.forEachIndexed { i, f ->
                scanning.value = "Adding ${i + 1} of ${fresh.size}"
                runCatching { add(f) }
                if (i % 10 == 9) refresh()
            }
            // Only forget a missing file when its storage is mounted, and keep anything the reader has touched.
            val paths = found.mapTo(HashSet()) { it.path }
            known.values.filter { it.path !in paths && !File(it.path).exists() && roots().any { r -> it.path.startsWith(r.path + "/") && r.canRead() } }
                .filter { it.opened == 0L && !it.favorite && it.status == 0 && db.shelvesOf(it.id).isEmpty() && db.marks(it.id).isEmpty() }
                .forEach { forget(it.id) }
        } finally {
            refresh()
            scanning.value = null
            scanLock.unlock()
        }
        syncAll()
    }

    /** Add or re-read one file. A moved file is recognised by content and keeps its history. */
    fun add(f: File): Long = synchronized(this) {
        val old = db.byPath(f.path)
        if (old != null && old.modified == f.lastModified() && old.size == f.length()) return old.id
        val tmp = File(covers, "tmp")
        tmp.delete()
        val m = Engine.probe(f.path, tmp.path)
        val hash = Engine.fingerprint(f.path)
        val moved = if (old == null) db.byHash(hash).firstOrNull { !File(it.path).exists() } else null
        if (moved != null) { db.update(moved.id, "path" to f.path, "modified" to f.lastModified(), "trashed" to false); return moved.id }
        val now = System.currentTimeMillis()
        val id = if (old != null) old.id.also { db.update(it, "hash" to hash, "size" to f.length(), "modified" to f.lastModified()) } else db.insert(ContentValues().apply {
            put("path", f.path); put("hash", hash); put("size", f.length()); put("added", now); put("modified", f.lastModified())
            for (k in listOf("title", "author", "series", "language", "description", "publisher", "year", "format")) put(k, m.optString(k))
            put("series_index", m.optDouble("series_index", 0.0))
        })
        if (old != null) File(cache, "$id").deleteRecursively()
        val has = saveCover(id, f, m.optString("format"), tmp.takeIf { it.exists() })
        db.update(id, "cover" to has)
        id
    }

    private fun saveCover(id: Long, f: File, format: String, img: File?): Boolean = runCatching {
        val bmp = when {
            img != null -> {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(img.path, o)
                BitmapFactory.decodeFile(img.path, BitmapFactory.Options().apply { inSampleSize = maxOf(1, Integer.highestOneBit(maxOf(1, o.outWidth / 400))) })
            }
            format == "pdf" -> ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { fd -> PdfRenderer(fd).use { r -> r.openPage(0).use { p ->
                Bitmap.createBitmap(400, (400L * p.height / p.width).toInt().coerceIn(100, 1200), Bitmap.Config.ARGB_8888).also { it.eraseColor(Color.WHITE); p.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
            } } }
            format == "djvu" -> Engine.Djvu(f.path).use { it.render(0, 400) }
            else -> null
        } ?: return false
        coverFile(id).outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
    }.getOrDefault(false)

    /** Copy a shared or picked document into the app, then add it. */
    suspend fun import(uri: Uri): Long = withContext(Dispatchers.IO) {
        if (uri.scheme == "file") uri.path?.let { p -> if (File(p).canRead()) return@withContext add(File(p)).also { refresh() } }
        val name = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: uri.lastPathSegment ?: "book"
        val safe = name.replace(Regex("""[/\\:*?"<>|\u0000]"""), "_").trimStart('.').takeLast(120).ifEmpty { "book" }
        val tmp = File(imported, ".incoming-${System.nanoTime()}-$safe")
        try {
            (ctx.contentResolver.openInputStream(uri) ?: throw IOException("cannot read this file")).use { i -> tmp.outputStream().use { i.copyTo(it) } }
            val hash = Engine.fingerprint(tmp.path)
            db.byHash(hash).firstOrNull { File(it.path).exists() }?.let { return@withContext it.id }
            var dest = File(imported, safe)
            var n = 1
            while (dest.exists()) dest = File(imported, "${n++}-$safe")
            if (!tmp.renameTo(dest)) throw IOException("cannot store this file")
            try { add(dest) } catch (e: Exception) { dest.delete(); throw e }
        } finally { tmp.delete(); refresh() }
    }

    fun downloadTarget(name: String): File {
        val pub = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "Versowren")
        val dir = if (hasAccess() && Build.VERSION.SDK_INT >= 30 && (pub.isDirectory || pub.mkdirs())) pub else imported
        val safe = name.replace(Regex("""[/\\:*?"<>|\u0000]"""), "_").trimStart('.').take(120)
        var f = File(dir, safe)
        var n = 1
        while (f.exists()) f = File(dir, "${safe.substringBeforeLast('.')} (${n++}).${safe.substringAfterLast('.')}")
        return f
    }

    // ---- opening ----

    /** Unpacked form of a reflowable book or comic, converted on first use. */
    fun open(b: Book): Pair<File, Content> = synchronized(cache) {
        val dir = File(cache, "${b.id}")
        val js = File(dir, "book.json")
        val stamp = File(dir, "v$CACHE_VERSION")
        if (js.exists() && stamp.exists()) runCatching { dir.setLastModified(System.currentTimeMillis()); return dir to Engine.content(JSONObject(js.readText())) }
        dir.deleteRecursively()
        trimCache()
        try { Engine.convert(b.path, dir.path).let { stamp.createNewFile(); dir to it } } catch (e: Exception) { dir.deleteRecursively(); throw e }
    }
    private fun trimCache() {
        val dirs = cache.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        var total = 0L
        dirs.forEachIndexed { i, d -> total += d.walk().filter { it.isFile }.sumOf { it.length() }; if (i >= 2 && total > 600L shl 20) d.deleteRecursively() }
    }
    fun clearCache() = scope.launch { synchronized(cache) { cache.listFiles()?.forEach { it.deleteRecursively() } } }

    private var soon: kotlinx.coroutines.Job? = null
    private var due = 0L
    /** Sends a new place within [ms], however often it changes until then. */
    @Synchronized fun cloudSoon(ms: Long) {
        val t = android.os.SystemClock.elapsedRealtime() + ms
        if (soon?.isActive == true && due <= t) return
        soon?.cancel(); due = t
        soon = scope.launch { kotlinx.coroutines.delay(ms); scope.launch { if (cloud.sync()) refresh() } }
    }

    /** [at] is when the reader got there, or 0 if the book was only opened. */
    fun savePosition(id: Long, chapter: Int, offset: Int, progress: Float, at: Long) = scope.launch {
        db.tx { place(id, chapter, offset, progress, at) }
        refresh()
    }
    private fun place(id: Long, chapter: Int, offset: Int, progress: Float, at: Long) {
        val b = db.book(id) ?: return
        val status = if (progress >= 0.995f) Status.DONE else if (b.status == Status.DONE) Status.DONE else Status.READING
        val now = System.currentTimeMillis()
        // A page redrawn at another size may start at a slightly different letter. Only real reading counts as moving.
        // Saves may finish out of order, and a sync may have brought a later place: the latest one stays.
        if (at > b.moved && (b.chapter != chapter || b.offset != offset || b.progress != progress)) db.update(id, "chapter" to chapter, "pos" to offset, "progress" to progress, "opened" to now, "moved" to at, "status" to status)
        else db.update(id, "opened" to now, "status" to status)
    }
    fun logSession(id: Long, seconds: Long, chars: Int) { if (seconds >= 5) scope.launch { db.addSession(id, LocalDate.now().toEpochDay(), seconds, chars); refresh() } }

    // ---- removing ----

    private fun forget(id: Long) { db.delete(id); coverFile(id).delete(); File(cache, "$id").deleteRecursively() }

    /** Deletes the file from the device; false if the system refused. */
    suspend fun deleteForever(b: Book): Boolean = withContext(Dispatchers.IO) {
        val f = File(b.path)
        val ok = !f.exists() || f.delete()
        if (ok) { forget(b.id); refresh() }
        ok
    }

    fun share(c: Context, b: Book) {
        val uri = FileProvider.getUriForFile(c, "${c.packageName}.files", File(b.path))
        c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(mime(b)).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), b.title))
    }
    private fun mime(b: Book) = when (b.format) { "epub" -> "application/epub+zip"; "pdf" -> "application/pdf"; "txt", "md" -> "text/plain"; "html" -> "text/html"; else -> "application/octet-stream" }

    // ---- backup and sync ----

    private fun snapshot() = JSONObject().apply {
        put("app", "leafmark"); put("version", 1); put("settings", App.prefs.export())
        val names = db.shelves().associate { it.id to it.name }
        put("shelves", JSONArray(names.values))
        put("books", JSONArray(db.books().filter { it.hash.isNotEmpty() }.map { b -> JSONObject().apply {
            put("hash", b.hash); put("title", b.title); put("author", b.author); put("series", b.series); put("series_index", b.seriesIndex.toDouble())
            put("chapter", b.chapter); put("offset", b.offset); put("progress", b.progress.toDouble()); put("opened", b.moved); put("status", b.status)
            put("favorite", b.favorite); put("rating", b.rating); put("review", b.review)
            put("shelves", JSONArray(db.shelvesOf(b.id).mapNotNull { names[it] }))
            put("marks", JSONArray(db.rawMarks(b.id).map { (m, u, d) -> JSONObject().apply {
                put("uid", m.uid); put("kind", m.kind); put("chapter", m.chapter); put("start", m.start); put("end", m.end); put("text", m.text); put("note", m.note); put("color", m.color); put("created", m.created); put("updated", u); put("deleted", d)
            } }))
        } }))
    }

    /** Newest reading position wins; marks and shelves are merged. */
    private fun merge(o: JSONObject, settings: Boolean) {
        if (o.optString("app") != "leafmark") throw IOException("This is not a Versowren backup.")
        db.tx {
            o.optJSONArray("shelves")?.let { a -> for (i in 0 until a.length()) db.addShelf(a.getString(i)) }
            for (j in o.getJSONArray("books").objects()) for (b in db.byHash(j.getString("hash"))) {
                if (j.getLong("opened") > b.moved) db.update(b.id, "moved" to j.getLong("opened"), "chapter" to j.getInt("chapter"), "pos" to j.getInt("offset"), "progress" to j.getDouble("progress").toFloat(), "opened" to j.getLong("opened"), "status" to j.getInt("status"))
                if (j.optBoolean("favorite") && !b.favorite) db.update(b.id, "favorite" to true)
                if (b.rating == 0 && j.optInt("rating") > 0) db.update(b.id, "rating" to j.getInt("rating"))
                if (b.review.isEmpty() && j.optString("review").isNotEmpty()) db.update(b.id, "review" to j.getString("review"))
                if (settings) db.update(b.id, "title" to j.getString("title"), "author" to j.getString("author"), "series" to j.optString("series"))
                j.optJSONArray("shelves")?.let { a -> for (i in 0 until a.length()) db.setShelf(db.addShelf(a.getString(i)), b.id, true) }
                for (m in j.optJSONArray("marks")?.objects().orEmpty()) db.mergeMark(b.id,
                    Mark(0, m.getString("uid"), b.id, m.getInt("kind"), m.getInt("chapter"), m.getInt("start"), m.getInt("end"), m.getString("text"), m.getString("note"), m.getInt("color"), m.getLong("created")), m.getLong("updated"), m.getBoolean("deleted"))
            }
        }
        if (settings) o.optJSONObject("settings")?.let { s -> scope.launch(Dispatchers.Main) { App.prefs.import(s) } }
        refresh()
    }

    suspend fun backup(uri: Uri) = withContext(Dispatchers.IO) { (ctx.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("cannot write there")).use { it.write(snapshot().toString().toByteArray()) } }
    suspend fun restore(uri: Uri) = withContext(Dispatchers.IO) { merge(JSONObject((ctx.contentResolver.openInputStream(uri) ?: throw IOException("cannot read that file")).use { it.readBytes().decodeToString() }), true) }

    suspend fun syncAll() { sync(); if (cloud.sync()) refresh() }

    /**
     * Each device writes only its own file in the chosen folder and merges everyone else's,
     * so a file-sync tool never has two devices editing one file.
     */
    suspend fun sync(): String? = withContext(Dispatchers.IO) {
        val folder = App.prefs.syncFolder.ifEmpty { return@withContext null }
        syncLock.withLock {
            runCatching {
                val dir = DocumentFile.fromTreeUri(ctx, Uri.parse(folder))?.takeIf { it.canWrite() } ?: throw IOException("sync folder is not available")
                val sp = ctx.getSharedPreferences("device", Context.MODE_PRIVATE)
                val me = sp.getString("id", null) ?: java.util.UUID.randomUUID().toString().take(8).also { sp.edit().putString("id", it).apply() }
                val mine = "leafmark-$me.json"
                val files = dir.listFiles().filter { it.name?.matches(Regex("leafmark-[0-9a-f]{8}\\.json")) == true }
                files.filter { it.name != mine }.forEach { f -> runCatching { merge(JSONObject(ctx.contentResolver.openInputStream(f.uri)!!.use { it.readBytes().decodeToString() }), false) } }
                val out = files.firstOrNull { it.name == mine } ?: dir.createFile("application/json", mine) ?: throw IOException("cannot write to the sync folder")
                ctx.contentResolver.openOutputStream(out.uri, "wt")!!.use { it.write(snapshot().toString().toByteArray()) }
            }.exceptionOrNull()?.message
        }
    }

    fun exportMarks(books: List<Book>): String = buildString {
        for (b in books) {
            val m = db.marks(b.id).filter { it.kind == 1 || it.note.isNotEmpty() }
            if (m.isEmpty()) continue
            append("# ${b.title}\n"); if (b.author.isNotEmpty()) append("${b.author}\n"); append("\n")
            m.forEach { append("> ${it.text.replace("\n", "\n> ")}\n\n"); if (it.note.isNotEmpty()) append("${it.note}\n\n") }
        }
    }

    companion object {
        const val CACHE_VERSION = 2
        val BOOK_EXT = setOf("epub", "pdf", "mobi", "azw", "azw3", "prc", "fb2", "fbz", "djvu", "djv", "doc", "docx", "odt", "rtf", "chm", "cbz", "cbr")
        val TEXT_EXT = setOf("txt", "md", "markdown", "html", "htm", "xhtml")
    }
}

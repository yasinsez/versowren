package com.leafmark.reader.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.leafmark.reader.core.*
import com.leafmark.reader.reader.MARK_COLORS
import com.leafmark.reader.reader.ReaderActivity
import com.leafmark.reader.reader.duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.Collator
import java.text.DateFormat
import java.time.LocalDate
import java.util.Date
import java.util.Locale

private const val UNKNOWN = "Unknown"

class MainActivity : ComponentActivity() {
    private val lib get() = App.library
    private val prefs get() = App.prefs
    private var access by mutableStateOf(false)

    override fun onCreate(s: Bundle?) { super.onCreate(s); enableEdgeToEdge(); if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false; setContent { AppTheme { Surface(Modifier.fillMaxSize()) { Home() } } } }
    override fun onResume() { super.onResume(); val had = access; access = lib.hasAccess(); if (access && (!had || lib.books.value.isEmpty())) lib.scan() else lib.scope.launch { lib.syncAll() } }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()
    private fun read(b: Book) = startActivity(ReaderActivity.intent(this, b.id))

    private data class Place(val id: String, val name: String, val icon: ImageVector)
    private val places = listOf(
        Place("all", "All books", Icons.Filled.AutoStories), Place("reading", "Reading now", Icons.Filled.Bookmark), Place("favorite", "Favourites", Icons.Filled.Favorite),
        Place("toread", "To read", Icons.Filled.Schedule), Place("done", "Finished", Icons.Filled.TaskAlt),
        Place("authors", "Authors", Icons.Filled.Person), Place("series", "Series", Icons.AutoMirrored.Filled.LibraryBooks), Place("shelves", "Collections", Icons.Filled.CollectionsBookmark), Place("formats", "Formats", Icons.Filled.Description), Place("folders", "Folders", Icons.Filled.Folder),
        Place("quotes", "Quotes and notes", Icons.Filled.FormatQuote), Place("stats", "Reading activity", Icons.Filled.BarChart), Place("catalogs", "Online catalogs", Icons.Filled.Public),
        Place("duplicates", "Duplicates", Icons.Filled.ContentCopy), Place("trash", "Trash", Icons.Filled.Delete), Place("settings", "Settings", Icons.Filled.Settings),
    )

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable private fun Home() {
        var place by remember { mutableStateOf("all") }
        var group by remember { mutableStateOf<String?>(null) }
        var bookId by remember { mutableStateOf<Long?>(null) }
        var query by remember { mutableStateOf<String?>(null) }
        var picked by remember { mutableStateOf(setOf<Long>()) }
        var sorting by remember { mutableStateOf(false) }
        val drawer = rememberDrawerState(DrawerValue.Closed)
        val sc = rememberCoroutineScope()
        val all by lib.books.collectAsState()
        val shelves by lib.shelves.collectAsState()
        val scanning by lib.scanning.collectAsState()
        val live = all.filter { !it.trashed }
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) sc.launch { runCatching { lib.import(u) }.onSuccess { startActivity(ReaderActivity.intent(this@MainActivity, it)) }.onFailure { toast("Cannot open this file: ${it.message}") } } }

        val book = bookId?.let { id -> all.firstOrNull { it.id == id } }
        BackHandler(book != null || picked.isNotEmpty() || query != null || group != null || place != "all" || drawer.isOpen) {
            when { drawer.isOpen -> sc.launch { drawer.close() }; book != null -> bookId = null; picked.isNotEmpty() -> picked = emptySet(); query != null -> query = null; group != null -> group = null; else -> place = "all" }
        }
        if (book != null) return Details(book, shelves) { bookId = null }

        ModalNavigationDrawer({ ModalDrawerSheet(Modifier.width(300.dp)) { Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
            Text("Versowren", Modifier.padding(16.dp, 20.dp), style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.primary)
            places.forEach { p ->
                if (p.id in setOf("authors", "quotes", "duplicates")) HorizontalDivider(Modifier.padding(16.dp, 6.dp))
                val n = when (p.id) { "all" -> live.size; "reading" -> live.count { it.status == Status.READING }; "favorite" -> live.count { it.favorite }; "toread" -> live.count { it.status == Status.TO_READ }; "done" -> live.count { it.status == Status.DONE }; "trash" -> all.size - live.size; else -> 0 }
                NavigationDrawerItem({ Text(p.name) }, place == p.id, { place = p.id; group = null; query = null; picked = emptySet(); sc.launch { drawer.close() } }, icon = { Icon(p.icon, null) }, badge = { if (n > 0) Text("$n") })
            }
        } } }, drawerState = drawer) {
            val name = group ?: places.first { it.id == place }.name
            val shown = remember(all, shelves, place, group, query, prefs.sort, prefs.descending) { sorted(filter(all, shelves, place, group, query), place, group) }
            val isBooks = group != null || place in setOf("all", "reading", "favorite", "toread", "done", "duplicates", "trash")
            Scaffold(topBar = {
                if (picked.isNotEmpty()) PickedBar(all.filter { it.id in picked }, shelves, place == "trash", sc) { picked = emptySet() }
                else if (query != null) TopAppBar({ OutlinedTextField(query!!, { query = it }, Modifier.fillMaxWidth().padding(end = 8.dp), placeholder = { Text("Title, author or series") }, singleLine = true, shape = CircleShape) }, navigationIcon = { IconButton({ query = null }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close search") } })
                else TopAppBar({ Text(if (group == "") UNKNOWN else if (place == "folders" && group != null) group!!.substringAfterLast('/') else name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = { if (group != null) IconButton({ group = null }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } else IconButton({ sc.launch { drawer.open() } }) { Icon(Icons.Filled.Menu, "Open menu") } },
                    actions = { if (isBooks) {
                        IconButton({ query = "" }) { Icon(Icons.Filled.Search, "Search the library") }
                        IconButton({ sorting = true }) { Icon(Icons.AutoMirrored.Filled.Sort, "Sort and view") }
                        DropdownMenu(sorting, { sorting = false }) {
                            listOf("opened" to "Last read", "added" to "Date added", "title" to "Title", "author" to "Author", "size" to "File size", "progress" to "Progress", "rating" to "Rating").forEach { (k, n) ->
                                DropdownMenuItem({ Text(n) }, { if (prefs.sort == k) prefs.descending = !prefs.descending else { prefs.sort = k; prefs.descending = k !in setOf("title", "author") } }, trailingIcon = { if (prefs.sort == k) Icon(if (prefs.descending) Icons.Filled.ArrowDownward else Icons.Filled.ArrowUpward, if (prefs.descending) "Descending" else "Ascending") }) }
                            HorizontalDivider(); DropdownMenuItem({ Text(if (prefs.grid) "Show as list" else "Show as covers") }, { prefs.grid = !prefs.grid; sorting = false })
                        }
                    } })
            }, floatingActionButton = { if (place == "all" && group == null && picked.isEmpty()) ExtendedFloatingActionButton({ picker.launch(arrayOf("*/*")) }, containerColor = MaterialTheme.colorScheme.secondaryContainer) { Icon(Icons.Filled.FileOpen, null); Spacer(Modifier.width(8.dp)); Text("Open file") } }) { pad ->
                Column(Modifier.padding(pad).fillMaxSize()) {
                    scanning?.let { Text(it, Modifier.padding(16.dp, 2.dp), style = MaterialTheme.typography.bodySmall); LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    when {
                        isBooks -> Books(shown, place, group, query, live, picked, { b -> if (picked.isEmpty()) { if (b.trashed) bookId = b.id else read(b) } else picked = if (b.id in picked) picked - b.id else picked + b.id }, { picked = picked + it.id }) { bookId = it.id }
                        place == "quotes" -> Quotes(live, sc)
                        place == "stats" -> Stats(live)
                        place == "catalogs" -> Catalogs(sc)
                        place == "settings" -> SettingsPage(sc)
                        else -> Groups(live, shelves, place) { group = it }
                    }
                }
            }
        }
    }

    private fun filter(all: List<Book>, shelves: List<Shelf>, place: String, group: String?, q: String?): List<Book> {
        if (place == "trash") return all.filter { it.trashed }
        val live = all.filter { !it.trashed }
        val base = if (group != null) when (place) {
            "authors" -> live.filter { b -> authors(b).any { it == group } }; "series" -> live.filter { it.series == group }; "formats" -> live.filter { it.format.uppercase() == group }; "folders" -> live.filter { it.folder == group }
            else -> shelves.firstOrNull { it.name == group }?.let { s -> val ids = lib.db.shelfBooks(s.id); live.filter { it.id in ids } }.orEmpty()
        } else when (place) {
            "reading" -> live.filter { it.status == Status.READING }; "favorite" -> live.filter { it.favorite }; "toread" -> live.filter { it.status == Status.TO_READ }; "done" -> live.filter { it.status == Status.DONE }
            "duplicates" -> live.filter { it.hash.isNotEmpty() }.groupBy { it.hash }.values.filter { it.size > 1 }.flatten()
            else -> live
        }
        val w = q.orEmpty().lowercase().split(' ').filter { it.isNotBlank() }
        return if (w.isEmpty()) base else base.filter { b -> val t = "${b.title} ${b.author} ${b.series}".lowercase(); w.all { it in t } }
    }
    private fun authors(b: Book) = b.author.split(", ", ";", " & ").map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("") }
    private fun sorted(l: List<Book>, place: String, group: String?): List<Book> {
        if (place == "duplicates") return l
        if (place == "series" && group != null) return l.sortedBy { it.seriesIndex }
        val c = Collator.getInstance()
        val cmp: Comparator<Book> = when (prefs.sort) { "title" -> Comparator { a, b -> c.compare(a.title, b.title) }; "author" -> Comparator { a, b -> c.compare(a.author, b.author) }; "added" -> compareBy { it.added }; "size" -> compareBy { it.size }; "progress" -> compareBy { it.progress }; "rating" -> compareBy { it.rating }; else -> compareBy({ it.opened }, { it.added }) }
        return l.sortedWith(if (prefs.descending) cmp.reversed() else cmp)
    }

    // ---- lists of books ----

    @OptIn(ExperimentalFoundationApi::class)
    @Composable private fun Books(l: List<Book>, place: String, group: String?, q: String?, live: List<Book>, picked: Set<Long>, tap: (Book) -> Unit, hold: (Book) -> Unit, more: (Book) -> Unit) {
        val front = place == "all" && group == null && q == null
        val now = if (front) live.filter { it.status == Status.READING }.sortedByDescending { it.opened }.take(8) else emptyList()
        if (l.isEmpty()) { if (front && !access) Box(Modifier.padding(16.dp)) { AccessCard() } else Nothing(if (!q.isNullOrBlank()) "No books match your search." else when (place) { "all" -> "No books found yet. Copy some to your device, or use Open file."; "trash" -> "Trash is empty."; "duplicates" -> "No duplicate files."; else -> "Nothing here yet." }); return }
        LazyVerticalGrid(if (prefs.grid) GridCells.Adaptive(108.dp) else GridCells.Fixed(1), contentPadding = PaddingValues(12.dp, 8.dp, 12.dp, 96.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (front && !access) item(span = { GridItemSpan(maxLineSpan) }) { AccessCard() }
            if (now.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { Column {
                Text("Continue reading", Modifier.padding(4.dp, 4.dp, 0.dp, 8.dp), style = MaterialTheme.typography.titleLarge)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) { items(now, { it.id }) { b -> Card({ read(b) }, Modifier.width(270.dp), colors = CardDefaults.cardColors(MaterialTheme.colorScheme.primaryContainer)) { Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Cover(b, Modifier.width(62.dp)); Column(Modifier.padding(start = 12.dp)) { Text(b.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold); Text(b.author, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall); Spacer(Modifier.height(8.dp)); LinearProgressIndicator({ b.progress }, Modifier.fillMaxWidth()); Text("${(b.progress * 100).toInt()}%", style = MaterialTheme.typography.labelSmall) } } } } }
                Text("Library", Modifier.padding(4.dp, 18.dp, 0.dp, 0.dp), style = MaterialTheme.typography.titleLarge)
            } }
            items(l, { it.id }) { b ->
                val on = b.id in picked
                val m = Modifier.clip(RoundedCornerShape(12.dp)).background(if (on) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent).combinedClickable(onClick = { tap(b) }, onLongClick = { hold(b) }, onLongClickLabel = "Select")
                if (prefs.grid) Column(m.padding(4.dp)) {
                    Box { Cover(b, Modifier.fillMaxWidth()); if (b.favorite) Icon(Icons.Filled.Favorite, "Favourite", Modifier.align(Alignment.TopStart).padding(6.dp).size(18.dp), Color(0xFFF2A541)); if (b.progress > 0) LinearProgressIndicator({ b.progress }, Modifier.align(Alignment.BottomCenter).fillMaxWidth(), color = Color(0xFFF2A541), trackColor = Color.Black.copy(alpha = .4f)) }
                    Row { Column(Modifier.weight(1f)) { Text(b.title, Modifier.padding(top = 6.dp), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, lineHeight = 17.sp); Text(b.author, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        IconButton({ more(b) }, Modifier.size(32.dp)) { Icon(Icons.Filled.MoreVert, "Details of ${b.title}", Modifier.size(18.dp)) } }
                } else Row(m.padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Cover(b, Modifier.width(52.dp))
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) { Text(b.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium); Text(b.author, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                        Text(listOfNotNull(b.format.uppercase(), size(b.size), if (b.progress > 0) "${(b.progress * 100).toInt()}%" else null, if (place == "duplicates") b.path else null).joinToString("  ·  "), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    if (b.favorite) Icon(Icons.Filled.Favorite, "Favourite", Modifier.size(18.dp), Color(0xFFF2A541))
                    IconButton({ more(b) }) { Icon(Icons.Filled.MoreVert, "Details of ${b.title}") }
                }
            }
        }
    }
    @Composable private fun Nothing(t: String) = Box(Modifier.fillMaxSize().padding(40.dp), Alignment.Center) { Column(horizontalAlignment = Alignment.CenterHorizontally) { Icon(Icons.Filled.AutoStories, null, Modifier.size(56.dp), MaterialTheme.colorScheme.outlineVariant); Spacer(Modifier.height(16.dp)); Text(t, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant) } }

    @Composable private fun AccessCard() {
        val old = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { access = lib.hasAccess(); if (access) lib.scan() }
        Card(colors = CardDefaults.cardColors(MaterialTheme.colorScheme.secondaryContainer)) { Column(Modifier.padding(20.dp)) {
            Text("Find the books on this device", style = MaterialTheme.typography.titleLarge); Spacer(Modifier.height(8.dp))
            Text("Allow access to files and Versowren will list every book it finds, in any folder. Your files stay where they are, and nothing is uploaded. You can also skip this and open files one at a time.")
            Spacer(Modifier.height(12.dp))
            Button({ if (Build.VERSION.SDK_INT >= 30) runCatching { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, android.net.Uri.parse("package:$packageName"))) }.onFailure { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                else old.launch(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE, android.Manifest.permission.WRITE_EXTERNAL_STORAGE)) }) { Text("Allow access") }
        } }
    }

    @Composable private fun Cover(b: Book, m: Modifier) {
        val img by produceState<ImageBitmap?>(null, b.id, b.cover, b.modified) { value = if (b.cover) withContext(Dispatchers.IO) { runCatching { android.graphics.BitmapFactory.decodeFile(lib.coverFile(b.id).path)?.asImageBitmap() }.getOrNull() } else null }
        Box(m.aspectRatio(.68f).clip(RoundedCornerShape(4.dp, 10.dp, 10.dp, 4.dp))) {
            val i = img
            if (i != null) Image(i, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) else {
                val tones = listOf(0xFF14625C, 0xFF8A4B2A, 0xFF44507A, 0xFF6B5B1E, 0xFF7A3B52, 0xFF3C6340).map { Color(it) }
                val c = tones[Math.floorMod(b.title.hashCode(), tones.size)]
                BoxWithConstraints(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(c, c.copy(red = c.red * .6f, green = c.green * .6f, blue = c.blue * .6f))))) {
                    val small = maxWidth < 80.dp
                    Box(Modifier.width(5.dp).fillMaxHeight().background(Color.Black.copy(alpha = .2f)))
                    Text(b.title, Modifier.padding(12.dp, 14.dp, 8.dp, 8.dp), Color(0xFFFFF6E7), fontSize = if (small) 8.sp else 13.sp, fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, lineHeight = if (small) 10.sp else 16.sp, maxLines = 5, overflow = TextOverflow.Ellipsis)
                    if (!small) Text(b.format.uppercase(), Modifier.align(Alignment.BottomStart).padding(12.dp, 8.dp), Color(0xFFF2A541), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }

    @Composable private fun Groups(live: List<Book>, shelves: List<Shelf>, place: String, open: (String) -> Unit) {
        var edit by remember { mutableStateOf<Shelf?>(null) }
        var adding by remember { mutableStateOf(false) }
        val c = Collator.getInstance()
        val g: List<Pair<String, Int>> = when (place) {
            "authors" -> live.flatMap(::authors).groupingBy { it }.eachCount().toList(); "series" -> live.filter { it.series.isNotEmpty() }.groupingBy { it.series }.eachCount().toList()
            "formats" -> live.groupingBy { it.format.uppercase() }.eachCount().toList(); "folders" -> live.groupingBy { it.folder }.eachCount().toList(); else -> shelves.map { it.name to it.count }
        }.sortedWith { a, b -> c.compare(a.first, b.first) }
        LazyColumn {
            if (place == "shelves") item { ListItem({ Text("New collection…", color = MaterialTheme.colorScheme.primary) }, Modifier.clickable { adding = true }, leadingContent = { Icon(Icons.Filled.Add, null) }) }
            else if (g.isEmpty()) item { Text("Nothing here yet.", Modifier.padding(32.dp)) }
            items(g, { it.first }) { (n, k) -> ListItem({ Text(if (n.isEmpty()) UNKNOWN else if (place == "folders") n.substringAfterLast('/') else n) }, Modifier.clickable { open(n) }, supportingContent = if (place == "folders") ({ Text(n) }) else null,
                trailingContent = { Row(verticalAlignment = Alignment.CenterVertically) { Text("$k"); if (place == "shelves") IconButton({ edit = shelves.first { it.name == n } }) { Icon(Icons.Filled.Edit, "Edit collection") } } }) }
        }
        if (adding) NameDialog("New collection", "", { adding = false }) { n -> lib.edit { addShelf(n) } }
        edit?.let { s -> NameDialog("Edit collection", s.name, { edit = null }, { lib.edit { deleteShelf(s.id) } }) { n -> lib.edit { renameShelf(s.id, n) } } }
    }
    @Composable private fun NameDialog(title: String, start: String, close: () -> Unit, delete: (() -> Unit)? = null, save: (String) -> Unit) {
        var t by remember { mutableStateOf(start) }
        AlertDialog(close, { Button({ save(t.trim()); close() }, enabled = t.isNotBlank()) { Text("Save") } }, dismissButton = { Row { if (delete != null) TextButton({ delete(); close() }) { Text("Delete collection") }; TextButton(close) { Text("Cancel") } } }, title = { Text(title) }, text = { OutlinedTextField(t, { t = it }, label = { Text("Name") }, singleLine = true) })
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable private fun PickedBar(l: List<Book>, shelves: List<Shelf>, trash: Boolean, sc: CoroutineScope, done: () -> Unit) {
        var menu by remember { mutableStateOf(false) }
        var shelf by remember { mutableStateOf(false) }
        var kill by remember { mutableStateOf(false) }
        fun all(vararg v: Pair<String, Any>) { val ids = l.map { it.id }; lib.edit { tx { ids.forEach { update(it, *v) } } }; done() }
        TopAppBar({ Text("${l.size} selected") }, navigationIcon = { IconButton(done) { Icon(Icons.Filled.Close, "Clear selection") } }, colors = TopAppBarDefaults.topAppBarColors(MaterialTheme.colorScheme.secondaryContainer), actions = {
            if (trash) { IconButton({ all("trashed" to false) }) { Icon(Icons.Filled.RestoreFromTrash, "Restore") }; IconButton({ kill = true }) { Icon(Icons.Filled.DeleteForever, "Delete files permanently") } }
            else { IconButton({ shelf = true }) { Icon(Icons.Filled.CollectionsBookmark, "Add to collection") }; IconButton({ all("favorite" to true) }) { Icon(Icons.Filled.Favorite, "Add to favourites") }; IconButton({ all("trashed" to true) }) { Icon(Icons.Filled.Delete, "Move to trash") }
                IconButton({ menu = true }) { Icon(Icons.Filled.MoreVert, "More") }; DropdownMenu(menu, { menu = false }) { DropdownMenuItem({ Text("Mark as To read") }, { all("status" to Status.TO_READ) }); DropdownMenuItem({ Text("Mark as Finished") }, { all("status" to Status.DONE) }); DropdownMenuItem({ Text("Clear reading status") }, { all("status" to Status.NONE) }) } }
        })
        if (shelf) ShelfDialog(shelves, emptySet(), { shelf = false; done() }) { s, on -> val ids = l.map { it.id }; lib.edit { ids.forEach { setShelf(s, it, on) } } }
        if (kill) ConfirmDelete(l.size, { kill = false }) { sc.launch { val bad = l.count { !lib.deleteForever(it) }; if (bad > 0) toast("$bad files could not be deleted."); done() } }
    }
    @Composable private fun ConfirmDelete(n: Int, close: () -> Unit, go: () -> Unit) = AlertDialog(close, { Button({ close(); go() }, colors = ButtonDefaults.buttonColors(MaterialTheme.colorScheme.error)) { Text("Delete") } }, dismissButton = { TextButton(close) { Text("Cancel") } },
        title = { Text(if (n == 1) "Delete this file?" else "Delete $n files?") }, text = { Text("This removes the book file from your device, together with its bookmarks, quotes and progress. It cannot be undone.") })
    @Composable private fun ShelfDialog(shelves: List<Shelf>, on0: Set<Long>, close: () -> Unit, set: (Long, Boolean) -> Unit) {
        var on by remember { mutableStateOf(on0) }
        var name by remember { mutableStateOf("") }
        AlertDialog(close, { Button(close) { Text("Done") } }, title = { Text("Collections") }, text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            shelves.forEach { s -> Row(Modifier.fillMaxWidth().clickable { val x = s.id !in on; on = if (x) on + s.id else on - s.id; set(s.id, x) }, verticalAlignment = Alignment.CenterVertically) { Checkbox(s.id in on, null, Modifier.padding(10.dp)); Text(s.name) } }
            Row(verticalAlignment = Alignment.CenterVertically) { OutlinedTextField(name, { name = it }, Modifier.weight(1f), label = { Text("New collection") }, singleLine = true); IconButton({ val n = name.trim(); name = ""; lib.edit { addShelf(n) } }, enabled = name.isNotBlank()) { Icon(Icons.Filled.Add, "Create collection") } }
        } })
    }

    // ---- one book ----

    @OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
    @Composable private fun Details(b: Book, shelves: List<Shelf>, close: () -> Unit) {
        val sc = rememberCoroutineScope()
        var edit by remember { mutableStateOf(false) }
        var shelf by remember { mutableStateOf(false) }
        var kill by remember { mutableStateOf(false) }
        var review by remember(b.id) { mutableStateOf(b.review) }
        val mine by produceState(emptySet<Long>(), b, shelves) { value = withContext(Dispatchers.IO) { lib.db.shelvesOf(b.id) } }
        fun set(vararg v: Pair<String, Any>) = lib.edit { update(b.id, *v) }
        Scaffold(topBar = { TopAppBar({}, navigationIcon = { IconButton(close) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } }, actions = {
            IconButton({ set("favorite" to !b.favorite) }) { Icon(if (b.favorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder, if (b.favorite) "Remove from favourites" else "Add to favourites") }
            IconButton({ runCatching { lib.share(this@MainActivity, b) }.onFailure { toast("This file cannot be shared.") } }) { Icon(Icons.Filled.Share, "Share file") }
            IconButton({ edit = true }) { Icon(Icons.Filled.Edit, "Edit details") }
            if (b.trashed) { IconButton({ set("trashed" to false) }) { Icon(Icons.Filled.RestoreFromTrash, "Restore") }; IconButton({ kill = true }) { Icon(Icons.Filled.DeleteForever, "Delete file permanently") } }
            else IconButton({ set("trashed" to true); close() }) { Icon(Icons.Filled.Delete, "Move to trash") }
        }) }) { pad -> Column(Modifier.padding(pad).verticalScroll(rememberScrollState()).padding(20.dp, 0.dp, 20.dp, 40.dp)) {
            Row { Cover(b, Modifier.width(126.dp)); Column(Modifier.padding(start = 18.dp)) {
                Text(b.title, style = MaterialTheme.typography.headlineSmall); if (b.author.isNotEmpty()) Text(b.author, Modifier.padding(top = 4.dp), color = MaterialTheme.colorScheme.primary)
                if (b.series.isNotEmpty()) Text(b.series + if (b.seriesIndex > 0) " #${"%.1f".format(Locale.ROOT, b.seriesIndex).removeSuffix(".0")}" else "", style = MaterialTheme.typography.bodySmall)
                Row(Modifier.padding(top = 8.dp)) { (1..5).forEach { i -> Icon(if (i <= b.rating) Icons.Filled.Star else Icons.Filled.StarBorder, "$i stars", Modifier.size(30.dp).clickable { set("rating" to if (b.rating == i) 0 else i) }, MaterialTheme.colorScheme.secondary) } }
            } }
            Button({ read(b) }, Modifier.fillMaxWidth().padding(vertical = 16.dp)) { Text(if (b.progress > 0 && b.progress < .995f) "Continue at ${(b.progress * 100).toInt()}%" else "Read") }
            Choice(listOf("0" to "No status", "1" to "To read", "2" to "Reading", "3" to "Finished"), "${b.status}") { set("status" to it.toInt()) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.Center) { shelves.filter { it.id in mine }.forEach { AssistChip({ shelf = true }, { Text(it.name) }) }; AssistChip({ shelf = true }, { Text("Add to collection") }, leadingIcon = { Icon(Icons.Filled.Add, null, Modifier.size(18.dp)) }) }
            if (b.description.isNotEmpty()) { var open by remember { mutableStateOf(false) }; Text(b.description, Modifier.padding(top = 12.dp).clickable { open = !open }, maxLines = if (open) Int.MAX_VALUE else 6, overflow = TextOverflow.Ellipsis) }
            OutlinedTextField(review, { review = it }, Modifier.fillMaxWidth().padding(top = 16.dp), label = { Text("My review") }, minLines = 2)
            if (review != b.review) TextButton({ set("review" to review) }) { Text("Save review") }
            Text("File", Modifier.padding(top = 18.dp, bottom = 4.dp), style = MaterialTheme.typography.titleLarge)
            listOfNotNull("Format" to b.format.uppercase(), "Size" to size(b.size), if (b.language.isEmpty()) null else "Language" to Locale.forLanguageTag(b.language).displayLanguage, if (b.publisher.isEmpty()) null else "Publisher" to b.publisher, if (b.year.isEmpty()) null else "Year" to b.year,
                "Added" to DateFormat.getDateInstance().format(Date(b.added)), "Time spent" to duration((b.seconds / 60).toInt()), "Location" to b.path).forEach { (k, v) -> Row(Modifier.padding(vertical = 4.dp)) { Text(k, Modifier.width(100.dp), color = MaterialTheme.colorScheme.onSurfaceVariant); Text(v) } }
        } }
        if (shelf) ShelfDialog(shelves, mine, { shelf = false }) { s, on -> lib.edit { setShelf(s, b.id, on) } }
        if (kill) ConfirmDelete(1, { kill = false }) { sc.launch { if (lib.deleteForever(b)) close() else toast("The file could not be deleted.") } }
        if (edit) { var t by remember { mutableStateOf(b.title) }; var a by remember { mutableStateOf(b.author) }; var s by remember { mutableStateOf(b.series) }; var n by remember { mutableStateOf(if (b.seriesIndex > 0) "${b.seriesIndex}" else "") }
            AlertDialog({ edit = false }, { Button({ set("title" to t.trim().ifEmpty { b.title }, "author" to a.trim(), "series" to s.trim(), "series_index" to (n.toFloatOrNull() ?: 0f)); edit = false }) { Text("Save") } }, dismissButton = { TextButton({ edit = false }) { Text("Cancel") } }, title = { Text("Edit details") },
                text = { Column { OutlinedTextField(t, { t = it }, label = { Text("Title") }); OutlinedTextField(a, { a = it }, label = { Text("Author") }); OutlinedTextField(s, { s = it }, label = { Text("Series") }); OutlinedTextField(n, { n = it }, label = { Text("Number in series") }) } }) }
    }
    private fun size(n: Long) = if (n >= 1 shl 20) "%.1f MB".format(n / 1048576f) else "${(n / 1024).coerceAtLeast(1)} KB"

    // ---- quotes, activity, catalogs, settings ----

    @Composable private fun Quotes(live: List<Book>, sc: CoroutineScope) {
        var q by remember { mutableStateOf("") }
        var ver by remember { mutableIntStateOf(0) }
        val marks by produceState(emptyList<Mark>(), live, ver) { value = withContext(Dispatchers.IO) { lib.db.allMarks() } }
        val by = live.associateBy { it.id }
        val l = marks.filter { m -> val b = by[m.book]; b != null && (m.kind == 1 || m.note.isNotEmpty()) && (q.isBlank() || "${m.text} ${m.note} ${b.title}".contains(q, true)) }
        val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { u -> if (u != null) sc.launch { runCatching { withContext(Dispatchers.IO) { contentResolver.openOutputStream(u, "wt")!!.use { it.write(lib.exportMarks(live).toByteArray()) } } }.onSuccess { toast("Quotes exported.") }.onFailure { toast("Export failed: ${it.message}") } } }
        Column {
            Row(Modifier.padding(16.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) { OutlinedTextField(q, { q = it }, Modifier.weight(1f), placeholder = { Text("Search quotes and notes") }, singleLine = true, shape = CircleShape); IconButton({ save.launch("leafmark-quotes.md") }, enabled = l.isNotEmpty()) { Icon(Icons.Filled.SaveAlt, "Export all as Markdown") } }
            if (l.isEmpty()) Nothing("Select text while reading to save quotes and notes. They all appear here.")
            LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { items(l, { it.id }) { m -> val b = by[m.book]!!
                Card({ sc.launch { withContext(Dispatchers.IO) { lib.db.update(b.id, "chapter" to m.chapter, "pos" to m.start); lib.refresh() }; read(b) } }, colors = CardDefaults.cardColors(MaterialTheme.colorScheme.surfaceContainer)) { Row(Modifier.height(IntrinsicSize.Min)) {
                    Box(Modifier.width(6.dp).fillMaxHeight().background(MARK_COLORS[m.color.coerceIn(0, 4)])); Column(Modifier.weight(1f).padding(14.dp)) { Text(m.text, fontFamily = FontFamily.Serif, maxLines = 8, overflow = TextOverflow.Ellipsis); if (m.note.isNotEmpty()) Text(m.note, Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.primary); Text(b.title, Modifier.padding(top = 6.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    IconButton({ sc.launch { withContext(Dispatchers.IO) { lib.db.deleteMark(m.id) }; ver++ } }) { Icon(Icons.Filled.Delete, "Delete quote", Modifier.size(20.dp)) } } } } }
        }
    }

    @Composable private fun Stats(live: List<Book>) {
        val days by produceState(emptyMap<Long, Long>(), live) { value = withContext(Dispatchers.IO) { lib.db.days() } }
        val today = LocalDate.now().toEpochDay()
        val goal = prefs.goalMinutes
        fun min(d: Long) = ((days[d] ?: 0) / 60).toInt()
        var streak = 0; run { var d = if (min(today) >= goal) today else today - 1; while (min(d) >= goal) { streak++; d-- } }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) { Box(Modifier.size(132.dp), Alignment.Center) { CircularProgressIndicator({ (min(today).toFloat() / goal).coerceAtMost(1f) }, Modifier.fillMaxSize(), strokeWidth = 12.dp, color = MaterialTheme.colorScheme.primary, trackColor = MaterialTheme.colorScheme.surfaceVariant); Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("${min(today)}", style = MaterialTheme.typography.headlineMedium); Text("of $goal min", style = MaterialTheme.typography.bodySmall) } }
                Column(Modifier.padding(start = 24.dp)) { Text("$streak day streak", style = MaterialTheme.typography.titleLarge); Text("${live.count { it.status == Status.DONE }} books finished"); Text("${duration((days.values.sum() / 60).toInt())} in total") } }
            SliderRow("Daily goal", goal.toFloat(), 5f..180f, "$goal min") { prefs.goalMinutes = (it / 5).toInt() * 5 }
            Text("Last 30 days", Modifier.padding(top = 16.dp, bottom = 8.dp), style = MaterialTheme.typography.titleLarge)
            val top = maxOf(goal, (0..29).maxOf { min(today - it) })
            Row(Modifier.fillMaxWidth().height(140.dp), Arrangement.spacedBy(3.dp), Alignment.Bottom) { (29 downTo 0).forEach { d -> val m = min(today - d); Box(Modifier.weight(1f).fillMaxHeight((m.toFloat() / top).coerceAtLeast(.015f)).background(if (m >= goal) MaterialTheme.colorScheme.primary else if (m > 0) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(3.dp))) } }
            Row { Text("30 days ago", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall); Text("Today · tallest bar $top min", style = MaterialTheme.typography.labelSmall) }
            val l = live.filter { it.seconds >= 60 }.sortedByDescending { it.seconds }.take(10)
            if (l.isNotEmpty()) Text("Most time spent", Modifier.padding(top = 24.dp, bottom = 8.dp), style = MaterialTheme.typography.titleLarge)
            l.forEach { b -> Row(Modifier.padding(vertical = 6.dp)) { Text(b.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis); Text(duration((b.seconds / 60).toInt()), color = MaterialTheme.colorScheme.primary) } }
        }
    }

    @Composable private fun Catalogs(sc: CoroutineScope) {
        var ver by remember { mutableIntStateOf(0) }
        val cats by produceState(emptyList<Catalog>(), ver) { value = withContext(Dispatchers.IO) { lib.db.catalogs() } }
        var cat by remember { mutableStateOf<Catalog?>(null) }
        var stack by remember { mutableStateOf(listOf<String>()) }
        var feed by remember { mutableStateOf<Feed?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        var adding by remember { mutableStateOf(false) }
        var entry by remember { mutableStateOf<Entry?>(null) }
        var q by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(setOf<String>()) }
        val url = stack.lastOrNull()
        LaunchedEffect(cat, url) { feed = null; error = null; val c = cat; if (c != null && url != null) withContext(Dispatchers.IO) { runCatching { Opds(c).load(url) } }.onSuccess { feed = it }.onFailure { error = it.message ?: "The catalog could not be loaded." } }
        BackHandler(cat != null) { stack = stack.dropLast(1); if (stack.isEmpty()) cat = null }
        val c = cat
        if (c == null) LazyColumn {
            items(cats, { it.id }) { x -> ListItem({ Text(x.title) }, Modifier.clickable { cat = x; stack = listOf(x.url) }, supportingContent = { Text(x.url, maxLines = 1, overflow = TextOverflow.Ellipsis) }, leadingContent = { Icon(Icons.Filled.Public, null) }, trailingContent = { IconButton({ sc.launch { withContext(Dispatchers.IO) { lib.db.deleteCatalog(x.id) }; ver++ } }) { Icon(Icons.Filled.Delete, "Remove catalog") } }) }
            item { ListItem({ Text("Add a catalog…", color = MaterialTheme.colorScheme.primary) }, Modifier.clickable { adding = true }, supportingContent = { Text("Any OPDS address, including your own Calibre server") }, leadingContent = { Icon(Icons.Filled.Add, null) }) }
        } else Column {
            val f = feed
            if (f?.search != null) OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth().padding(16.dp, 4.dp), placeholder = { Text("Search ${c.title}") }, singleLine = true, shape = CircleShape, trailingIcon = { IconButton({ sc.launch { runCatching { withContext(Dispatchers.IO) { Opds(c).searchUrl(f, q) } }.onSuccess { stack = stack + it }.onFailure { error = it.message } } }, enabled = q.isNotBlank()) { Icon(Icons.Filled.Search, "Search catalog") } })
            if (error != null) Nothing(error!!) else if (f == null) Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
            else LazyColumn { items(f.entries) { e -> ListItem({ Text(e.title) }, Modifier.clickable { if (e.downloads.isEmpty() && e.open != null) stack = stack + e.open else entry = e }, supportingContent = { Text(e.author.ifEmpty { e.summary }, maxLines = 2, overflow = TextOverflow.Ellipsis) }, leadingContent = { Remote(c, e.image, Modifier.width(44.dp).height(62.dp)) }, trailingContent = { if (e.downloads.isEmpty()) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) }) }
                if (f.next != null) item { TextButton({ stack = stack + f.next }, Modifier.fillMaxWidth()) { Text("Next page") } } }
        }
        entry?.let { e -> AlertDialog({ entry = null }, { TextButton({ entry = null }) { Text("Close") } }, title = { Text(e.title) }, text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(e.author, color = MaterialTheme.colorScheme.primary); Text(e.summary, Modifier.padding(vertical = 8.dp))
            if (e.downloads.isEmpty()) Text("This entry has no free download in a supported format.")
            e.downloads.forEach { d -> Button({ busy = busy + d.url; sc.launch { runCatching { withContext(Dispatchers.IO) { val file = Opds(c!!).download(d, e.title); try { lib.add(file) } catch (x: Exception) { file.delete(); throw x } }.also { lib.refresh() } }.onSuccess { entry = null; startActivity(ReaderActivity.intent(this@MainActivity, it)) }.onFailure { toast("Download failed: ${it.message}") }; busy = busy - d.url } }, Modifier.fillMaxWidth(), enabled = d.url !in busy) { Text(if (d.url in busy) "Downloading…" else d.label) } }
        } }) }
        if (adding) { var t by remember { mutableStateOf("") }; var u by remember { mutableStateOf("") }; var n by remember { mutableStateOf("") }; var p by remember { mutableStateOf("") }
            AlertDialog({ adding = false }, { Button({ val a = u.trim().let { if ("://" in it) it else "https://$it" }; sc.launch { withContext(Dispatchers.IO) { lib.db.addCatalog(t.trim().ifEmpty { a }, a, n.trim(), p) }; ver++ }; adding = false }, enabled = u.isNotBlank()) { Text("Add") } }, dismissButton = { TextButton({ adding = false }) { Text("Cancel") } }, title = { Text("Add a catalog") },
                text = { Column { OutlinedTextField(t, { t = it }, label = { Text("Name") }, singleLine = true); OutlinedTextField(u, { u = it }, label = { Text("OPDS address") }, singleLine = true); OutlinedTextField(n, { n = it }, label = { Text("User name (optional)") }, singleLine = true); OutlinedTextField(p, { p = it }, label = { Text("Password (optional)") }, singleLine = true, visualTransformation = PasswordVisualTransformation()) } }) }
    }
    @Composable private fun Remote(c: Catalog, url: String?, m: Modifier) { val b by produceState<ImageBitmap?>(null, url) { value = url?.let { u -> withContext(Dispatchers.IO) { runCatching { Opds(c).image(u)?.let { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }.getOrNull() } } }; Box(m, Alignment.Center) { b?.let { Image(it, null) } ?: Icon(Icons.Filled.AutoStories, null, tint = MaterialTheme.colorScheme.outlineVariant) } }

    @Composable private fun SettingsPage(sc: CoroutineScope) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val backup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { u -> if (u != null) sc.launch { runCatching { lib.backup(u) }.onSuccess { toast("Backup saved.") }.onFailure { toast("Backup failed: ${it.message}") } } }
        val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) sc.launch { runCatching { lib.restore(u) }.onSuccess { toast("Backup restored.") }.onFailure { toast("Restore failed: ${it.message}") } } }
        val sync = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u -> if (u != null) { contentResolver.takePersistableUriPermission(u, flags); prefs.syncFolder = u.toString(); sc.launch { toast(lib.sync() ?: "Sync is on.") } } }
        val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u -> if (u != null) {
            val id = android.provider.DocumentsContract.getTreeDocumentId(u); val vol = id.substringBefore(':'); val rel = id.substringAfter(':', "")
            val root = if (vol == "primary") Environment.getExternalStorageDirectory() else File("/storage/$vol")
            val f = File(root, rel); if (f.isDirectory && f.canRead()) { prefs.scanFolder = f.path; lib.scan() } else toast("That folder is not on this device's storage.") } }
        @Composable fun head(t: String) = Text(t, Modifier.padding(top = 20.dp, bottom = 4.dp), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.primary)
        @Composable fun row(t: String, s: String, f: () -> Unit) = Column(Modifier.fillMaxWidth().clickable(onClick = f).padding(vertical = 10.dp)) { Text(t); Text(s, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp, 0.dp, 20.dp, 40.dp)) {
            head("Library")
            row("Scan for books now", if (access) "Looks through ${prefs.scanFolder.ifEmpty { "all storage" }}" else "File access is off, so only opened files are listed") { if (access) lib.scan() else toast("Allow file access from the All books page first.") }
            row("Only scan one folder", prefs.scanFolder.ifEmpty { "Off" }) { folder.launch(null) }
            if (prefs.scanFolder.isNotEmpty()) TextButton({ prefs.scanFolder = ""; lib.scan() }) { Text("Scan all storage instead") }
            SwitchRow("Include text, Markdown and HTML files", prefs.includeText) { prefs.includeText = it; lib.scan() }
            head("Dictionary"); var lang by remember { mutableStateOf(false) }
            row("Translate selected words into", com.leafmark.reader.core.Translate.languages.firstOrNull { it.first == prefs.translateTo }?.second ?: "Off") { lang = true }
            if (lang) com.leafmark.reader.reader.LanguageDialog { lang = false }
            Text("English meanings come from Open English WordNet 2026 (CC BY 4.0), which is based on Princeton WordNet. They are stored in the app and need no connection.", style = MaterialTheme.typography.bodySmall)
            head("Appearance"); Choice(listOf("system" to "System", "light" to "Light", "dark" to "Dark"), prefs.appTheme) { prefs.appTheme = it }
            Text("Page colours, fonts and layout are in the Display panel while reading.", style = MaterialTheme.typography.bodySmall)
            head("Backup and sync")
            row("Save a backup", "Progress, collections, bookmarks, quotes and settings. Book files are not included.") { backup.launch("versowren-backup.json") }
            row("Restore a backup", "Merges into this library") { restore.launch(arrayOf("application/json", "application/octet-stream")) }
            CloudSettings(sc)
            row("Sync through a folder", if (prefs.syncFolder.isEmpty()) "Pick a folder that Syncthing or a similar app keeps in step across your devices" else "On") { sync.launch(null) }
            if (prefs.syncFolder.isNotEmpty()) Row { TextButton({ sc.launch { toast(lib.sync() ?: "Synced.") } }) { Text("Sync now") }; TextButton({ prefs.syncFolder = "" }) { Text("Turn off") } }
            head("Storage"); row("Clear unpacked books", "Frees space. Books are unpacked again when you open them.") { lib.clearCache(); toast("Cleared.") }
            head("About"); Text("Versowren ${packageManager.getPackageInfo(packageName, 0).versionName}. No ads, no accounts and no tracking. The network is used only for online catalogs, and for sync and translation if you turn them on.", style = MaterialTheme.typography.bodyMedium)
        }
    }

    @Composable private fun CloudSettings(sc: CoroutineScope) {
        val s by lib.cloud.status.collectAsState()
        var dialog by remember { mutableStateOf("") }
        var a by remember { mutableStateOf("") }
        var b by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        fun open(d: String) { a = ""; b = ""; error = null; dialog = d }
        fun attempt(next: String, f: suspend () -> Unit) { busy = true; error = null; sc.launch { runCatching { f() }.onSuccess { dialog = next; lib.syncAll() }.onFailure { error = if (it is java.net.UnknownHostException || it is java.net.ConnectException || it is java.net.SocketTimeoutException) "The server could not be reached. Check the address." else it.message ?: "That did not work." }; busy = false } }
        Text("Sync through your own server", Modifier.padding(top = 10.dp))
        Text(when {
            !s.on -> "Keeps your place, quotes, notes and collections the same on your phone and Mac. Everything is encrypted before it leaves the device. Book files are not sent."
            s.busy -> "Syncing…"
            s.error != null -> "Not synced: ${s.error}"
            s.last > 0 -> "On. Last synced ${android.text.format.DateUtils.getRelativeTimeSpanString(s.last, System.currentTimeMillis(), 60_000)}."
            else -> "On"
        }, style = MaterialTheme.typography.bodySmall, color = if (s.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        Row { if (!s.on) { TextButton({ open("create") }) { Text("Set up") }; TextButton({ open("join") }) { Text("Connect to another device") } }
            else { TextButton({ sc.launch { lib.syncAll() } }, enabled = !s.busy) { Text("Sync now") }; TextButton({ open("pair") }) { Text("Add a device") }; TextButton({ open("off") }) { Text("Turn off") } } }
        @Composable fun failure() { error?.let { Text(it, Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.error) } }
        when (dialog) {
            "create" -> AlertDialog({ dialog = "" }, { Button({ attempt("pair") { lib.cloud.create(a, b) } }, enabled = !busy && a.isNotBlank()) { Text(if (busy) "Connecting…" else "Turn on") } }, dismissButton = { TextButton({ dialog = "" }) { Text("Cancel") } }, title = { Text("Set up sync") },
                text = { Column { Text("Enter the address and sign-up password of your sync server."); OutlinedTextField(a, { a = it }, Modifier.padding(top = 8.dp), label = { Text("Server address") }, singleLine = true); OutlinedTextField(b, { b = it }, label = { Text("Sign-up password") }, singleLine = true, visualTransformation = PasswordVisualTransformation()); failure() } })
            "join" -> AlertDialog({ dialog = "" }, { Button({ attempt("") { lib.cloud.join(a) } }, enabled = !busy && a.isNotBlank()) { Text(if (busy) "Connecting…" else "Connect") } }, dismissButton = { TextButton({ dialog = "" }) { Text("Cancel") } }, title = { Text("Connect to another device") },
                text = { Column { Text("On the device that already syncs, choose “Add a device” and copy the pairing text here."); OutlinedTextField(a, { a = it }, Modifier.padding(top = 8.dp), label = { Text("Pairing text") }); failure() } })
            "pair" -> AlertDialog({ dialog = "" }, { Button({ getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("Versowren pairing", lib.cloud.pairing).apply { description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) } }); toast("Copied.") }) { Text("Copy") } }, dismissButton = { TextButton({ dialog = "" }) { Text("Close") } }, title = { Text("Add a device") },
                text = { Column { Text("Paste this text into Versowren on the other device. Keep it private: it unlocks everything you sync, and it cannot be recovered if every device loses it."); androidx.compose.foundation.text.selection.SelectionContainer { Text(lib.cloud.pairing, Modifier.padding(top = 12.dp), fontFamily = FontFamily.Monospace) } } })
            "off" -> AlertDialog({ dialog = "" }, { TextButton({ attempt("") { lib.cloud.off(false) } }, enabled = !busy) { Text("Turn off here") } }, dismissButton = { TextButton({ attempt("") { lib.cloud.off(true) } }, enabled = !busy) { Text("Also erase the server copy", color = MaterialTheme.colorScheme.error) } }, title = { Text("Turn off sync?") },
                text = { Column { Text("Your books, notes and progress stay on this device. Erasing the server copy stops sync on your other devices too."); failure() } })
        }
    }
}

package com.leafmark.reader.reader

import android.app.SearchManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.leafmark.reader.core.App
import com.leafmark.reader.core.Book
import com.leafmark.reader.core.Hit
import com.leafmark.reader.core.Mark
import com.leafmark.reader.ui.AppTheme
import com.leafmark.reader.ui.Choice
import com.leafmark.reader.ui.ContinueWidget
import com.leafmark.reader.ui.SliderRow
import com.leafmark.reader.ui.SwitchRow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

val MARK_COLORS = listOf(Color(0xFFF5CF5A), Color(0xFF7ECB8F), Color(0xFF7DB7EE), Color(0xFFF0958F), Color(0xFF8A9A98))

class ReaderActivity : ComponentActivity() {
    private val scope: CoroutineScope = MainScope()
    private var view by mutableStateOf<ReadView?>(null)
    private var error by mutableStateOf<String?>(null)
    private var askPassword by mutableStateOf(false)
    private val prefs get() = App.prefs

    companion object {
        fun intent(c: Context, id: Long): Intent = Intent(c, ReaderActivity::class.java).setData("leafmark://book/$id".toUri())
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        enableEdgeToEdge()
        onBackPressedDispatcher.addCallback(this) { leave() } // the page's own back steps are registered later, so they come first
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
        val id = intent.data?.lastPathSegment?.toLongOrNull() ?: return finish()
        open(id, null)
        setContent { AppTheme { Screen() } }
    }

    /** The widget or the read-aloud notification may ask for another book while one is open. */
    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        if (i.data == intent.data) return
        finish()
        startActivity(Intent(this, ReaderActivity::class.java).setData(i.data))
    }
    /** Back to the library, also when the book was opened from another app and no library is behind it. */
    private fun leave() { if (isTaskRoot) startActivity(Intent(this, com.leafmark.reader.ui.MainActivity::class.java)); finish() }

    private fun isDark() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    private fun open(id: Long, password: String?) = scope.launch {
        try {
            val lib = App.library
            val b = withContext(Dispatchers.IO) { lib.db.book(id) } ?: throw Exception("This book is no longer in the library.")
            title = b.title
            if (!withContext(Dispatchers.IO) { java.io.File(b.path).canRead() }) throw Exception("The file is missing or cannot be read:\n${b.path}")
            // Preparing a book can take a while, and a sync may bring a newer place meanwhile.
            suspend fun latest() = withContext(Dispatchers.IO) { lib.db.book(id) } ?: b
            view = if (b.isPaged) { val doc = withContext(Dispatchers.IO) { PageDoc.open(lib, b, password) }; if (doc.count == 0) throw Exception("This book has no pages."); PagesView(this@ReaderActivity, latest(), scope, doc) }
            else { val (d, c) = withContext(Dispatchers.IO) { lib.open(b) }; HtmlView(this@ReaderActivity, latest(), scope, d, c, ::isDark).also { v -> v.failed = { error = it; view = null } } }
            view?.resumed()
            view!!.save()
        } catch (e: PasswordNeeded) { askPassword = true } catch (e: Throwable) { if (e is kotlinx.coroutines.CancellationException) throw e; error = e.message?.replaceFirstChar(Char::uppercase) ?: "This book cannot be opened." }
    }

    override fun onConfigurationChanged(c: Configuration) { super.onConfigurationChanged(c); view?.restyle() } // system night mode; size changes are handled by the page itself
    override fun onResume() {
        super.onResume(); view?.resumed()
        val id = intent.data?.lastPathSegment?.toLongOrNull() ?: return
        scope.launch {
            App.library.syncAll()
            val v = view ?: return@launch
            val b = withContext(Dispatchers.IO) { App.library.db.book(id) } ?: return@launch
            if (v.synced(b)) android.widget.Toast.makeText(this@ReaderActivity, "Moved to where you stopped on another device", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    override fun onPause() { super.onPause(); val saved = view?.paused(); ContinueWidget.refresh(this); App.library.scope.launch { saved?.join(); App.library.syncAll() } }
    override fun onDestroy() { view?.close(); scope.cancel(); super.onDestroy() }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val v = view
        val d = when (e.keyCode) { KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_UP -> if (prefs.volumeKeys && !Speaker.playing) if (e.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) 1 else -1 else 0
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DPAD_RIGHT -> 1; KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_LEFT -> -1; else -> 0 }
        if (d == 0 || v == null || v.menu || v.editing != null || sheet != null) return super.dispatchKeyEvent(e)
        if (e.action == KeyEvent.ACTION_DOWN) v.turn(d)
        return true
    }

    private var sheet by mutableStateOf<String?>(null)

    @Composable private fun Screen() {
        val v = view
        val t = pageTheme(prefs, isDark())
        val bars = v == null || v.menu || !prefs.fullscreen
        LaunchedEffect(bars, t.dark) {
            WindowCompat.getInsetsController(window, window.decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (bars) show(WindowInsetsCompat.Type.systemBars()) else hide(WindowInsetsCompat.Type.systemBars())
            }
        }
        // Listening keeps the screen on whatever the setting says; pausing or the sleep timer lets it turn off again.
        val awake = prefs.keepOn || Speaker.playing
        LaunchedEffect(awake) { if (awake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        LaunchedEffect(prefs.brightness) { window.attributes = window.attributes.apply { screenBrightness = prefs.brightness } }
        LaunchedEffect(prefs.orientation) { requestedOrientation = when (prefs.orientation) { "portrait" -> ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT; "landscape" -> ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE; else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED } }
        Box(Modifier.fillMaxSize().background(Color(t.bg))) {
            when {
                error != null -> Message(error!!)
                askPassword -> PasswordDialog()
                v == null -> CircularProgressIndicator(Modifier.align(Alignment.Center), Color(t.accent))
                else -> {
                    // The page never runs under the camera, nor under the player while a book is read aloud.
                    val free = if (prefs.fullscreen) WindowInsets.displayCutout else WindowInsets.displayCutout.union(WindowInsets.systemBars)
                    val speaking = Speaker.active && Speaker.source === v
                    Box(Modifier.fillMaxSize().windowInsetsPadding(free).padding(bottom = if (speaking) 52.dp else 0.dp)) {
                        // Pages leave room for the counter themselves; scrolling text gets a strip below it.
                        val strip = prefs.showFooter && (v is PagesView || prefs.mode == "scroll")
                        Box(Modifier.fillMaxSize().padding(bottom = if (strip) 24.dp else 0.dp)) { when (v) { is HtmlView -> AndroidView({ v.web }, Modifier.fillMaxSize()) { v.start() }; is PagesView -> PagesSurface(v, isDark()) } }
                        if (prefs.showFooter && !v.menu) Text(v.footer, Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp), Color(t.fg).copy(alpha = .6f), fontSize = 11.sp, maxLines = 1)
                        if (v.bookmarkHere() != null) Icon(Icons.Filled.Bookmark, "Bookmarked", Modifier.align(Alignment.TopEnd).padding(end = 18.dp).size(26.dp), Color(t.accent))
                    }
                    if (speaking && !v.menu) SpeechBar(Modifier.align(Alignment.BottomCenter).windowInsetsPadding(free.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)), t)
                    if (prefs.edgeBrightness && !v.menu) EdgeBrightness()
                    if (prefs.warmth > 0) Box(Modifier.fillMaxSize().background(Color(1f, .55f, .1f, prefs.warmth * .35f)))
                    Chrome(v)
                }
            }
        }
    }

    @Composable private fun BoxScope.Message(m: String) = Column(Modifier.align(Alignment.Center).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        val t = pageTheme(prefs, isDark())
        Icon(Icons.Filled.ErrorOutline, null, Modifier.size(48.dp), Color(t.accent)); Spacer(Modifier.height(16.dp))
        Text(m, color = Color(t.fg)); Spacer(Modifier.height(24.dp)); Button({ leave() }) { Text("Back to library") }
    }

    @Composable private fun PasswordDialog() {
        var p by remember { mutableStateOf("") }
        AlertDialog({ leave() }, { Button({ askPassword = false; open(intent.data!!.lastPathSegment!!.toLong(), p) }) { Text("Open") } }, dismissButton = { TextButton({ leave() }) { Text("Cancel") } },
            title = { Text("Password needed") }, text = { OutlinedTextField(p, { p = it }, label = { Text("PDF password") }, singleLine = true, visualTransformation = PasswordVisualTransformation()) })
    }

    @Composable private fun BoxScope.EdgeBrightness() {
        var showing by remember { mutableStateOf(false) }
        Box(Modifier.align(Alignment.CenterStart).fillMaxHeight(.7f).width(22.dp).pointerInput(Unit) {
            detectVerticalDragGestures(onDragStart = { showing = true }, onDragEnd = { showing = false }, onDragCancel = { showing = false }) { c, d -> c.consume(); val now = if (prefs.brightness < 0) .5f else prefs.brightness; prefs.brightness = (now - d / size.height * 1.3f).coerceIn(.01f, 1f) }
        })
        if (showing) Surface(Modifier.align(Alignment.Center), RoundedCornerShape(16.dp), Color.Black.copy(alpha = .7f)) { Row(Modifier.padding(20.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.BrightnessMedium, null, tint = Color.White); Spacer(Modifier.width(8.dp)); Text("${(prefs.brightness * 100).toInt()}%", color = Color.White) } }
    }

    // ---- controls ----

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable private fun BoxScope.Chrome(v: ReadView) {
        BackHandler(v.selection != null || v.menu || v.canGoBack) { if (v.selection != null) v.clearSelection() else if (v.menu) v.menu = false else v.back() }
        AnimatedVisibility(v.menu, Modifier.align(Alignment.TopCenter), enter = slideInVertically { -it }, exit = slideOutVertically { -it }) {
            TopAppBar({ Column { Text(v.book.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium); if (v.place.isNotEmpty()) Text(v.place, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall) } },
                navigationIcon = { IconButton({ leave() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to library") } },
                actions = {
                    if (v.canSearch) IconButton({ sheet = "search" }) { Icon(Icons.Filled.Search, "Search in book") }
                    IconButton({ v.toggleBookmark() }) { Icon(if (v.bookmarkHere() != null) Icons.Filled.Bookmark else Icons.Filled.BookmarkBorder, "Bookmark this page") }
                    if (v is PagesView && v.doc.hasText) IconButton({ v.showText() }) { Icon(Icons.Filled.TextFields, "Show page text") }
                })
        }
        AnimatedVisibility(v.menu, Modifier.align(Alignment.BottomCenter), enter = slideInVertically { it }, exit = slideOutVertically { it }) {
            Surface(tonalElevation = 3.dp, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) { Column(Modifier.navigationBarsPadding().padding(16.dp, 12.dp)) {
                var drag by remember { mutableStateOf<Float?>(null) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${((drag ?: v.progress) * 100).toInt()}%", Modifier.width(44.dp), style = MaterialTheme.typography.labelLarge)
                    Slider(drag ?: v.progress, { drag = it }, Modifier.weight(1f), onValueChangeFinished = { drag?.let { p -> v.jump { v.goProgress(p) } }; drag = null })
                    if (v.canGoBack) IconButton({ v.back() }) { Icon(Icons.AutoMirrored.Filled.Undo, "Return to previous place") }
                }
                Text(v.footer, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), Arrangement.SpaceBetween) {
                    Tool(Icons.AutoMirrored.Filled.List, "Contents") { sheet = "contents" }
                    if (v is PagesView) Tool(Icons.Filled.GridView, "Pages") { sheet = "thumbs" }
                    if (v.canSpeak) Tool(Icons.Filled.Headphones, "Listen") { speak(v) }
                    Tool(Icons.Filled.SwapVert, "Auto") { v.menu = false; if (v is HtmlView) { if (prefs.mode != "scroll") { prefs.mode = "scroll"; v.restyle() }; v.autoScroll(true) } else v.auto = true }
                    Tool(Icons.Filled.FormatSize, "Display") { v.menu = false; sheet = "display" }
                    Tool(Icons.Filled.Tune, "Controls") { sheet = "controls" }
                }
            } }
        }
        if (v.auto) Surface(Modifier.align(Alignment.BottomCenter).padding(bottom = 40.dp), CircleShape, tonalElevation = 6.dp) { Row(verticalAlignment = Alignment.CenterVertically) {
            fun sp(d: Int) { prefs.autoSpeed = (prefs.autoSpeed + d).coerceIn(1, 12); if (v is HtmlView) v.autoScroll(true) }
            IconButton({ sp(-1) }) { Icon(Icons.Filled.Remove, "Slower") }; Text("Speed ${prefs.autoSpeed}"); IconButton({ sp(1) }) { Icon(Icons.Filled.Add, "Faster") }
            IconButton({ if (v is HtmlView) v.autoScroll(false) else v.auto = false }) { Icon(Icons.Filled.Close, "Stop automatic scrolling") }
        } }
        v.selection?.let { s -> SelectionBar(v, s, Modifier.align(if (s.top > .42f) Alignment.TopCenter else Alignment.BottomCenter)) }
        v.note?.let { n -> ModalBottomSheet({ v.note = null }) { Column(Modifier.padding(24.dp, 0.dp, 24.dp, 32.dp).verticalScroll(rememberScrollState())) { SelectionContainer { Text(n.text, style = MaterialTheme.typography.bodyLarge) }; if (n.link.isNotEmpty() && v is HtmlView) TextButton({ v.followNote(n) }) { Text("Go to note") } } } }
        v.editing?.let { MarkEditor(v, it) }
        v.image?.let { ImageViewer(it) { v.image = null } }
        if (v is PagesView) v.pageText?.let { PageTextSheet(v, it) }
        Speaker.error?.let { AlertDialog({ Speaker.error = null }, { TextButton({ Speaker.error = null }) { Text("OK") } }, title = { Text("Read aloud") }, text = { Text(it) }) }
        when (sheet) {
            "contents" -> ModalBottomSheet({ sheet = null }) { Contents(v) }
            "search" -> ModalBottomSheet({ sheet = null }, sheetState = rememberModalBottomSheetState(true)) { SearchSheet(v) }
            "display" -> ModalBottomSheet({ sheet = null }, scrimColor = Color.Transparent) { Display(v) }
            "controls" -> ModalBottomSheet({ sheet = null }) { Controls(v) }
            "voice" -> ModalBottomSheet({ sheet = null }) { VoiceSheet() }
            "thumbs" -> if (v is PagesView) ModalBottomSheet({ sheet = null }, sheetState = rememberModalBottomSheetState(true)) { Thumbs(v) }
        }
    }

    private val askNotify = registerForActivityResult(ActivityResultContracts.RequestPermission()) { view?.speak() }
    private fun speak(v: ReadView) {
        v.menu = false
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) askNotify.launch(android.Manifest.permission.POST_NOTIFICATIONS) else v.speak()
    }

    @Composable private fun Tool(i: ImageVector, label: String, f: () -> Unit) = Column(Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = f).padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) { Icon(i, null, tint = MaterialTheme.colorScheme.primary); Text(label, style = MaterialTheme.typography.labelSmall) }

    @Composable private fun SpeechBar(m: Modifier, t: PageTheme) = CompositionLocalProvider(LocalContentColor provides Color(t.fg)) { Column(m.fillMaxWidth().height(52.dp).background(Color(t.bg))) {
        HorizontalDivider(color = Color(t.fg).copy(alpha = .15f))
        Row(Modifier.fillMaxSize(), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
            IconButton({ Speaker.skip(-1) }) { Icon(Icons.Filled.SkipPrevious, "Previous sentence") }
            IconButton({ Speaker.toggle() }) { Icon(if (Speaker.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (Speaker.playing) "Pause" else "Play", Modifier.size(30.dp), Color(t.accent)) }
            IconButton({ Speaker.skip(1) }) { Icon(Icons.Filled.SkipNext, "Next sentence") }
            IconButton({ sheet = "voice" }) { Icon(Icons.Filled.Tune, "Voice and sleep timer") }
            IconButton({ Speaker.stop() }) { Icon(Icons.Filled.Close, "Stop reading aloud") }
        }
    } }

    @Composable private fun VoiceSheet() = Column(Modifier.padding(20.dp, 0.dp, 20.dp, 32.dp).verticalScroll(rememberScrollState())) {
        SliderRow("Speed", prefs.ttsRate, .5f..3f, "%.1f×".format(prefs.ttsRate), { Speaker.retune() }) { prefs.ttsRate = it }
        SliderRow("Pitch", prefs.ttsPitch, .5f..2f, "%.1f".format(prefs.ttsPitch), { Speaker.retune() }) { prefs.ttsPitch = it }
        Text("Sleep timer", style = MaterialTheme.typography.titleSmall)
        var custom by remember { mutableStateOf(false) }
        val set = if (Speaker.sleepAt == 0L) 0 else Speaker.sleepMinutes
        Choice(listOf("0" to "Off", "15" to "15 min", "30" to "30 min", "60" to "1 hour", "c" to if (set !in listOf(0, 15, 30, 60)) duration(set) else "Custom…"), if (set in listOf(0, 15, 30, 60)) "$set" else "c") { if (it == "c") custom = true else Speaker.sleepIn(it.toInt()) }
        if (custom) {
            var n by remember { mutableStateOf("${prefs.sleepMinutes}") }
            val m = n.toIntOrNull()?.takeIf { it in 1..1440 }
            AlertDialog({ custom = false }, { Button({ prefs.sleepMinutes = m!!; Speaker.sleepIn(m); custom = false }, enabled = m != null) { Text("Start") } }, dismissButton = { TextButton({ custom = false }) { Text("Cancel") } }, title = { Text("Sleep timer") }, text = {
                OutlinedTextField(n, { x -> n = x.filter(Char::isDigit).take(4) }, label = { Text("Stop reading after") }, suffix = { Text("minutes") }, singleLine = true, isError = m == null, supportingText = { Text("1 to 1440 minutes") }, keyboardOptions = KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number))
            })
        }
        if (Speaker.sleepAt != 0L) Text("Stops in about ${duration(((Speaker.sleepAt - System.currentTimeMillis()) / 60_000).toInt().coerceAtLeast(0) + 1)}", style = MaterialTheme.typography.bodySmall)
        if (Speaker.voices.isNotEmpty()) { Text("Voice", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
            Speaker.voices.forEach { o -> Row(Modifier.fillMaxWidth().clickable { prefs.ttsVoice = o.name; Speaker.retune() }, verticalAlignment = Alignment.CenterVertically) { RadioButton(prefs.ttsVoice == o.name, null, Modifier.padding(8.dp)); Text(o.name) } } }
        TextButton({ runCatching { startActivity(Intent("com.android.settings.TTS_SETTINGS")) } }) { Text("System speech settings") }
    }

    // ---- selection, quotes and notes ----

    private fun copy(t: String) { getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("text", t)) }
    private fun send(t: String) = startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, t), null))
    private fun lookUp(t: String) {
        // Prefer an installed dictionary or translator; otherwise look the word up on the web.
        val i = Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain").putExtra(Intent.EXTRA_PROCESS_TEXT, t).putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
        val apps = packageManager.queryIntentActivities(i, 0).filter { it.activityInfo.packageName != packageName }
        if (apps.isEmpty()) runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://en.wiktionary.org/w/index.php?search=" + Uri.encode(t)))) } else startActivity(Intent.createChooser(i, "Look up"))
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable private fun SelectionBar(v: ReadView, s: Selection, m: Modifier) = Surface(m.padding(16.dp, 48.dp), RoundedCornerShape(20.dp), tonalElevation = 6.dp, shadowElevation = 6.dp) { Column(Modifier.padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        fun quote(color: Int, then: (Mark) -> Unit = {}) { val c = v.chapter; v.clearSelection(); v.scope.launch { withContext(Dispatchers.IO) { v.lib.db.addMark(v.book.id, 1, c, s.start, s.end, s.text.trim(), color) }; v.loadMarks().join(); v.marks.filter { it.kind == 1 }.maxByOrNull { it.id }?.let(then) } }
        var translate by remember(s) { mutableStateOf(false) }
        if (isWord(s.text)) { Meaning(s.text, v.book.language); HorizontalDivider() }
        else if (translate) { Column(Modifier.fillMaxWidth().heightIn(max = 260.dp).verticalScroll(rememberScrollState()).padding(12.dp, 8.dp)) { Translated(s.text.trim(), com.leafmark.reader.core.Translate.source(v.book.language)) }; HorizontalDivider() }
        Row { MARK_COLORS.forEachIndexed { i, c -> Box(Modifier.size(44.dp).clip(CircleShape).clickable(onClickLabel = "Highlight in colour ${i + 1}") { quote(i) }.padding(8.dp).background(c, CircleShape), Alignment.Center) { if (i == 4) Text("U", color = Color.White, fontWeight = FontWeight.Bold) } } }
        FlowRow {
            TextButton({ quote(0) { v.editing = it } }) { Text("Note") }
            TextButton({ copy(s.text); v.clearSelection() }) { Text("Copy") }
            if (!isWord(s.text) && !translate) TextButton({ translate = true }) { Text("Translate") }
            TextButton({ lookUp(s.text.trim()); v.clearSelection() }) { Text("Other apps") }
            TextButton({ send("“${s.text.trim()}”\n— ${v.book.title}${if (v.book.author.isEmpty()) "" else ", ${v.book.author}"}"); v.clearSelection() }) { Text("Share") }
            TextButton({ runCatching { startActivity(Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, s.text.trim())) }; v.clearSelection() }) { Text("Web") }
        }
    } }

    @Composable private fun MarkEditor(v: ReadView, m: Mark) {
        var note by remember(m.id) { mutableStateOf(m.note) }
        var color by remember(m.id) { mutableIntStateOf(m.color) }
        AlertDialog({ v.editing = null }, { Button({ v.change { editMark(m.id, note.trim(), color) }; v.editing = null }) { Text("Save") } },
            dismissButton = { Row { TextButton({ v.change { deleteMark(m.id) }; v.editing = null }) { Text("Delete", color = MaterialTheme.colorScheme.error) }; TextButton({ send(m.text); v.editing = null }) { Text("Share") } } },
            title = { Text(if (m.kind == 0) "Bookmark" else "Quote") }, text = { Column {
                Text(m.text, maxLines = 6, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                if (m.kind == 1) Row(Modifier.padding(vertical = 8.dp)) { MARK_COLORS.forEachIndexed { i, c -> Box(Modifier.size(40.dp).clip(CircleShape).clickable { color = i }.then(if (color == i) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, CircleShape) else Modifier).padding(7.dp).background(c, CircleShape)) } }
                OutlinedTextField(note, { note = it }, Modifier.fillMaxWidth(), label = { Text("Note") }, minLines = 3)
            } })
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable private fun PageTextSheet(v: PagesView, t: String) = ModalBottomSheet({ v.pageText = null }) { Column(Modifier.padding(20.dp, 0.dp, 20.dp, 24.dp)) {
        Row { TextButton({ copy(t) }) { Text("Copy all") }; TextButton({ val c = v.chapter; v.change { addMark(v.book.id, 1, c, 0, 0, t.trim().take(2000), 0) }; v.pageText = null }) { Text("Save as quote") } }
        var word by remember { mutableStateOf<String?>(null) }
        var laid by remember { mutableStateOf<androidx.compose.ui.text.TextLayoutResult?>(null) }
        Text("Tap a word for its meaning.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        word?.let { Meaning(it, v.book.language); HorizontalDivider() }
        SelectionContainer(Modifier.verticalScroll(rememberScrollState())) { Text(t, Modifier.pointerInput(t) { detectTapGestures { p -> laid?.let { l -> val r = l.getWordBoundary(l.getOffsetForPosition(p)); word = t.substring(r.start, r.end).takeIf(::isWord) } } }, onTextLayout = { laid = it }) }
    } }

    @Composable private fun ImageViewer(path: String, close: () -> Unit) {
        val bmp by produceState<android.graphics.Bitmap?>(null, path) { value = withContext(Dispatchers.IO) { val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(path, o); BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = Integer.highestOneBit((maxOf(o.outWidth, o.outHeight) / 3000).coerceAtLeast(1)) }) } }
        var s by remember { mutableFloatStateOf(1f) }
        var o by remember { mutableStateOf(Offset.Zero) }
        BackHandler { close() }
        Box(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) { detectTransformGestures { _, p, z, _ -> s = (s * z).coerceIn(1f, 8f); o = if (s == 1f) Offset.Zero else o + p } }) {
            bmp?.let { Image(it.asImageBitmap(), "Picture from the book", Modifier.fillMaxSize().graphicsLayer { scaleX = s; scaleY = s; translationX = o.x; translationY = o.y }, contentScale = ContentScale.Fit) }
            IconButton(close, Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(12.dp)) { Icon(Icons.Filled.Close, "Close picture", tint = Color.White) }
        }
    }

    // ---- sheets ----

    @Composable private fun Contents(v: ReadView) {
        var tab by remember { mutableIntStateOf(if (v.toc.isEmpty()) 1 else 0) }
        Column(Modifier.fillMaxHeight(.85f)) {
            SecondaryTabRow(tab) { listOf("Chapters", "Bookmarks", "Quotes").forEachIndexed { i, n -> Tab(tab == i, { tab = i }, text = { Text(n) }) } }
            if (tab == 0) {
                val now = remember { v.tocIndex() }
                LazyColumn(state = rememberLazyListState((now - 3).coerceAtLeast(0))) {
                    if (v.toc.isEmpty()) item { Empty("This book has no table of contents.") }
                    itemsIndexed(v.toc) { i, t -> Row(Modifier.fillMaxWidth().clickable { sheet = null; v.menu = false; v.goToc(t) }.background(if (i == now) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent).padding((20 + t.depth * 18).dp, 13.dp, 20.dp, 13.dp)) { Text(t.title, Modifier.weight(1f), fontWeight = if (t.depth == 0) FontWeight.Medium else FontWeight.Normal); if (v is PagesView) Text("${(t.href.toIntOrNull() ?: 0) + 1}", color = MaterialTheme.colorScheme.onSurfaceVariant) } }
                }
            } else LazyColumn {
                val l = v.marks.filter { it.kind == tab - 1 }
                if (l.isEmpty()) item { Empty(if (tab == 1) "Pull down on a page, or use the bookmark button, to add a bookmark." else "Select text in the book to save a quote.") }
                itemsIndexed(l, { _, m -> m.id }) { _, m -> Row(Modifier.fillMaxWidth().clickable { sheet = null; v.menu = false; v.jump { v.go(m.chapter, m.start) } }.padding(20.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (m.kind == 1) Box(Modifier.width(5.dp).height(40.dp).background(MARK_COLORS[m.color.coerceIn(0, 4)], CircleShape)) else Icon(Icons.Filled.Bookmark, null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) { Text(m.text, maxLines = 3, overflow = TextOverflow.Ellipsis); if (m.note.isNotEmpty()) Text(m.note, maxLines = 2, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall) }
                    IconButton({ v.editing = m; sheet = null }) { Icon(Icons.Filled.Edit, "Edit") }
                } }
            }
        }
    }
    @Composable private fun Empty(t: String) = Text(t, Modifier.fillMaxWidth().padding(32.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)

    @Composable private fun SearchSheet(v: ReadView) {
        var q by remember { mutableStateOf("") }
        var hits by remember { mutableStateOf<List<Hit>?>(null) }
        var asked by remember { mutableStateOf("") }
        var job by remember { mutableStateOf<Job?>(null) }
        val sc = rememberCoroutineScope()
        fun run() { job?.cancel(); if (q.isBlank()) return; asked = q; hits = null; job = sc.launch { hits = runCatching { v.search(asked) }.getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it; emptyList() } } }
        Column(Modifier.fillMaxHeight(.9f).padding(horizontal = 16.dp).imePadding()) {
            OutlinedTextField(q, { q = it }, Modifier.fillMaxWidth(), label = { Text("Search in this book") }, singleLine = true, trailingIcon = { IconButton(::run) { Icon(Icons.Filled.Search, "Search") } }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions { run() })
            if (asked.isNotEmpty() && hits == null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 12.dp))
            hits?.let { l -> Text(when (l.size) { 0 -> "No matches"; 1 -> "1 match"; 500 -> "First 500 matches"; else -> "${l.size} matches" }, Modifier.padding(4.dp, 10.dp), style = MaterialTheme.typography.labelLarge)
                LazyColumn { itemsIndexed(l) { _, h -> Column(Modifier.fillMaxWidth().clickable { sheet = null; v.menu = false; v.goHit(h, asked) }.padding(4.dp, 10.dp)) {
                    Text(buildAnnotatedString { append("…${h.before}"); withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)) { append(h.text) }; append("${h.after}…") })
                    if (v is PagesView) Text("Page ${h.chapter + 1}", style = MaterialTheme.typography.bodySmall); HorizontalDivider(Modifier.padding(top = 10.dp)) } } } }
        }
    }

    @Composable private fun Thumbs(v: PagesView) {
        val st = androidx.compose.foundation.lazy.grid.rememberLazyGridState((v.chapter - 3).coerceAtLeast(0))
        androidx.compose.foundation.lazy.grid.LazyVerticalGrid(androidx.compose.foundation.lazy.grid.GridCells.Adaptive(100.dp), Modifier.fillMaxHeight(.9f), st, PaddingValues(12.dp)) {
            items(v.doc.count) { i ->
                val b by produceState(v.peek(i, 220), i) { value = v.bitmap(i, 220) }
                Column(Modifier.padding(6.dp).clickable { sheet = null; v.menu = false; v.jump { v.go(i, 0) } }, horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.fillMaxWidth().aspectRatio(.71f).background(Color.White).then(if (i == v.chapter) Modifier.border(3.dp, MaterialTheme.colorScheme.primary) else Modifier)) { b?.let { Image(it.asImageBitmap(), "Page ${i + 1}", Modifier.fillMaxSize()) } }
                    Text("${i + 1}", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }

    @Composable private fun Display(v: ReadView) {
        fun set(f: () -> Unit) { f(); v.restyle() }
        val pickFont = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) v.scope.launch {
            val n = withContext(Dispatchers.IO) { runCatching {
                val name = contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "font.ttf"
                val safe = name.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_")
                val f = java.io.File(v.lib.fonts, safe)
                contentResolver.openInputStream(u)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
                runCatching { android.graphics.Typeface.Builder(f).build() ?: error("bad font") }.onFailure { f.delete() }.getOrThrow()
                safe
            }.getOrNull() }
            if (n != null) set { prefs.font = "file:$n" } else android.widget.Toast.makeText(this@ReaderActivity, "That file is not a usable font.", android.widget.Toast.LENGTH_LONG).show()
        } }
        Column(Modifier.fillMaxHeight(.6f).verticalScroll(rememberScrollState()).padding(20.dp, 0.dp, 20.dp, 32.dp)) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                (PAGE_THEMES + PageTheme("custom", "Custom", prefs.customBg, prefs.customFg, prefs.customFg, false)).forEach { t ->
                    Column(Modifier.padding(end = 10.dp).clip(RoundedCornerShape(14.dp)).clickable { set { prefs.theme = t.id } }.padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.size(54.dp).background(Color(t.bg), CircleShape).border(if (prefs.theme == t.id) 3.dp else 1.dp, if (prefs.theme == t.id) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, CircleShape), Alignment.Center) { Text("Aa", color = Color(t.fg), fontWeight = FontWeight.SemiBold) }
                        Text(t.name, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            if (prefs.theme == "custom") {
                ColorRow("Background", prefs.customBg) { set { prefs.customBg = it } }
                ColorRow("Text", prefs.customFg) { set { prefs.customFg = it } }
            }
            SwitchRow("Switch to Night with the system", prefs.followSystemNight) { set { prefs.followSystemNight = it } }
            SliderRow("Brightness", if (prefs.brightness < 0) .5f else prefs.brightness, .01f..1f, if (prefs.brightness < 0) "System" else "${(prefs.brightness * 100).toInt()}%") { prefs.brightness = it }
            if (prefs.brightness >= 0) TextButton({ prefs.brightness = -1f }) { Text("Use system brightness") }
            SliderRow("Warm light", prefs.warmth, 0f..1f, "${(prefs.warmth * 100).toInt()}%") { prefs.warmth = it }
            if (v is HtmlView) {
                Text("Layout", style = MaterialTheme.typography.titleSmall); Choice(listOf("paged" to "Pages", "scroll" to "Scroll"), prefs.mode) { set { prefs.mode = it } }
                SliderRow("Text size", prefs.fontSize.toFloat(), 60f..300f, "${prefs.fontSize}%", { v.restyle() }) { prefs.fontSize = (it / 5).toInt() * 5 }
                Text("Font", style = MaterialTheme.typography.titleSmall)
                val files = v.lib.fonts.list().orEmpty().map { "file:$it" to it.substringBeforeLast('.') }
                Choice(listOf("serif" to "Serif", "sans" to "Sans", "condensed" to "Condensed", "mono" to "Mono", "casual" to "Casual") + files, prefs.font) { set { prefs.font = it } }
                TextButton({ pickFont.launch(arrayOf("font/*", "application/x-font-ttf", "application/x-font-otf", "application/octet-stream")) }) { Text("Add a font file…") }
                SliderRow("Line spacing", prefs.lineHeight, 1f..2.4f, "%.2f".format(prefs.lineHeight), { v.restyle() }) { prefs.lineHeight = it }
                SliderRow("Side margins", prefs.margin.toFloat(), 4f..72f, "${prefs.margin}", { v.restyle() }) { prefs.margin = it.toInt() }
                SliderRow("Paragraph spacing", prefs.paragraphGap, 0f..2f, "%.1f".format(prefs.paragraphGap), { v.restyle() }) { prefs.paragraphGap = it }
                SliderRow("First-line indent", prefs.indent, 0f..3f, "%.1f".format(prefs.indent), { v.restyle() }) { prefs.indent = it }
                SliderRow("Letter spacing", prefs.letterSpacing, 0f..0.15f, "%.2f".format(prefs.letterSpacing), { v.restyle() }) { prefs.letterSpacing = it }
                Text("Alignment", style = MaterialTheme.typography.titleSmall); Choice(listOf("justify" to "Justified", "start" to "Natural", "center" to "Centred"), prefs.align) { set { prefs.align = it } }
                SwitchRow("Hyphenate words", prefs.hyphens) { set { prefs.hyphens = it } }
                SwitchRow("Heavier text", prefs.bold) { set { prefs.bold = it } }
                SwitchRow("Keep the publisher's styling", prefs.publisherStyle) { set { prefs.publisherStyle = it } }
            } else {
                Text("Layout", style = MaterialTheme.typography.titleSmall); Choice(listOf("scroll" to "Continuous", "pages" to "Single pages"), prefs.pagedMode) { val c = v.chapter; prefs.pagedMode = it; v.scope.launch { delay(80); v.go(c, 0, false) } }
                SwitchRow("Crop empty margins", prefs.cropMargins) { prefs.cropMargins = it }
                SwitchRow("Apply page colours", prefs.tintPages) { prefs.tintPages = it }
                SwitchRow("Right-to-left page order", prefs.mangaOrder) { prefs.mangaOrder = it }
            }
            SwitchRow("Two pages side by side in landscape", prefs.twoColumns) { set { prefs.twoColumns = it } }
        }
    }

    @Composable private fun ColorRow(label: String, value: Int, set: (Int) -> Unit) = Column {
        val hsv = remember(label) { FloatArray(3).also { android.graphics.Color.colorToHSV(value, it) } }
        var tick by remember { mutableIntStateOf(0) }
        fun up(i: Int, x: Float) { hsv[i] = x; tick++; set(android.graphics.Color.HSVToColor(hsv)) }
        Text(label, style = MaterialTheme.typography.titleSmall)
        key(tick < 0) { listOf(0 to 359f, 1 to 1f, 2 to 1f).forEach { (i, m) -> Row(verticalAlignment = Alignment.CenterVertically) { Text(listOf("Hue", "Saturation", "Lightness")[i], Modifier.width(84.dp), style = MaterialTheme.typography.bodySmall); Slider(hsv[i].also { tick }, { up(i, it) }, valueRange = 0f..m) } } }
    }

    @Composable private fun Controls(v: ReadView) = Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp, 0.dp, 20.dp, 32.dp)) {
        Text("Tap to turn pages", style = MaterialTheme.typography.titleSmall)
        Choice(listOf("sides" to "Left / right", "right" to "Mostly forward", "vertical" to "Top / bottom", "off" to "Off"), prefs.tapZones) { prefs.tapZones = it }
        SwitchRow("Volume keys turn pages", prefs.volumeKeys) { prefs.volumeKeys = it }
        SwitchRow("Animate page turns", prefs.animate) { prefs.animate = it; v.restyle() }
        SwitchRow("Swipe the left edge for brightness", prefs.edgeBrightness) { prefs.edgeBrightness = it; v.restyle() }
        SwitchRow("Keep the screen on", prefs.keepOn) { prefs.keepOn = it }
        SwitchRow("Full screen", prefs.fullscreen) { prefs.fullscreen = it }
        SwitchRow("Show progress line", prefs.showFooter) { prefs.showFooter = it; v.restyle() }
        Text("Orientation", style = MaterialTheme.typography.titleSmall)
        Choice(listOf("auto" to "Automatic", "portrait" to "Portrait", "landscape" to "Landscape"), prefs.orientation) { prefs.orientation = it }
    }
}

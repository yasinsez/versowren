package com.leafmark.reader.reader

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.leafmark.reader.core.App
import com.leafmark.reader.core.Engine
import com.leafmark.reader.core.WordEntry
import com.leafmark.reader.core.Translate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

fun isWord(t: String) = t.trim().let { it.length in 1..60 && it.split(Regex("\\s+")).size <= 4 && it.any(Char::isLetter) }

/** The meaning of a word, shown at once from the built-in dictionary, with an optional translation. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun Meaning(text: String, language: String, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    var word by remember(text) { mutableStateOf(text.trim()) }
    var more by remember(word) { mutableStateOf(false) }
    val from = Translate.source(language)
    val found by produceState<List<WordEntry>?>(null, word) { value = null; value = withContext(Dispatchers.IO) { if (from == "en" || word != text.trim()) runCatching { Engine.define(ctx, word) }.getOrDefault(emptyList()) else emptyList() } }
    val list = found ?: return Box(modifier.height(56.dp))
    Column(modifier.fillMaxWidth().heightIn(max = if (more) 420.dp else 260.dp).verticalScroll(rememberScrollState()).padding(12.dp, 8.dp)) {
        if (list.isEmpty()) { Text(word, style = MaterialTheme.typography.titleLarge); if (from == "en") Text("Not in the built-in dictionary.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        (if (more) list else list.take(2)).forEachIndexed { n, e ->
            Row(Modifier.padding(top = if (n > 0) 8.dp else 0.dp), verticalAlignment = Alignment.CenterVertically) { Text(e.word, style = MaterialTheme.typography.titleLarge); if (e.ipa.isNotEmpty()) Text("  /${e.ipa}/", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (n == 0) Translated(e.word, from)
            val shown = if (more) e.senses else e.senses.take(if (list.size > 1) 1 else 2)
            shown.forEachIndexed { i, s ->
                Text(buildAnnotatedString {
                    if (i == 0 || shown[i - 1].pos != s.pos) withStyle(SpanStyle(color = MaterialTheme.colorScheme.primary, fontStyle = FontStyle.Italic)) { append(s.pos + "  ") }
                    append(s.text)
                    if (s.example.isNotEmpty()) withStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurfaceVariant, fontStyle = FontStyle.Italic)) { append("  “${s.example}”") }
                }, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium)
                if (more && s.synonyms.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) { s.synonyms.forEach { y -> Text(y, Modifier.clickable { word = y }.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium) } }
            }
        }
        if (list.isEmpty()) Translated(word, from)
        if (!more && (list.size > 1 || list.any { it.senses.size > 2 || it.senses.any { s -> s.synonyms.isNotEmpty() } })) Text("More meanings and synonyms", Modifier.clickable { more = true }.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun Translated(text: String, from: String) {
    val ctx = LocalContext.current
    val to = App.prefs.translateTo
    var pick by remember { mutableStateOf(false) }
    if (to.isEmpty()) Text("Show a translation too…", Modifier.clickable { pick = true }.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
    else if (to != from) {
        val r by produceState<Result<String>?>(null, text, from, to) { value = null; value = try { Result.success(Translate.run(ctx, text, from, to)) } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) } }
        val slow by produceState(false, text, to) { value = false; kotlinx.coroutines.delay(1500); value = true }
        Column(Modifier.clickable { pick = true }.padding(vertical = 4.dp)) {
            val v = r
            when {
                v == null -> Text(if (slow) "Getting the language ready. The first time needs a download…" else "…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                v.isSuccess -> { Text(v.getOrThrow(), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.secondary); Text("Translated by Google, on this device", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                else -> Text(if ((v.exceptionOrNull() as? com.google.mlkit.common.MlKitException)?.errorCode in setOf(com.google.mlkit.common.MlKitException.NETWORK_ISSUE, com.google.mlkit.common.MlKitException.UNAVAILABLE)) "This language must be downloaded once. Check your connection." else "Translation failed: ${v.exceptionOrNull()?.message ?: "unknown error"}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (pick) LanguageDialog { pick = false }
}

@Composable
fun LanguageDialog(close: () -> Unit) = AlertDialog(close, { TextButton(close) { Text("Cancel") } }, title = { Text("Translate into") }, text = { Column {
    Text("Translation runs on this device with Google ML Kit. Each language is downloaded once. Google may receive technical usage data from its library, but not what you read.", style = MaterialTheme.typography.bodySmall)
    LazyColumn(Modifier.heightIn(max = 360.dp).padding(top = 8.dp)) { items(listOf("" to "No translation") + Translate.languages) { (k, n) -> Row(Modifier.fillMaxWidth().clickable { App.prefs.translateTo = k; close() }, verticalAlignment = Alignment.CenterVertically) { RadioButton(App.prefs.translateTo == k, null, Modifier.padding(10.dp)); Text(n) } } }
} })

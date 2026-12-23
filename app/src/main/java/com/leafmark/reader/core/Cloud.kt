package com.leafmark.reader.core

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class CloudStatus(val on: Boolean = false, val busy: Boolean = false, val last: Long = 0, val error: String? = null)

/**
 * Sync through the user's own small server (see /sync). Merging and encryption happen in the
 * Rust engine; this class only moves data between the database, the engine and the network.
 */
class Cloud(ctx: Context, private val db: Db) {
    // Kept out of Android's own backups, because the code unlocks everything that is synced.
    private val conf = File(ctx.noBackupFilesDir, "cloud.json")
    private val saved = File(ctx.noBackupFilesDir, "cloud-state.json")
    private val lock = Mutex()
    private var url = ""
    private var code = ""
    val status = MutableStateFlow(CloudStatus())

    init { runCatching { JSONObject(conf.readText()).let { url = it.getString("url"); code = it.getString("code"); status.value = CloudStatus(true, last = it.optLong("last")) } } }

    /** Text that connects another device: the server address and the sync code. */
    val pairing get() = "$url#$code"

    suspend fun create(address: String, password: String) = withContext(Dispatchers.IO) {
        val u = checkAddress(address)
        val c = Engine.call(JSONObject().put("op", "sync_code")) as String
        http(u, "/v1/vault", c, JSONObject().put("password", password).toString())
        start(u, c)
    }
    suspend fun join(text: String) = withContext(Dispatchers.IO) {
        val (a, c) = text.trim().split('#').takeIf { it.size == 2 } ?: throw IOException("Paste the whole pairing text from the other device.")
        val u = checkAddress(a)
        http(u, "/v1/sync", c, "{\"since\":0,\"changes\":[]}")
        start(u, c.trim())
    }
    private suspend fun start(u: String, c: String) = lock.withLock { saved.delete(); url = u; code = c; status.value = CloudStatus(true); remember() }

    suspend fun off(erase: Boolean) = withContext(Dispatchers.IO) { lock.withLock {
        if (erase) http(url, "/v1/vault", code, null, "DELETE")
        conf.delete(); saved.delete(); url = ""; code = ""; status.value = CloudStatus()
    } }

    /** Returns true if something in the library changed. */
    suspend fun sync(): Boolean = withContext(Dispatchers.IO) { lock.withLock {
        if (code.isEmpty()) return@withLock false
        status.value = status.value.copy(busy = true)
        val r = runCatching { exchange() }
        status.value = CloudStatus(true, false, if (r.isSuccess) System.currentTimeMillis() else status.value.last, r.exceptionOrNull()?.let { if (it is EngineException || it is ServerException) it.message else "The sync server could not be reached." })
        if (r.isSuccess) remember()
        r.getOrDefault(false)
    } }

    private fun exchange(): Boolean {
        var changed = false
        attempt@ for (n in 1..4) {
            var state = if (saved.exists()) saved.readText() else ""
            var response: String? = null
            repeat(500) {
                val local = db.syncRecords()
                val s = Engine.call(JSONObject().put("op", "sync_step").put("code", code).put("state", state).put("local", local).put("response", response ?: JSONObject.NULL)) as JSONObject
                val apply = s.getJSONArray("apply").objects()
                // If the reader changed something meanwhile, start again from the last saved state.
                val clean = apply.isEmpty() || db.tx { (db.syncRecords().toString() == local.toString()).also { if (it) apply.forEach(db::syncApply) } }
                if (!clean) continue@attempt
                if (apply.isNotEmpty()) changed = true
                state = s.getString("state")
                if (response != null) write(saved, state)
                if (s.isNull("request")) return changed
                response = http(url, "/v1/sync", code, s.getString("request"))
            }
        }
        return changed
    }

    private fun remember() = write(conf, JSONObject().put("url", url).put("code", code).put("last", status.value.last).toString())
    private fun write(f: File, s: String) { val t = File(f.path + ".tmp"); t.writeText(s); if (!t.renameTo(f)) throw IOException("storage is full") }

    private class ServerException(m: String) : IOException(m)

    private fun checkAddress(a: String): String {
        val s = a.trim().trimEnd('/').let { if ("://" in it) it else "https://$it" }
        val u = runCatching { URL(s) }.getOrNull()?.takeIf { it.host.isNotEmpty() } ?: throw ServerException("That server address is not valid.")
        if (u.protocol != "https" && !(u.protocol == "http" && u.host in setOf("localhost", "127.0.0.1", "10.0.2.2"))) throw ServerException("The server address must start with https://")
        return s
    }

    private fun http(base: String, path: String, code: String, body: String?, method: String = "POST"): String {
        val token = Engine.call(JSONObject().put("op", "sync_token").put("code", code)) as String
        val c = URL(base + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method; c.connectTimeout = 15000; c.readTimeout = 30000; c.instanceFollowRedirects = false
            c.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) { c.doOutput = true; c.setRequestProperty("Content-Type", "application/json"); c.outputStream.use { it.write(body.toByteArray()) } }
            val s = c.responseCode
            if (s == 200) return c.inputStream.use { it.readBytes().decodeToString() }
            val m = runCatching { JSONObject(c.errorStream.use { it.readBytes().decodeToString() }).getString("error") }.getOrNull()
            throw ServerException(m ?: "The sync server answered with error $s.")
        } finally { c.disconnect() }
    }
}

/** Everything that syncs, in a fixed order. A file held twice counts once: the copy read last. */
private fun Db.syncRecords() = JSONArray().also { out ->
    val names = shelves().associate { it.id to it.name }
    val shelf = shelfLinks()
    val hash = HashMap<Long, String>()
    val seen = HashSet<String>()
    for (b in books().sortedWith(compareBy({ it.trashed }, { -it.moved }, { it.id }))) {
        if (b.hash.isEmpty()) continue
        hash[b.id] = b.hash
        if (!seen.add(b.hash)) continue
        out.put(JSONObject().put("k", "book").put("hash", b.hash).put("title", b.title).put("author", b.author).put("series", b.series).put("series_index", b.seriesIndex.toDouble())
            .put("chapter", b.chapter).put("offset", b.offset).put("progress", b.progress.toDouble()).put("opened", b.moved).put("status", b.status)
            .put("favorite", b.favorite).put("rating", b.rating).put("review", b.review).put("shelves", JSONArray(shelf[b.id].orEmpty().mapNotNull { names[it] }.sorted())))
    }
    for ((m, u, d) in everyMark()) out.put(JSONObject().put("k", "mark").put("uid", m.uid).put("hash", hash[m.book] ?: continue).put("kind", m.kind).put("chapter", m.chapter)
        .put("start", m.start).put("end", m.end).put("text", m.text).put("note", m.note).put("color", m.color).put("created", m.created).put("updated", u).put("deleted", d))
}

private fun Db.syncApply(r: JSONObject) {
    val copies = byHash(r.getString("hash"))
    if (r.getString("k") == "mark") {
        val b = copies.minWithOrNull(compareBy({ it.trashed }, { -it.moved }, { it.id })) ?: return
        putMark(Mark(0, r.getString("uid"), b.id, r.getInt("kind"), r.getInt("chapter"), r.getInt("start"), r.getInt("end"), r.getString("text"), r.getString("note"), r.getInt("color"), r.getLong("created")), r.getLong("updated"), r.getBoolean("deleted"))
        return
    }
    val want = r.getJSONArray("shelves").let { a -> (0 until a.length()).map { addShelf(a.getString(it)) } }.toSet()
    for (b in copies) {
        update(b.id, "title" to r.getString("title").ifEmpty { b.title }, "author" to r.getString("author"), "series" to r.getString("series"), "series_index" to r.getDouble("series_index").toFloat(),
            "chapter" to r.getInt("chapter"), "pos" to r.getInt("offset"), "progress" to r.getDouble("progress").toFloat(), "moved" to r.getLong("opened"), "opened" to maxOf(b.opened, r.getLong("opened")),
            "status" to r.getInt("status"), "favorite" to r.getBoolean("favorite"), "rating" to r.getInt("rating"), "review" to r.getString("review"))
        val have = shelvesOf(b.id)
        (want - have).forEach { setShelf(it, b.id, true) }
        // A collection renamed or removed elsewhere leaves nothing behind here.
        (have - want).forEach { setShelf(it, b.id, false); if (shelfBooks(it).isEmpty()) deleteShelf(it) }
    }
}

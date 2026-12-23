package com.leafmark.reader.core

import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

class EngineException(message: String) : Exception(message)

data class TocItem(val title: String, val href: String, val depth: Int)
data class Chapter(val href: String, val title: String, val chars: Int)
data class Content(val kind: String, val title: String, val chapters: List<Chapter>, val toc: List<TocItem>)
data class Sense(val pos: String, val text: String, val example: String, val synonyms: List<String>)
data class WordEntry(val word: String, val ipa: String, val senses: List<Sense>)
data class Hit(val chapter: Int, val nth: Int, val before: String, val text: String, val after: String)

/** Bridge to the Rust engine. All calls block, so use them off the main thread. */
object Engine {
    init { System.loadLibrary("leafmark") }

    @JvmStatic private external fun nCall(request: String): String
    @JvmStatic private external fun nProbe(path: String, cover: String): String
    @JvmStatic private external fun nConvert(path: String, dir: String): String
    @JvmStatic private external fun nSearch(dir: String, query: String): String
    @JvmStatic private external fun nFingerprint(path: String): String
    @JvmStatic private external fun nPdfToc(path: String): String
    @JvmStatic private external fun nDjvuOpen(path: String): Long
    @JvmStatic private external fun nDjvuClose(handle: Long)
    @JvmStatic private external fun nDjvuInfo(handle: Long): String
    @JvmStatic private external fun nDjvuText(handle: Long, page: Int): String
    @JvmStatic private external fun nDjvuRender(handle: Long, page: Int, width: Int): ByteArray

    private fun unwrap(s: String): Any {
        val o = JSONObject(s)
        if (o.has("error")) throw EngineException(o.getString("error"))
        return o.get("ok")
    }

    fun call(request: JSONObject): Any = unwrap(nCall(request.toString()))
    /** Look a word up in the built-in dictionary, which is read straight from the app's own package. */
    fun define(ctx: android.content.Context, word: String): List<WordEntry> {
        val at = ctx.assets.openFd("dict.bin").use { it.startOffset }
        return (call(JSONObject().put("op", "define").put("dict", ctx.packageCodePath).put("base", at).put("word", word)) as JSONArray).objects().map { e -> WordEntry(e.getString("word"), e.getString("ipa"), e.getJSONArray("senses").objects().map { s ->
            Sense(s.getString("pos"), s.getString("text"), s.getString("example"), s.getJSONArray("synonyms").let { a -> (0 until a.length()).map(a::getString) }) }) }
    }
    fun probe(path: String, cover: String) = unwrap(nProbe(path, cover)) as JSONObject
    fun convert(path: String, dir: String) = content(unwrap(nConvert(path, dir)) as JSONObject)
    fun fingerprint(path: String) = unwrap(nFingerprint(path)) as String
    fun pdfToc(path: String): List<TocItem> = toc(unwrap(nPdfToc(path)) as JSONArray)
    fun search(dir: String, q: String): List<Hit> = (unwrap(nSearch(dir, q)) as JSONArray).objects().map {
        Hit(it.getInt("chapter"), it.getInt("nth"), it.getString("before"), it.getString("text"), it.getString("after"))
    }

    fun content(o: JSONObject) = Content(
        o.getString("kind"), o.getJSONObject("meta").getString("title"),
        o.getJSONArray("chapters").objects().map { Chapter(it.getString("href"), it.getString("title"), it.getInt("chars")) },
        toc(o.getJSONArray("toc")),
    )
    private fun toc(a: JSONArray) = a.objects().map { TocItem(it.getString("title"), it.getString("href"), it.getInt("depth")) }

    /** A DjVu document. Calls are serialised so the native handle is never used after close. */
    class Djvu(path: String) : Closeable {
        private var h = nDjvuOpen(path).also { if (it == 0L) throw EngineException("damaged DjVu file") }
        val sizes: List<Pair<Int, Int>>
        val toc: List<TocItem>
        init {
            val o = unwrap(nDjvuInfo(h)) as JSONObject
            val a = o.getJSONArray("sizes")
            sizes = (0 until a.length()).map { a.getJSONArray(it).let { p -> p.getInt(0) to p.getInt(1) } }
            toc = toc(o.getJSONArray("toc"))
        }
        @Synchronized fun text(page: Int): String = if (h == 0L) "" else unwrap(nDjvuText(h, page)) as String
        @Synchronized fun render(page: Int, width: Int): Bitmap? {
            if (h == 0L) return null
            val b = nDjvuRender(h, page, width)
            if (b.size < 8) return null
            val buf = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            val bmp = Bitmap.createBitmap(buf.int, buf.int, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(buf)
            return bmp
        }
        @Synchronized override fun close() { if (h != 0L) nDjvuClose(h); h = 0 }
    }
}

fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }

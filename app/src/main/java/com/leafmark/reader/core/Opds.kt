package com.leafmark.reader.core

import android.util.Base64
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder

data class Download(val url: String, val type: String, val label: String)
data class Entry(val title: String, val author: String, val summary: String, val open: String?, val image: String?, val downloads: List<Download>)
data class Feed(val title: String, val entries: List<Entry>, val next: String?, val search: String?)

/** Client for OPDS 1.x book catalogs. */
class Opds(private val cat: Catalog) {
    private fun connect(url: String): HttpURLConnection {
        var u = URL(url)
        repeat(6) {
            if (u.protocol != "http" && u.protocol != "https") throw IOException("unsupported address")
            val c = u.openConnection() as HttpURLConnection
            c.connectTimeout = 15000; c.readTimeout = 30000; c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "Versowren/1.2")
            // Credentials go only to the catalog's own server.
            val home = URL(cat.url)
            if (cat.user.isNotEmpty() && u.host == home.host && u.protocol == home.protocol && u.port == home.port) c.setRequestProperty("Authorization", "Basic " + Base64.encodeToString("${cat.user}:${cat.pass}".toByteArray(), Base64.NO_WRAP))
            when (val s = c.responseCode) {
                in 200..299 -> return c
                in 300..399 -> { u = URL(u, c.getHeaderField("Location") ?: throw IOException("bad redirect")); c.disconnect() }
                401 -> throw IOException("The catalog needs a correct user name and password.")
                else -> throw IOException("The catalog answered with error $s.")
            }
        }
        throw IOException("too many redirects")
    }
    private fun abs(base: String, h: String) = runCatching { URI(base).resolve(h.replace(" ", "%20")).toString() }.getOrDefault(h)

    fun load(url: String): Feed = connect(url).let { c -> c.inputStream.use { parse(it, c.url.toString()) } }

    fun searchUrl(f: Feed, q: String): String {
        val e = URLEncoder.encode(q, "UTF-8")
        var t = f.search ?: throw IOException("This catalog has no search.")
        if (!t.contains("{searchTerms}")) connect(t).let { c -> c.inputStream.use { i ->
            val p = Xml.newPullParser().apply { setInput(i, null) }; var found: String? = null
            while (p.next() != XmlPullParser.END_DOCUMENT) if (p.eventType == XmlPullParser.START_TAG && p.name.substringAfter(':') == "Url" && p.getAttributeValue(null, "type").orEmpty().contains("atom")) { found = p.getAttributeValue(null, "template"); break }
            t = abs(c.url.toString(), found?.replace("{", "%7B")?.replace("}", "%7D") ?: throw IOException("This catalog has no search.")).replace("%7B", "{").replace("%7D", "}")
        } }
        return t.replace("{searchTerms}", e).replace(Regex("\\{[^}]*\\?\\}"), "")
    }

    private fun parse(i: InputStream, base: String): Feed {
        val p = Xml.newPullParser().apply { setInput(i, null) }
        var title = ""; var next: String? = null; var search: String? = null
        val out = mutableListOf<Entry>()
        var inE = false; var inA = false
        var t = ""; val au = mutableListOf<String>(); var sum = ""; var open: String? = null; var img: String? = null; var dl = mutableListOf<Download>()
        fun text(): String { val b = StringBuilder(); var d = 1; while (d > 0) when (p.next()) { XmlPullParser.TEXT -> b.append(p.text); XmlPullParser.START_TAG -> d++; XmlPullParser.END_TAG -> d--; XmlPullParser.END_DOCUMENT -> return b.toString() }; return b.toString().trim() }
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            val n = p.name?.substringAfter(':')
            if (p.eventType == XmlPullParser.START_TAG) when (n) {
                "entry" -> { inE = true; t = ""; au.clear(); sum = ""; open = null; img = null; dl = mutableListOf() }
                "title" -> if (inE) t = text() else title = text()
                "author" -> inA = true
                "name" -> if (inA && inE) au += text()
                "summary", "content" -> if (inE && sum.isEmpty()) sum = text().replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
                "link" -> {
                    val rel = p.getAttributeValue(null, "rel").orEmpty(); val type = p.getAttributeValue(null, "type").orEmpty(); val h = p.getAttributeValue(null, "href")?.let { x -> if ("{" in x) x else abs(base, x) } ?: continue
                    if (!inE) { if (rel == "next") next = h; if (rel == "search") search = if ("{" in h && !h.startsWith("http")) abs(base, h.substringBefore('{')) + "{" + h.substringAfter('{') else h }
                    else if (rel.startsWith("http://opds-spec.org/acquisition") && !rel.endsWith("/buy") && !rel.endsWith("/borrow")) ext(type)?.let { e -> dl += Download(h, e, p.getAttributeValue(null, "title")?.let { x -> "${e.uppercase()} – $x" } ?: e.uppercase()) }
                    else if (rel.contains("image") || rel.contains("thumbnail")) { if (img == null || rel.contains("thumbnail")) img = h }
                    else if (type.contains("atom+xml") && rel != "self") open = open ?: h
                }
            } else if (p.eventType == XmlPullParser.END_TAG) when (n) { "author" -> inA = false; "entry" -> { inE = false; out += Entry(t, au.joinToString(", "), sum, open, img, dl.distinctBy { it.url }) } }
        }
        return Feed(title, out, next, search)
    }
    private fun ext(t: String) = when (t.substringBefore(';').trim()) {
        "application/epub+zip" -> "epub"; "application/pdf" -> "pdf"; "application/x-mobipocket-ebook" -> "mobi"; "application/vnd.amazon.ebook", "application/vnd.amazon.mobi8-ebook", "application/x-mobi8-ebook" -> "azw3"
        "application/fb2+zip" -> "fb2.zip"; "application/fb2", "application/x-fictionbook+xml" -> "fb2"; "image/vnd.djvu", "image/x-djvu" -> "djvu"; "application/vnd.comicbook+zip", "application/x-cbz" -> "cbz"; "application/vnd.comicbook-rar", "application/x-cbr" -> "cbr"; else -> null }

    fun image(url: String): ByteArray? = runCatching { if (url.startsWith("data:")) Base64.decode(url.substringAfter(','), 0) else connect(url).inputStream.use { it.readNBytesCompat(4 shl 20) } }.getOrNull()
    private fun InputStream.readNBytesCompat(max: Int): ByteArray { val o = java.io.ByteArrayOutputStream(); val b = ByteArray(16384); while (o.size() < max) { val n = read(b); if (n < 0) break; o.write(b, 0, n) }; return o.toByteArray() }

    fun download(d: Download, name: String): File {
        val f = App.library.downloadTarget("$name.${d.type}")
        val tmp = File(f.parentFile, ".part-${System.nanoTime()}")
        try { connect(d.url).inputStream.use { i -> tmp.outputStream().use { i.copyTo(it) } }; if (!tmp.renameTo(f)) throw IOException("cannot save the book") } finally { tmp.delete() }
        return f
    }
}

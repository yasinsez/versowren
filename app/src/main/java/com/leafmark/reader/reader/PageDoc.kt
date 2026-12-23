package com.leafmark.reader.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.pdf.LoadParams
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import com.leafmark.reader.core.Book
import com.leafmark.reader.core.Engine
import com.leafmark.reader.core.Library
import com.leafmark.reader.core.TocItem
import java.io.Closeable
import java.io.File

class PasswordNeeded : Exception("This PDF needs a password.")

/** A book made of fixed pages. Methods block; [render] may be called from several threads. */
interface PageDoc : Closeable {
    val count: Int
    val toc: List<TocItem>
    val hasText: Boolean
    fun ratio(i: Int): Float // height / width
    fun render(i: Int, width: Int): Bitmap?
    fun text(i: Int): String

    companion object {
        fun open(lib: Library, b: Book, password: String?): PageDoc = when (b.format) {
            "pdf" -> PdfDoc(File(b.path), password)
            "djvu" -> DjvuDoc(b.path)
            else -> lib.open(b).let { (d, c) -> ImageDoc(c.chapters.map { File(d, "r/${it.href}") }, c.toc) }
        }
    }
}

private class PdfDoc(f: File, password: String?) : PageDoc {
    private val fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    private var closed = false
    private val r = try {
        if (password != null && Build.VERSION.SDK_INT >= 35) PdfRenderer(fd, LoadParams.Builder().setPassword(password).build()) else PdfRenderer(fd)
    } catch (e: SecurityException) { fd.close(); if (Build.VERSION.SDK_INT >= 35) throw PasswordNeeded() else throw Exception("Password-protected PDFs need Android 15 or newer.") }
    catch (e: Exception) { fd.close(); throw Exception("This PDF is damaged and cannot be opened.") }
    override val count = r.pageCount
    override val toc = runCatching { Engine.pdfToc(f.path) }.getOrDefault(emptyList())
    override val hasText = Build.VERSION.SDK_INT >= 35
    private val ratios = arrayOfNulls<Float>(count)
    @Synchronized override fun ratio(i: Int): Float = ratios[i] ?: (if (closed) 1.41f else runCatching { r.openPage(i).use { it.height.toFloat() / it.width } }.getOrDefault(1.41f)).also { ratios[i] = it }
    @Synchronized override fun render(i: Int, width: Int): Bitmap? {
        if (closed) return null
        return runCatching { r.openPage(i).use { p ->
            val h = (width.toFloat() * p.height / p.width).toInt().coerceAtLeast(1)
            Bitmap.createBitmap(width, h, Bitmap.Config.ARGB_8888).also { it.eraseColor(Color.WHITE); p.render(it, null, Matrix().apply { setScale(width.toFloat() / p.width, h.toFloat() / p.height) }, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
        } }.getOrNull()
    }
    @Synchronized override fun text(i: Int): String = if (closed || Build.VERSION.SDK_INT < 35) "" else runCatching { r.openPage(i).use { p -> p.textContents.joinToString("\n") { it.text } } }.getOrDefault("")
    @Synchronized override fun close() { if (!closed) { closed = true; r.close(); fd.close() } }
}

private class DjvuDoc(path: String) : PageDoc {
    private val d = Engine.Djvu(path)
    override val count = d.sizes.size
    override val toc = d.toc
    override val hasText = true
    override fun ratio(i: Int) = d.sizes[i].let { it.second.toFloat() / it.first.coerceAtLeast(1) }
    override fun render(i: Int, width: Int) = d.render(i, width)
    override fun text(i: Int) = d.text(i)
    override fun close() = d.close()
}

private class ImageDoc(private val files: List<File>, override val toc: List<TocItem>) : PageDoc {
    override val count = files.size
    override val hasText = false
    private val ratios = java.util.concurrent.ConcurrentHashMap<Int, Float>()
    override fun ratio(i: Int) = ratios.getOrPut(i) { BitmapFactory.Options().apply { inJustDecodeBounds = true }.let { o -> BitmapFactory.decodeFile(files[i].path, o); if (o.outWidth > 0) o.outHeight.toFloat() / o.outWidth else 1.5f } }
    override fun render(i: Int, width: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(files[i].path, o)
        if (o.outWidth <= 0) return null
        return BitmapFactory.decodeFile(files[i].path, BitmapFactory.Options().apply { inSampleSize = Integer.highestOneBit((o.outWidth / width).coerceAtLeast(1)) })
    }
    override fun text(i: Int) = ""
    override fun close() {}
}

/** Part of the page that holds content, as fractions, ignoring blank margins. */
fun contentBox(b: Bitmap): RectF {
    val w = 120
    val h = (120f * b.height / b.width).toInt().coerceIn(1, 1200)
    val s = Bitmap.createScaledBitmap(b, w, h, true)
    val px = IntArray(w * h)
    s.getPixels(px, 0, w, 0, 0, w, h)
    val bg = px[w * 2 + 2]
    fun lum(c: Int) = (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10
    val ink = { x: Int, y: Int -> kotlin.math.abs(lum(px[y * w + x]) - lum(bg)) > 28 }
    var l = w; var t = h; var r = -1; var bt = -1
    for (y in 1 until h - 1) for (x in 1 until w - 1) if (ink(x, y)) { if (x < l) l = x; if (x > r) r = x; if (y < t) t = y; if (y > bt) bt = y }
    if (r - l < w / 5 || bt - t < h / 8) return RectF(0f, 0f, 1f, 1f)
    return RectF((l - 3f).coerceAtLeast(0f) / w, (t - 3f).coerceAtLeast(0f) / h, (r + 4f).coerceAtMost(w.toFloat()) / w, (bt + 4f).coerceAtMost(h.toFloat()) / h)
}

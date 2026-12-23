package com.leafmark.reader.core

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.MlKit
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Translation on the device with Google's ML Kit. The library is not even started until a
 * language has been chosen, so nothing contacts Google unless the reader asks for translation.
 */
object Translate {
    private var started = false
    private var client: Pair<String, Translator>? = null

    val languages: List<Pair<String, String>> by lazy {
        val mine = Locale.getDefault().language
        TranslateLanguage.getAllLanguages().map { it to Locale.forLanguageTag(it).displayLanguage }.sortedWith(compareBy({ it.first != mine }, { it.second }))
    }
    /** The book's language, or English when the book does not say. */
    fun source(book: String) = TranslateLanguage.fromLanguageTag(book.replace('_', '-').substringBefore('-').lowercase()) ?: "en"

    /** The first use of a language downloads its model. */
    suspend fun run(ctx: Context, text: String, from: String, to: String): String {
        if (!started) { MlKit.initialize(ctx.applicationContext); started = true }
        val key = "$from>$to"
        val c = client?.takeIf { it.first == key }?.second ?: Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(from).setTargetLanguage(to).build()).also { client?.second?.close(); client = key to it }
        c.downloadModelIfNeeded().await()
        return c.translate(text.take(3000)).await()
    }
    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { k ->
        addOnCompleteListener { t -> val e = t.exception; if (e != null) k.resumeWithException(e) else if (t.isCanceled) k.cancel() else k.resume(t.result) }
    }
}

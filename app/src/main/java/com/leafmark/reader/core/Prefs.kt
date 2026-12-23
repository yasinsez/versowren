package com.leafmark.reader.core

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** Settings that are both saved and observable from Compose. */
class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val names = mutableMapOf<String, (Any) -> Unit>()

    private inner class P<T : Any>(private val def: T, name: String) : ReadWriteProperty<Any?, T> {
        @Suppress("UNCHECKED_CAST") private var s by mutableStateOf((sp.all[name] as? T)?.takeIf { it::class == def::class } ?: def)
        init {
            @Suppress("UNCHECKED_CAST")
            names[name] = { v -> val c: Any = when (def) { is Float -> (v as Number).toFloat(); is Int -> (v as Number).toInt(); is Long -> (v as Number).toLong(); else -> v }; if (c::class == def::class) save(name, c as T) }
        }
        private fun save(n: String, v: T) {
            s = v
            sp.edit().apply { when (v) { is Int -> putInt(n, v); is Long -> putLong(n, v); is Float -> putFloat(n, v); is Boolean -> putBoolean(n, v); is String -> putString(n, v) } }.apply()
        }
        override fun getValue(thisRef: Any?, property: KProperty<*>) = s
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) = save(property.name, value)
    }
    private fun <T : Any> pref(def: T) = object { operator fun provideDelegate(t: Any?, p: KProperty<*>): ReadWriteProperty<Any?, T> = P(def, p.name) }

    // Library
    var grid by pref(true)
    var sort by pref("opened")
    var descending by pref(true)
    var appTheme by pref("system")
    var includeText by pref(false)
    var scanFolder by pref("")
    var syncFolder by pref("")
    var goalMinutes by pref(20)

    // Page appearance
    var theme by pref("day")
    var followSystemNight by pref(false)
    var customBg by pref(0xFFE8EFE6.toInt())
    var customFg by pref(0xFF24302A.toInt())
    var font by pref("serif")
    var fontSize by pref(115)
    var lineHeight by pref(1.5f)
    var margin by pref(22)
    var paragraphGap by pref(0.4f)
    var indent by pref(1.2f)
    var letterSpacing by pref(0f)
    var bold by pref(false)
    var align by pref("justify")
    var hyphens by pref(true)
    var publisherStyle by pref(false)

    // Reading behaviour
    var mode by pref("paged")
    var twoColumns by pref(true)
    var animate by pref(true)
    var volumeKeys by pref(true)
    var tapZones by pref("sides")
    var keepOn by pref(true)
    var fullscreen by pref(true)
    var orientation by pref("auto")
    var brightness by pref(-1f)
    var warmth by pref(0f)
    var edgeBrightness by pref(true)
    var showFooter by pref(true)
    var autoSpeed by pref(3)

    // Page-image books
    var pagedMode by pref("scroll")
    var cropMargins by pref(false)
    var mangaOrder by pref(false)
    var tintPages by pref(true)

    var translateTo by pref("")

    // Read aloud
    var sleepMinutes by pref(45)
    var ttsRate by pref(1f)
    var ttsPitch by pref(1f)
    var ttsVoice by pref("")

    private val local = setOf("scanFolder", "syncFolder")
    fun export() = JSONObject().apply { sp.all.filterKeys { it in names && it !in local }.forEach { (k, v) -> put(k, v) } }
    fun import(o: JSONObject) = o.keys().forEach { k -> if (k !in local) names[k]?.let { f -> runCatching { f(o.get(k)) } } }
}

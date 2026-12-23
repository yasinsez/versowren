package com.leafmark.reader.reader

import com.leafmark.reader.core.Prefs

data class PageTheme(val id: String, val name: String, val bg: Int, val fg: Int, val accent: Int, val dark: Boolean)

private fun c(v: Long) = v.toInt()
val PAGE_THEMES = listOf(
    PageTheme("day", "Day", c(0xFFFDFDFB), c(0xFF1B1F1E), c(0xFF0F766E), false),
    PageTheme("paper", "Paper", c(0xFFF6EFDF), c(0xFF33291B), c(0xFFA3561B), false),
    PageTheme("sage", "Sage", c(0xFFDDE8DB), c(0xFF21302A), c(0xFF1F6B52), false),
    PageTheme("dusk", "Dusk", c(0xFF2B3238), c(0xFFC9D1D3), c(0xFFF2A541), true),
    PageTheme("night", "Night", c(0xFF14191B), c(0xFFA9B4B3), c(0xFF5FBFAE), true),
    PageTheme("black", "Black", c(0xFF000000), c(0xFF9A9A9A), c(0xFFD98E3A), true),
)
private fun luminance(v: Int) = ((v shr 16 and 255) * 3 + (v shr 8 and 255) * 6 + (v and 255)) / 10
fun pageTheme(p: Prefs, systemDark: Boolean): PageTheme {
    val id = if (p.followSystemNight && systemDark && p.theme !in setOf("dusk", "night", "black")) "night" else p.theme
    if (id == "custom") return luminance(p.customBg).let { PageTheme("custom", "Custom", p.customBg, p.customFg, if (it < 110) c(0xFFF2A541) else c(0xFF0F766E), it < 110) }
    return PAGE_THEMES.firstOrNull { it.id == id } ?: PAGE_THEMES[0]
}

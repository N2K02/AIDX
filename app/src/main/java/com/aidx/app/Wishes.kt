package com.aidx.app

import com.aidx.engine.ColourHelp
import com.aidx.engine.PictureLook

/** What the user may prefer, without Android classes, so every rule can be tested directly. */

internal enum class Turn(val label: String) { PHONE("As I hold the phone"), VIDEO("Follow the video"), WIDE("Always wide"), TALL("Always upright") }
internal enum class Shade(val label: String) { SYSTEM("Like the phone"), LIGHT("Light"), DARK("Dark") }

/** The user's choice for the picture as text. Anything damaged or impossible becomes the original. */
internal object Looks {
    fun save(l: PictureLook): String = if (!l.changed) "" else listOf(l.brightness, l.contrast, l.saturation, l.gamma, l.temperature, l.tint).joinToString(" ") + " ${if (l.automatic) 1 else 0} ${l.help.name}"
    fun load(text: String): PictureLook {
        val p = text.split(' '); val n = p.take(6).mapNotNull { it.toFloatOrNull()?.takeIf(Float::isFinite) }
        if (p.size != 8 || n.size != 6) return PictureLook()
        return PictureLook(n[0].coerceIn(-0.5f, 0.5f), n[1].coerceIn(0f, 2f), n[2].coerceIn(0f, 3f), n[3].coerceIn(0.3f, 3f), p[6] == "1", n[4].coerceIn(-1f, 1f), n[5].coerceIn(-1f, 1f), ColourHelp.entries.firstOrNull { it.name == p[7] } ?: ColourHelp.NONE)
    }
}

internal object TurnRules {
    /** True for wide, false for upright, null to leave the screen alone. */
    fun wide(turn: Turn, width: Int, height: Int, pixelRatio: Float): Boolean? = when (turn) {
        Turn.PHONE -> null
        Turn.WIDE -> true
        Turn.TALL -> false
        Turn.VIDEO -> if (width <= 0 || height <= 0 || width == height) null else width * (if (pixelRatio > 0) pixelRatio else 1f) > height
    }
}

internal object Languages {
    /** An empty code means the languages of the phone. */
    val all = listOf(
        "" to "Like the phone", "en" to "English", "fr" to "Français", "de" to "Deutsch", "es" to "Español", "it" to "Italiano", "pt" to "Português", "nl" to "Nederlands", "pl" to "Polski",
        "ru" to "Русский", "tr" to "Türkçe", "ar" to "العربية", "hi" to "हिन्दी", "ta" to "தமிழ்", "ur" to "اردو", "zh" to "中文", "ja" to "日本語", "ko" to "한국어",
    )
    fun name(code: String) = all.firstOrNull { it.first == code }?.second ?: code
}

internal object MobileData {
    /** Only addresses on the internet cost mobile data; files and devices at home do not. */
    fun ask(wanted: Boolean, uri: String, metered: Boolean, allowed: Boolean): Boolean =
        wanted && metered && !allowed && (uri.startsWith("http", true) || uri.startsWith("rtsp", true)) && !home(uri)

    private fun home(uri: String): Boolean {
        val host = uri.substringAfter("://").substringBefore('/').substringAfterLast('@').substringBefore(':')
        return host == "localhost" || host.endsWith(".local", true) || HttpRules.atHome(host)
    }
}

/** How subtitles look. Android's own look applies until something is chosen. */
internal data class SubtitleStyle(val colour: Int = 0, val back: Int = 0, val edge: Int = 0, val bold: Boolean = false) {
    val chosen get() = this != SubtitleStyle()
    fun save() = "$colour,$back,$edge,${if (bold) 1 else 0}"

    companion object {
        val colours = listOf("Automatic" to 0xFFFFFFFF.toInt(), "White" to 0xFFFFFFFF.toInt(), "Yellow" to 0xFFFFEB3B.toInt(), "Green" to 0xFF9CFF8F.toInt(), "Blue" to 0xFF8FE3FF.toInt())
        val backs = listOf("None" to 0, "Shaded" to 0x88000000.toInt(), "Black" to 0xFF000000.toInt())
        val edges = listOf("Outline", "Shadow", "None")
        fun load(text: String): SubtitleStyle {
            val p = text.split(',').mapNotNull { it.toIntOrNull() }
            if (p.size != 4 || p[0] !in colours.indices || p[1] !in backs.indices || p[2] !in edges.indices) return SubtitleStyle()
            return SubtitleStyle(p[0], p[1], p[2], p[3] == 1)
        }
    }
}

/** Own equalizer: loudness of each band in tenths of a decibel. */
internal object Bands {
    fun save(levels: List<Int>) = levels.joinToString(",")
    fun load(text: String, bands: Int): List<Int> {
        val p = text.split(',').mapNotNull { it.toIntOrNull() }
        return if (p.size == bands) p.map { it.coerceIn(-150, 150) } else List(bands) { 0 }
    }
    fun name(hertz: Int) = if (hertz >= 1000) "${(hertz + 500) / 1000} kHz" else "$hertz Hz"
}

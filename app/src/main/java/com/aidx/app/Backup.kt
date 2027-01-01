package com.aidx.app

import android.content.Context
import android.content.SharedPreferences

/** Settings as a text file, free of Android so it can be tested directly. */
internal object BackupText {
    private const val HEAD = "AIDX backup 1"
    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r").replace("\u001F", "\\u")
    private fun raw(s: String): String {
        val b = StringBuilder(); var i = 0
        while (i < s.length) { val c = s[i++]; if (c != '\\' || i >= s.length) b.append(c) else b.append(when (val e = s[i++]) { 't' -> '\t'; 'n' -> '\n'; 'r' -> '\r'; 'u' -> '\u001F'; else -> e }) }
        return b.toString()
    }

    fun write(all: Map<String, Map<String, Any?>>): String = HEAD + "\n" + all.entries.joinToString("") { (file, values) ->
        values.entries.sortedBy { it.key }.mapNotNull { (k, v) ->
            val (type, text) = when (v) {
                is Boolean -> "b" to "$v"; is Int -> "i" to "$v"; is Long -> "l" to "$v"; is Float -> "f" to "$v"; is String -> "s" to esc(v)
                is Set<*> -> "t" to v.joinToString("\u001F") { esc(it.toString()) }
                else -> return@mapNotNull null
            }
            "$file\t${esc(k)}\t$type\t$text\n"
        }.joinToString("")
    }

    /** Null when this is no backup. Damaged lines and [files] nobody knows are left out. */
    fun read(text: String, files: Set<String>): Map<String, Map<String, Any>>? {
        val lines = text.removePrefix("\uFEFF").lineSequence().map { it.trimEnd('\r') }.iterator()
        if (!lines.hasNext() || lines.next() != HEAD) return null
        val all = HashMap<String, HashMap<String, Any>>()
        for (l in lines) {
            val p = l.split('\t')
            if (p.size != 4 || p[0] !in files) continue
            val v: Any? = when (p[2]) {
                "b" -> p[3].toBooleanStrictOrNull(); "i" -> p[3].toIntOrNull(); "l" -> p[3].toLongOrNull(); "f" -> p[3].toFloatOrNull()?.takeIf { it.isFinite() }; "s" -> raw(p[3])
                "t" -> if (p[3].isEmpty()) emptySet<String>() else p[3].split('\u001F').map(::raw).toSet()
                else -> null
            }
            if (v != null) all.getOrPut(p[0]) { HashMap() }[raw(p[1])] = v
        }
        return all
    }
}

/** Passwords, keys and the parental PIN are never part of a backup. */
internal object Backup {
    val files = listOf("aidx_settings", "aidx_favourites", "aidx_bookmarks", "aidx_watched", "aidx_recent", Marks.DELAYS, Playlists.FILE)
    /** Figures and lessons of this phone, permissions that do not travel, and switches a file must not turn on by itself. */
    private val stays = setOf("plays", "brain", "experience", "costs2", "mix2", "chip", "subtitleFolders", "remote")

    /** Obsolete app-only theme choices never override the system or travel in a backup. */
    internal fun transferable(file: String, key: String) = key !in stays && !(file == "aidx_settings" && key == "shade")

    fun write(context: Context): String = BackupText.write(files.associateWith { f -> context.getSharedPreferences(f, Context.MODE_PRIVATE).all.filterKeys { transferable(f, it) } })

    fun restore(context: Context, text: String): Boolean {
        val all = BackupText.read(text, files.toSet()) ?: return false
        for ((file, values) in all) {
            val prefs = context.getSharedPreferences(file, Context.MODE_PRIVATE)
            val now = prefs.all
            prefs.edit().apply {
                for ((k, v) in values) if (transferable(file, k) && (now[k] == null || kind(now[k]) == kind(v))) put(k, v)
            }.apply()
        }
        return true
    }
    private fun kind(v: Any?) = if (v is Set<*>) "set" else v?.javaClass?.simpleName
    @Suppress("UNCHECKED_CAST")
    private fun SharedPreferences.Editor.put(k: String, v: Any) { when (v) { is Boolean -> putBoolean(k, v); is Int -> putInt(k, v); is Long -> putLong(k, v); is Float -> putFloat(k, v); is String -> putString(k, v); is Set<*> -> putStringSet(k, v as Set<String>) } }
}

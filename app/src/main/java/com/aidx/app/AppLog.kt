package com.aidx.app

import android.util.Log

/** The last playbacks, one line of figures each, newest last. */
internal object PlayBook {
    private const val MOST = 12
    fun add(book: String, id: Long, line: String): String =
        (book.lines().filter { it.isNotEmpty() && !it.startsWith("$id ") } + "$id ${line.replace('\n', ' ')}").takeLast(MOST).joinToString("\n")
}

/** Short technical events for Logcat. File names are never written. */
internal object AppLog {
    /** Repeats what happened lately, because Logcat forgets within minutes. */
    fun repeat(book: String) = book.lines().filter { it.isNotEmpty() }.forEach { add("lastplay", it) }

    fun add(tag: String, message: String) {
        Log.d("AIDX-" + tag.take(12), message.replace(Regex("(?i)(content|file|https?)://\\S+"), "[URI]").replace('\n', ' ').take(1000))
    }
}

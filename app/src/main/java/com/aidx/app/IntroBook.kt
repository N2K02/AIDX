package com.aidx.app

/** Openings found so far: video to its opening, or an empty one when a search found nothing. */
internal object IntroBook {
    const val LIMIT = 400
    fun find(book: String, key: String, nativeEnabled:Boolean = true): LongRange? {
        if (nativeEnabled) IntroBookNative.lookup(book, key)?.let { result ->
            return if (result.isEmpty()) null else result[0]..result[1]
        }
        return findManaged(book, key)
    }

    private fun findManaged(book: String, key: String): LongRange? = book.lineSequence().map { it.split('\t') }.firstOrNull { it.size == 3 && it[0] == key }?.let { f ->
        val a = f[1].toLongOrNull(); val b = f[2].toLongOrNull()
        if (a != null && b != null) a..b else null
    }
    fun add(book: String, key: String, range: LongRange?): String =
        (book.lineSequence().filter { it.isNotEmpty() && it.substringBefore('\t') != key }.toList() + "$key\t${range?.first ?: 0}\t${range?.last ?: -1}").takeLast(LIMIT).joinToString("\n")
    /** The place to jump to while the opening plays, or null. */
    fun skipTo(range: LongRange?, positionMs: Long): Long? = range?.takeIf { !it.isEmpty() && positionMs >= it.first && positionMs < it.last - 3_000 }?.last
}

/** Only local record lookup; persisted representation and all playback effects remain Kotlin. */
internal object IntroBookNative {
    @JvmStatic private external fun findNative(book: String, key: String): LongArray?
    private val ready by lazy {
        try {
            System.loadLibrary("aidx")
            findNative("a\t-2\t9", "a")?.contentEquals(longArrayOf(-2L,9L)) == true
        } catch (_: LinkageError) { false } catch (_: SecurityException) { false }
    }

    /** Null requests Kotlin fallback, empty is a verified absent/malformed record. */
    fun lookup(book: String, key: String): LongArray? {
        if (book.length > 131072 || key.length > 4096 || !ready) return null
        val result = try { findNative(book, key) } catch (_: LinkageError) { return null }
            catch (_: SecurityException) { return null }
        return result?.takeIf { it.size == 0 || it.size == 2 }
    }
}

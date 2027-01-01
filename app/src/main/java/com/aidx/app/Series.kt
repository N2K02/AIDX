package com.aidx.app

/** Reads series, season and episode from file names and keeps the episodes in order. Free of Android. */
internal data class Episode(val show: String, val season: Int, val number: Int) {
    val key: String get() = show.lowercase().filter { it.isLetterOrDigit() }
    val label: String get() = "S$season E$number"
}

internal data class Series(val show: String, val episodes: List<Pair<Episode, LibraryVideo>>) {
    val seasons: List<Int> get() = episodes.map { it.first.season }.distinct()
}

internal object SeriesRules {
    private val patterns = listOf(
        Regex("""^(.*?)[\s._\-\[(]*(?<![a-z0-9])s(\d{1,2})[\s._-]*e(?:p)?(\d{1,3})(?!\d).*""", RegexOption.IGNORE_CASE),
        Regex("""^(.*?)[\s._\-\[(]+(\d{1,2})x(\d{2,3})(?!\d).*""", RegexOption.IGNORE_CASE),
        Regex("""^(.*?)[\s._\-\[(]*(?<![a-z0-9])season[\s._-]*(\d{1,2})[\s._-]*(?:episode|ep|e)[\s._-]*(\d{1,3})(?!\d).*""", RegexOption.IGNORE_CASE),
    )
    private val single = listOf(
        Regex("""^(.*?)[\s._\-\[(]*(?<![a-z0-9])(?:episode|ep)[\s._-]*(\d{1,3})(?!\d).*""", RegexOption.IGNORE_CASE),
        Regex("""^(?:\[[^]]*])?\s*(.+?)\s+-\s+(\d{2,3})(?:v\d)?(?=[\s.\[(]|$).*"""),
    )

    /** Null for a film. */
    fun parse(name: String): Episode? {
        val n = if (VideoFiles.isVideo(name)) name.substringBeforeLast('.') else name
        for (p in patterns) p.matchEntire(n)?.let { m -> return Episode(clean(m.groupValues[1]), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }
        for (p in single) p.matchEntire(n)?.let { m -> return Episode(clean(m.groupValues[1]), 1, m.groupValues[2].toInt()) }
        return null
    }

    private fun clean(s: String) = s.replace(Regex("""\[[^]]*]"""), " ").replace(Regex("[._]+"), " ").replace(Regex("\\s+"), " ").trim(' ', '-', '(', '[').ifEmpty { "Series" }

    /** Shows with at least two different episodes, by name. The same episode twice counts once in the order, but both stay listed. */
    fun group(all: List<LibraryVideo>): List<Series> = all.mapNotNull { v -> parse(v.title)?.let { it to v } }
        .groupBy { (e, v) -> if (e.show == "Series") e.key + v.folder else e.key }.values
        .filter { list -> list.map { it.first.season to it.first.number }.distinct().size >= 2 }
        .map { list -> Series(list.first().first.show, list.sortedWith(compareBy({ it.first.season }, { it.first.number }, { it.second.title }))) }
        .sortedBy { it.show.lowercase() }

    /** The series a video belongs to. */
    fun of(all: List<Series>, uri: String): Series? = all.firstOrNull { s -> s.episodes.any { it.second.uri == uri } }

    /** What to watch now: the started episode, otherwise the one after the last watched, otherwise the first. Null when all are seen. */
    fun next(s: Series, watched: Set<String>, recent: List<RecentVideo>): LibraryVideo? {
        if(s.episodes.size in 1..4096&&recent.size<=4096){
            val list=s.episodes.map{it.second}
            val rank=HashMap<String,Int>()
            for((i,item) in recent.withIndex())if(item.positionMs>0&&item.uri !in watched)rank.putIfAbsent(item.uri,i)
            val mask=IntArray(list.size){if(list[it].uri in watched)1 else 0}
            val ranks=IntArray(list.size){rank[list[it].uri]?:-1}
            LocalMediaNative.next(mask,ranks)?.let{return list.getOrNull(it)}
        }
        return nextReference(s,watched,recent)
    }

    internal fun nextReference(s:Series,watched:Set<String>,recent:List<RecentVideo>):LibraryVideo? {
        val list = s.episodes.map { it.second }
        recent.firstOrNull { r -> r.uri !in watched && r.positionMs > 0 && list.any { it.uri == r.uri } }?.let { r -> return list.first { it.uri == r.uri } }
        val last = list.indexOfLast { it.uri in watched }
        return list.drop(last + 1).firstOrNull { it.uri !in watched } ?: list.firstOrNull { it.uri !in watched }
    }

    /** Neighbours whose opening is probably the same: same show and season in the playing list. */
    fun neighbours(titles: List<String>, index: Int): List<Int> {
        val e = titles.getOrNull(index)?.let(::parse) ?: return emptyList()
        return listOf(index + 1, index - 1, index + 2, index - 2).filter { i -> titles.getOrNull(i)?.let(::parse)?.let { it.key == e.key && it.season == e.season && it.number != e.number } == true }
    }

    /** Credits count as seen. */
    fun seen(positionMs: Long, durationMs: Long) = durationMs > 60_000 && positionMs >= durationMs - maxOf(20_000L, durationMs / 20)
}

/** Openings found so far: video to its opening, or an empty one when a search found nothing. */
internal object IntroBook {
    const val LIMIT = 400
    fun find(book: String, key: String): LongRange? = book.lineSequence().map { it.split('\t') }.firstOrNull { it.size == 3 && it[0] == key }?.let { f ->
        val a = f[1].toLongOrNull(); val b = f[2].toLongOrNull()
        if (a != null && b != null) a..b else null
    }
    fun add(book: String, key: String, range: LongRange?): String =
        (book.lineSequence().filter { it.isNotEmpty() && it.substringBefore('\t') != key }.toList() + "$key\t${range?.first ?: 0}\t${range?.last ?: -1}").takeLast(LIMIT).joinToString("\n")
    /** The place to jump to while the opening plays, or null. */
    fun skipTo(range: LongRange?, positionMs: Long): Long? = range?.takeIf { !it.isEmpty() && positionMs >= it.first && positionMs < it.last - 3_000 }?.last
}

/** A short, stable name for files that belong to a video. */
internal fun videoKey(uri: String): String = java.security.MessageDigest.getInstance("SHA-256").digest(uri.toByteArray()).take(10).joinToString("") { "%02x".format(it) }

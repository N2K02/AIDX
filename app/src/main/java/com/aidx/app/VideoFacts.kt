package com.aidx.app

/** What is inside a video file. Zero and empty mean not known. */
internal data class VideoFacts(
    val title: String, val place: String = "", val bytes: Long = 0, val durationMs: Long = 0, val addedSec: Long = 0, val container: String = "",
    val width: Int = 0, val height: Int = 0, val turned: Boolean = false, val videoMime: String = "", val fps: Float = 0f, val transfer: Int = 0,
    val sounds: List<Sound> = emptyList(), val subtitles: Int = 0,
) {
    data class Sound(val mime: String, val channels: Int, val rate: Int, val language: String = "")
}

internal enum class VideoAction(val label: String) {
    PLAY("Play"), START("Play from the beginning"), LISTEN("Play only the sound"), SELECT("Select several"), PLAYLIST("Add to playlist"), UNLIST("Remove from this playlist"), FAVOURITE("Add to favourites"), WATCHED("Mark as watched"), DETAILS("Details"), SHARE("Share"),
    OTHER_APP("Open with another app"), RENAME("Rename"), PRIVATE("Move to private folder"), FORGET("Remove from recent"), BIN("Move to bin"),
}

/** Rules for the menu of a video and for its details, free of Android so they can be tested directly. */
internal object VideoMenuRules {
    /** [stored]: a video in the phone's own library, which Android lets AIDX change after asking the user. */
    fun actions(uri: String, stored: Boolean, recent: Boolean, started: Boolean, sdk: Int, music: Boolean = false, listed: Boolean = false, selectable: Boolean = false): List<VideoAction> {
        val phone = uri.startsWith("content:")
        val link = uri.startsWith("http", true) || uri.startsWith("rtsp", true)
        return VideoAction.entries.filter {
            when (it) {
                VideoAction.PLAY, VideoAction.DETAILS, VideoAction.PLAYLIST -> true
                VideoAction.WATCHED, VideoAction.LISTEN -> !music
                VideoAction.SELECT -> selectable
                VideoAction.UNLIST -> listed
                VideoAction.START -> started
                VideoAction.FAVOURITE -> stored
                VideoAction.SHARE, VideoAction.OTHER_APP -> phone || link // addresses in the home network mean nothing to others and may hold a password
                VideoAction.RENAME, VideoAction.PRIVATE -> stored && !music && sdk >= 30
                VideoAction.BIN -> stored && sdk >= 30
                VideoAction.FORGET -> recent
            }
        }
    }
    fun label(a: VideoAction, favourite: Boolean, watched: Boolean) = when {
        a == VideoAction.FAVOURITE && favourite -> "Remove from favourites"
        a == VideoAction.WATCHED && watched -> "Mark as not watched"
        else -> a.label
    }

    /** The new file name with the old ending, or null when the phone would not accept it. */
    fun rename(old: String, typed: String): String? {
        val end = old.substringAfterLast('.', "").takeIf { it.length in 2..4 && VideoFiles.isVideo(old) }
        var name = typed.trim().trimStart('.')
        if (end != null) name = name.removeSuffix(".$end").trimEnd(' ', '.')
        if (name.isEmpty() || name.any { it in "/\\:*?\"<>|" || it.code < 32 } || name.toByteArray().size > 200) return null
        return if (end == null) name else "$name.$end"
    }
    /** What the field shows: the name without its ending. */
    fun stem(title: String) = if (VideoFiles.isVideo(title)) title.substringBeforeLast('.') else title

    fun codec(mime: String) = when (mime.lowercase()) {
        "" -> ""
        "video/avc" -> "H.264"; "video/hevc" -> "H.265"; "video/av01" -> "AV1"; "video/x-vnd.on2.vp9" -> "VP9"; "video/x-vnd.on2.vp8" -> "VP8"
        "video/mp4v-es" -> "MPEG-4"; "video/mpeg2" -> "MPEG-2"; "video/3gpp" -> "H.263"; "video/dolby-vision" -> "Dolby Vision"
        "audio/mp4a-latm" -> "AAC"; "audio/mpeg" -> "MP3"; "audio/ac3" -> "Dolby Digital"; "audio/eac3", "audio/eac3-joc" -> "Dolby Digital Plus"; "audio/opus" -> "Opus"
        "audio/vorbis" -> "Vorbis"; "audio/flac" -> "FLAC"; "audio/raw" -> "PCM"; "audio/true-hd" -> "Dolby TrueHD"; "audio/3gpp", "audio/amr-wb" -> "AMR"
        else -> if (mime.contains("dts", true)) "DTS" else mime.substringAfter('/').uppercase()
    }
    fun channels(n: Int) = when (n) { 0 -> ""; 1 -> "mono"; 2 -> "stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> "$n channels" }
    fun size(bytes: Long) = if (bytes >= 1_000_000_000) "%.2f GB".format(java.util.Locale.ROOT, bytes / 1e9) else "%.1f MB".format(java.util.Locale.ROOT, bytes / 1e6)

    private fun short(x: Float) = "%.2f".format(java.util.Locale.ROOT, x).trimEnd('0').trimEnd('.')

    fun rows(f: VideoFacts, date: (Long) -> String): List<Pair<String, String>> = buildList {
        fun row(name: String, vararg parts: String) { val t = parts.filter { it.isNotEmpty() }.joinToString(" · "); if (t.isNotEmpty()) add(name to t) }
        row("Name", f.title)
        row("Place", f.place)
        row("Length", if (f.durationMs > 0) TimeText.clock(f.durationMs) else "")
        row("Size", if (f.bytes > 0) size(f.bytes) else "", if (f.bytes > 0 && f.durationMs > 0) "%.1f Mbit/s".format(java.util.Locale.ROOT, f.bytes * 8.0 / 1000 / f.durationMs) else "")
        val (w, h) = if (f.turned) f.height to f.width else f.width to f.height
        row("Picture", if (w > 0 && h > 0) "$w × $h" else "", codec(f.videoMime), if (f.fps > 0) "${short(f.fps)} per second" else "", when (f.transfer) { 6 -> "HDR10"; 7 -> "HLG"; else -> "" })
        f.sounds.forEachIndexed { i, s -> row(if (f.sounds.size == 1) "Sound" else "Sound ${i + 1}", codec(s.mime), channels(s.channels), if (s.rate > 0) "${short(s.rate / 1000f)} kHz" else "", s.language) }
        if (f.sounds.isEmpty() && f.videoMime.isNotEmpty()) row("Sound", "none")
        if (f.subtitles > 0) row("Subtitles", if (f.subtitles == 1) "1 track" else "${f.subtitles} tracks")
        row("File type", f.container)
        row("Added", if (f.addedSec > 0) date(f.addedSec) else "")
    }
}

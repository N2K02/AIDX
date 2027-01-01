@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.aidx.engine.Utf8Native
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** Letters and names of subtitle files, free of Android so they can be tested directly. */
internal object SubtitleLetters {
    val choices = listOf("" to "Automatic", "windows-1252" to "Western", "windows-1250" to "Central European", "windows-1251" to "Cyrillic", "windows-1253" to "Greek", "windows-1254" to "Turkish",
        "windows-1255" to "Hebrew", "windows-1256" to "Arabic", "windows-1257" to "Baltic", "windows-1258" to "Vietnamese", "GB18030" to "Chinese", "Big5" to "Chinese (traditional)", "Shift_JIS" to "Japanese", "EUC-KR" to "Korean", "TIS-620" to "Thai")

    /** What may stand behind the video's name: languages and kinds of subtitles. */
    private val known: Set<String> by lazy { java.util.Locale.getISOLanguages().flatMap { l -> listOf(l, runCatching { java.util.Locale.forLanguageTag(l).isO3Language }.getOrDefault(l)) }.toSet() +
        setOf("ger", "fre", "dut", "chi", "cze", "gre", "per", "rum", "slo", "english", "french", "german", "spanish", "italian", "portuguese", "forced", "sdh", "cc", "full", "sub", "subs", "subtitle", "subtitles") }

    private fun guess(language: String) = when (language) {
        "ru", "uk", "bg", "sr", "mk", "be" -> "windows-1251"
        "pl", "cs", "sk", "hu", "sl", "hr", "ro", "bs" -> "windows-1250"
        "el" -> "windows-1253"; "tr", "az" -> "windows-1254"; "he", "iw" -> "windows-1255"; "ar", "fa", "ur" -> "windows-1256"
        "lt", "lv", "et" -> "windows-1257"; "vi" -> "windows-1258"; "zh" -> "GB18030"; "ja" -> "Shift_JIS"; "ko" -> "EUC-KR"; "th" -> "TIS-620"
        else -> "windows-1252"
    }

    /** Files that are UTF-8 or say what they are need no guessing, whatever was [chosen]. */
    fun decode(bytes: ByteArray, chosen: String, language: String): String {
        fun starts(vararg b: Int) = bytes.size >= b.size && b.indices.all { bytes[it] == b[it].toByte() }
        if (starts(0xEF, 0xBB, 0xBF)) return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        if (starts(0xFF, 0xFE)) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        if (starts(0xFE, 0xFF)) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        when (Utf8Native.classify(bytes)) {
            Utf8Native.Kind.ASCII -> return String(bytes, Charsets.ISO_8859_1)
            Utf8Native.Kind.UNICODE -> return String(bytes, Charsets.UTF_8)
            Utf8Native.Kind.INVALID -> Unit // strict UTF-8 invalid; retain the user's legacy decoder
            null -> runCatching { Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString() }.onSuccess { return it }
        }
        val set = runCatching { Charset.forName(chosen.ifEmpty { guess(language) }) }.getOrDefault(Charsets.ISO_8859_1)
        return String(bytes, set)
    }

    fun verifyNative(): Boolean {
        val fixture = ("A".repeat(32767) + "🧪 café").toByteArray(Charsets.UTF_8)
        return Utf8Native.classify("Plain captions".toByteArray()) == Utf8Native.Kind.ASCII &&
            decode("Plain captions".toByteArray(), "windows-1252", "en") == "Plain captions" &&
            Utf8Native.classify(fixture) == Utf8Native.Kind.UNICODE &&
            decode(fixture, "windows-1252", "en") == String(fixture, Charsets.UTF_8) &&
            Utf8Native.valid(byteArrayOf(0xE9.toByte())) == false &&
            decode(byteArrayOf(0xE9.toByte()), "windows-1252", "en") == "é" &&
            Utf8Native.valid(byteArrayOf(0xF0.toByte(), 0x9F.toByte())) == false
    }

    /** The subtitle file that belongs to [video]: the same name, or the same name with a language behind it. The first of [languages] wins. */
    fun match(video: String, files: List<String>, languages: List<String>): String? {
        val stem = (if (VideoFiles.isVideo(video)) video.substringBeforeLast('.') else video).lowercase()
        if (stem.isEmpty()) return null
        return files.filter { SubtitleFiles.mimeOf(it) != null && !it.endsWith(".xml", true) }.mapNotNull { f ->
            val name = f.substringBeforeLast('.').lowercase()
            val rest = when { name == stem -> ""; name.startsWith("$stem.") || name.startsWith("${stem}_") || name.startsWith("$stem-") -> name.substring(stem.length + 1); else -> return@mapNotNull null }
            val spoken = rest.split('.', '-', '_', ' ').firstOrNull().orEmpty()
            val place = languages.indexOfFirst { it == spoken || (spoken.length == 3 && runCatching { java.util.Locale.forLanguageTag(it).isO3Language }.getOrNull() == spoken) }
            // "Film-2.srt" belongs to the second film, not to "Film.mkv".
            if (rest.isNotEmpty() && place < 0 && spoken !in known) return@mapNotNull null
            f to if (rest.isEmpty()) 50 else if (place >= 0) place else 100
        }.minByOrNull { it.second }?.first
    }
}

/** Finds subtitle files next to videos and reads any subtitle file with the right letters. */
internal class SubtitleFinder(private val context: Context, private val settings: AppSettings) {
    private val languages: List<String> get() {
        val l = context.resources.configuration.locales
        return listOf(settings.textLanguage).filter { it.isNotEmpty() } + (0 until l.size()).map { l[it].language } + "en"
    }

    /** A copy AIDX can show: UTF-8, in the cache. Call from a background thread. */
    fun prepare(uri: Uri, name: String, sources: DataSource.Factory): Pair<Uri, String>? {
        val mime = SubtitleFiles.mimeOf(name) ?: return null
        val source = sources.createDataSource()
        val bytes = try {
            source.open(DataSpec(uri))
            val out = java.io.ByteArrayOutputStream(); val b = ByteArray(32 * 1024)
            while (out.size() < MOST) { val n = source.read(b, 0, b.size); if (n < 0) break; out.write(b, 0, n) }
            out.toByteArray()
        } finally { source.close() }
        if (bytes.size >= MOST) return uri to mime // no subtitle text is that long; leave it to the player
        val dir = java.io.File(context.cacheDir, "subtitles").apply { mkdirs() }
        dir.listFiles().orEmpty().filter { it.lastModified() < System.currentTimeMillis() - 86_400_000 }.forEach { it.delete() }
        val file = java.io.File(dir, "%08x.%s".format((uri.toString() + settings.textLetters).hashCode(), name.substringAfterLast('.').lowercase()))
        file.writeText(SubtitleLetters.decode(bytes, settings.textLetters, languages.first()))
        return Uri.fromFile(file) to mime
    }

    /** Looks beside a video on a share, and in the folders the user named for videos on the phone. */
    fun near(uri: String, title: String, sources: DataSource.Factory): Pair<Uri, String>? {
        SmbPath.parse(uri)?.let { p ->
            val store = SmbStore(context)
            val server = store.find(p.host, p.share, p.user) ?: return null
            val folder = SmbPath.parent(p.path.replace('\\', '/'))
            val names = SmbLink.connect(server, store.password(server)).use { it.names(folder) }
            val name = SubtitleLetters.match(p.path.substringAfterLast('\\'), names, languages) ?: return null
            return prepare(Uri.parse(SmbPath.uri(server, SmbPath.join(folder, name))), name, sources)
        }
        if (!uri.startsWith("content:")) return null
        val files = HashMap<String, Uri>()
        for (tree in settings.subtitleFolders) runCatching { walk(Uri.parse(tree), DocumentsContract.getTreeDocumentId(Uri.parse(tree)), 0, files) }
        val name = SubtitleLetters.match(title, files.keys.toList(), languages) ?: return null
        return prepare(files.getValue(name), name, sources)
    }

    private fun walk(tree: Uri, folder: String, depth: Int, into: HashMap<String, Uri>) {
        val deeper = ArrayList<String>()
        context.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, folder),
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
            while (c.moveToNext() && into.size < 5000) {
                val id = c.getString(0); val name = c.getString(1) ?: continue
                if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) deeper += id
                else if (SubtitleFiles.mimeOf(name) != null) into.putIfAbsent(name, DocumentsContract.buildDocumentUriUsingTree(tree, id))
            }
        }
        if (depth < 3) deeper.forEach { walk(tree, it, depth + 1, into) }
    }

    private companion object { const val MOST = 5_000_000 }
}

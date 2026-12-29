@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import java.util.concurrent.Executors

/** The shelves of music shown in the car, free of Android so they can be tested directly. */
internal object MusicShelves {
    const val ROOT = "root"; const val SONGS = "songs"; const val ALBUMS = "albums"; const val LISTS = "lists"
    data class Shelf(val id: String, val title: String, val song: Song? = null)

    fun open(id: String, songs: List<Song>, lists: Map<String, List<String>>): List<Shelf>? = when {
        id == ROOT -> listOf(Shelf(SONGS, "Songs"), Shelf(ALBUMS, "Albums")) + if (lists.isEmpty()) emptyList() else listOf(Shelf(LISTS, "Playlists"))
        id == SONGS -> songs.sortedBy { it.title.lowercase() }.map { Shelf("$SONGS|${it.uri}", it.title, it) }
        id == ALBUMS -> songs.map { it.album }.distinct().sortedBy { it.lowercase() }.map { Shelf("album:$it", it) }
        id.startsWith("album:") -> songs.filter { it.album == id.substring(6) }.sortedWith(compareBy({ it.number }, { it.title.lowercase() })).map { Shelf("$id|${it.uri}", it.title, it) }
        id == LISTS -> lists.keys.sorted().map { Shelf("list:$it", it) }
        id.startsWith("list:") -> lists[id.substring(5)]?.let { l -> val by = songs.associateBy { it.uri }; l.mapNotNull(by::get) }?.map { Shelf("$id|${it.uri}", it.title, it) }
        else -> null
    }?.take(1000)

    /** A chosen song brings the rest of its shelf along: all songs and the place to start. */
    fun queue(id: String, songs: List<Song>, lists: Map<String, List<String>>): Pair<List<Song>, Int>? {
        val shelf = id.substringBeforeLast('|', "").ifEmpty { return null }
        val all = open(shelf, songs, lists)?.mapNotNull { s -> s.song?.let { s.id to it } } ?: return null
        val at = all.indexOfFirst { it.first == id }
        return if (at < 0) null else all.map { it.second } to at
    }
    fun search(words: String, songs: List<Song>): List<Song> { val w = words.lowercase().split(' ').filter { it.isNotBlank() }; return songs.filter { s -> w.all { it in "${s.title} ${s.artist} ${s.album}".lowercase() } } }
}

/** Music on the phone for Android Auto. It has a player of its own, so a video on the phone is not disturbed until music starts. */
class MusicService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null
    private val work = MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor())
    @Volatile private var loaded: Pair<Long, List<Song>> = 0L to emptyList()

    /** Music changes rarely; a minute is short enough. */
    private fun songs(): List<Song> {
        val now = android.os.SystemClock.elapsedRealtime()
        if (loaded.second.isEmpty() || now - loaded.first > 60_000) loaded = now to runCatching { MusicLibrary(this).load() }.getOrDefault(emptyList())
        return loaded.second
    }
    private fun lists(): Map<String, List<String>> = Playlists(this).let { p -> p.names().associateWith { n -> p.items(n).map { it.uri } } }.filterValues { l -> l.any { it.startsWith("content://media/external/audio") } }

    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(DefaultMediaNotificationProvider.Builder(this).setNotificationId(1002).build().apply { setSmallIcon(com.aidx.app.R.drawable.ic_stat_app) })
        val player = ExoPlayer.Builder(this).build().apply {
            setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            setHandleAudioBecomingNoisy(true)
            setWakeMode(C.WAKE_MODE_LOCAL)
        }
        session = MediaLibrarySession.Builder(this, player, callback).setId("music").build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session
    override fun onDestroy() { session?.run { player.release(); release() }; session = null; work.shutdownNow(); super.onDestroy() }

    private fun item(s: MusicShelves.Shelf): MediaItem = s.song?.let { song(it, s.id) } ?: MediaItem.Builder().setMediaId(s.id).setMediaMetadata(
        MediaMetadata.Builder().setTitle(s.title).setIsBrowsable(true).setIsPlayable(false).setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build()).build()
    private fun song(s: Song, id: String): MediaItem = MediaItem.Builder().setMediaId(id).setUri(s.uri).setMediaMetadata(
        MediaMetadata.Builder().setTitle(s.title).setArtist(s.artist).setAlbumTitle(s.album).setIsBrowsable(false).setIsPlayable(true).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).build()).build()

    private val callback = object : MediaLibrarySession.Callback {
        /** The list of songs is only for the car, for Android itself and for AIDX. */
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult =
            if (controller.packageName == packageName || controller.isTrusted || session.isAutoCompanionController(controller) || session.isAutomotiveController(controller) || session.isMediaNotificationController(controller)) super.onConnect(session, controller)
            else MediaSession.ConnectionResult.reject()

        override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(item(MusicShelves.Shelf(MusicShelves.ROOT, "AIDX")), params))

        override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int, params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
            work.submit<LibraryResult<ImmutableList<MediaItem>>> {
                val all = MusicShelves.open(parentId, songs(), lists()) ?: return@submit LibraryResult.ofError(androidx.media3.session.SessionError.ERROR_BAD_VALUE)
                LibraryResult.ofItemList(all.drop((page.toLong() * pageSize).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()).take(pageSize).map(::item), params)
            }

        override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> = work.submit<LibraryResult<MediaItem>> {
            val q = MusicShelves.queue(mediaId, songs(), lists())
            if (q == null) LibraryResult.ofError(androidx.media3.session.SessionError.ERROR_BAD_VALUE) else LibraryResult.ofItem(song(q.first[q.second], mediaId), null)
        }

        override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?): ListenableFuture<LibraryResult<Void>> = work.submit<LibraryResult<Void>> {
            session.notifySearchResultChanged(browser, query, MusicShelves.search(query, songs()).size.coerceAtMost(200), params)
            LibraryResult.ofVoid(params)
        }
        override fun onGetSearchResult(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
            work.submit<LibraryResult<ImmutableList<MediaItem>>> {
                LibraryResult.ofItemList(MusicShelves.search(query, songs()).take(200).drop((page.toLong() * pageSize).coerceAtMost(200).toInt()).take(pageSize).map { song(it, "${MusicShelves.SONGS}|${it.uri}") }, params)
            }

        override fun onSetMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
            work.submit<MediaSession.MediaItemsWithStartPosition> {
                val one = mediaItems.singleOrNull()
                val words = one?.requestMetadata?.searchQuery
                val (list, at) = one?.let { MusicShelves.queue(it.mediaId, songs(), lists()) }
                    ?: (if (words != null) MusicShelves.search(words, songs()).ifEmpty { songs() } to 0 else mediaItems.mapNotNull { m -> songs().firstOrNull { it.uri == m.mediaId.substringAfterLast('|') } } to startIndex.coerceAtLeast(0))
                MediaSession.MediaItemsWithStartPosition(list.map { song(it, "${MusicShelves.SONGS}|${it.uri}") }, at.coerceIn(0, (list.size - 1).coerceAtLeast(0)), if (one != null) C.TIME_UNSET else startPositionMs)
            }

        override fun onAddMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>): ListenableFuture<MutableList<MediaItem>> =
            work.submit<MutableList<MediaItem>> { mediaItems.mapNotNull { m -> songs().firstOrNull { it.uri == m.mediaId.substringAfterLast('|') }?.let { song(it, m.mediaId) } }.toMutableList() }
    }
}

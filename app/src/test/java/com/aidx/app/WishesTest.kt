package com.aidx.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WishesTest {
    @Test fun screenFollowsTheWish() {
        assertNull(TurnRules.wide(Turn.PHONE, 1920, 1080, 1f))
        assertEquals(true, TurnRules.wide(Turn.VIDEO, 1920, 1080, 1f)); assertEquals(false, TurnRules.wide(Turn.VIDEO, 1080, 1920, 1f))
        assertEquals("pixels need not be square", true, TurnRules.wide(Turn.VIDEO, 700, 720, 1.5f))
        assertNull(TurnRules.wide(Turn.VIDEO, 0, 0, 1f)); assertEquals(true, TurnRules.wide(Turn.WIDE, 0, 0, 1f)); assertEquals(false, TurnRules.wide(Turn.TALL, 1920, 1080, 1f))
    }
    @Test fun mobileDataIsAskedForOnlyWhereItCosts() {
        assertTrue(MobileData.ask(true, "https://a.org/x.mp4", true, false))
        for (free in listOf("content://media/external/video/1", "http://192.168.1.5/x.mp4", "http://nas.local/x", "smb://nas/a/b.mkv")) assertFalse(free, MobileData.ask(true, free, true, false))
        assertFalse(MobileData.ask(false, "https://a.org/x.mp4", true, false)); assertFalse(MobileData.ask(true, "https://a.org/x.mp4", false, false)); assertFalse(MobileData.ask(true, "https://a.org/x.mp4", true, true))
        assertTrue("a name only looks like home", MobileData.ask(true, "https://10.evil.example/x.mp4", true, false))
    }
    @Test fun subtitleLookSurvivesSavingAndNonsense() {
        val s = SubtitleStyle(2, 1, 1, true)
        assertEquals(s, SubtitleStyle.load(s.save())); assertTrue(s.chosen); assertFalse(SubtitleStyle().chosen)
        for (bad in listOf("", "9,0,0,0", "1,2", "a,b,c,d", "-1,0,0,0")) assertEquals(bad, SubtitleStyle(), SubtitleStyle.load(bad))
    }
    @Test fun ownEqualizer() {
        assertEquals(listOf(0, -30, 150), Bands.load("0,-30,900", 3)); assertEquals("another phone has other bands", listOf(0, 0, 0, 0, 0), Bands.load("1,2,3", 5))
        assertEquals(listOf(5, 6), Bands.load(Bands.save(listOf(5, 6)), 2)); assertEquals("60 Hz", Bands.name(60)); assertEquals("4 kHz", Bands.name(3600))
    }
    @Test fun volumeGoesOnIntoTheBoost() {
        assertEquals(1f, GestureRules.level(.9f, -500f, 1000), 0f); assertEquals(1.6f, GestureRules.level(.9f, -490f, 1000, 2f), .01f); assertEquals(2f, GestureRules.level(.9f, -5000f, 1000, 2f), 0f)
    }
    @Test fun goingLouderTakesASecondSwipe() {
        assertEquals(1f, GestureRules.loudest(.9f, true), 0f); assertEquals(2f, GestureRules.loudest(1f, true), 0f); assertEquals(2f, GestureRules.loudest(1.4f, true), 0f); assertEquals(1f, GestureRules.loudest(1f, false), 0f)
    }
    @Test fun onlyTheOwnerClearsTheMusicBar() {
        class O : NowPlaying.Owner { override fun toggle() {}; override fun next() {}; override fun end() {}; override fun open() {} }
        val old = O(); val new = O()
        NowPlaying.show(old, "a", true); NowPlaying.show(new, "b", false); NowPlaying.hide(old)
        assertTrue(NowPlaying.owner === new); assertEquals("b", NowPlaying.title); assertFalse(NowPlaying.playing)
        NowPlaying.hide(new); assertNull(NowPlaying.owner)
    }
    @Test fun pinIsStoredSafely() {
        for (bad in listOf("", "123", "123456789", "12a4", "١٢٣٤")) assertFalse(bad, PinRules.valid(bad)); assertTrue(PinRules.valid("0420"))
        val a = PinRules.seal("0420")
        assertFalse(a.contains("0420")); assertTrue(PinRules.opens("0420", a)); assertFalse(PinRules.opens("0421", a)); assertFalse(PinRules.opens("0420", "")); assertFalse("another salt each time", a == PinRules.seal("0420"))
        assertEquals(0, PinRules.waitMs(4)); assertEquals(30_000, PinRules.waitMs(5)); assertEquals(60_000, PinRules.waitMs(6)); assertEquals(PinRules.waitMs(11), PinRules.waitMs(400))
    }
    @Test fun backupComesBackComplete() {
        val all = mapOf("aidx_settings" to mapOf("a" to true, "b" to 3, "c" to 4L, "d" to 1.5f, "e" to "two\nlines\tand \\n", "f" to setOf("x\u001Fy", "z")), "aidx_recent" to mapOf("list" to "u\tt\t1\t2"))
        assertEquals(all, BackupText.read(BackupText.write(all), setOf("aidx_settings", "aidx_recent")))
        assertNull(BackupText.read("something else", setOf("aidx_settings")))
        val foreign = "AIDX backup 1\r\naidx_guard\tpin\ts\tx\r\naidx_settings\tpip\tb\tmaybe\naidx_settings\tn\ti\t7\ngarbage\n"
        assertEquals("unknown files and damaged lines are left out", mapOf("aidx_settings" to mapOf("n" to 7)), BackupText.read(foreign, setOf("aidx_settings")))
        for (secret in listOf("aidx_guard", "aidx_smb", "aidx_subtitles", "aidx_private")) assertFalse(secret, secret in Backup.files)
    }
}

class PlaylistTest {
    @Test fun listsFromTheWeb() {
        val text = "\uFEFF#EXTM3U\r\n#EXTINF:-1 tvg-id=\"a\" group-title=\"News, World\",Channel 1\r\nhttps://a.org/1.m3u8\r\n#EXTVLCOPT:x\r\nclips/two words.mp4\r\n#EXTINF:90.5,Three\r\n/three.mp4\r\nfile:///data/data/com.aidx.app/files/private/x.mp4\r\ncontent://media/1\r\njavascript:alert(1)\r\n"
        val l = M3u.read(text, "https://b.org/lists/tv.m3u")
        assertEquals(listOf("https://a.org/1.m3u8", "https://b.org/lists/clips/two%20words.mp4", "https://b.org/three.mp4"), l.map { it.uri })
        assertEquals("Channel 1", l[0].title); assertEquals("two%20words.mp4", l[1].title); assertEquals(90_500, l[2].durationMs)
        assertEquals("a list from a file has no place to start from", 1, M3u.read(text).size)
    }
    @Test fun ownListsKeepFilesOnThePhone() {
        val l = listOf(RecentVideo("content://media/external/video/media/7", "A, B\n\"C\"", 5, 61_000), RecentVideo("smb://nas/films/x.mkv", "x"))
        assertEquals(listOf("A, B \"C\"", "x"), M3u.read(M3u.write(l), own = true).map { it.title }); assertEquals(l.map { it.uri }, M3u.read(M3u.write(l), own = true).map { it.uri })
        assertTrue(M3u.read("file:///data/x", own = true).isEmpty()); assertTrue("private videos never come in through a list", M3u.read(M3u.write(l)).isEmpty())
    }
    @Test fun streamsAreNoLists() {
        assertTrue(M3u.isStream("#EXTM3U\n#EXT-X-VERSION:3\n")); assertFalse(M3u.isStream("#EXTM3U\n#EXTINF:1,a\nhttp://a/b"))
        assertTrue(M3u.isList("https://a.org/x.M3U8?k=1")); assertFalse(M3u.isList("https://a.org/x.mp4")); assertEquals("tv", M3u.name("https://a.org/tv.m3u?x=/y.m3u")); assertEquals("Playlist", M3u.name(".m3u"))
        assertEquals(M3u.MOST, M3u.read("http://a.org/1\n".repeat(M3u.MOST + 10)).size)
    }
    @Test fun menuOfSongsAndLists() {
        fun menu(uri: String, stored: Boolean, music: Boolean, listed: Boolean) = VideoMenuRules.actions(uri, stored, false, false, 36, music, listed, true)
        val song = menu("content://media/external/audio/media/3", true, true, false)
        assertTrue(VideoAction.PLAYLIST in song && VideoAction.BIN in song && VideoAction.SELECT in song); assertFalse(VideoAction.PRIVATE in song || VideoAction.LISTEN in song || VideoAction.UNLIST in song)
        val video = menu("content://media/external/video/media/3", true, false, true)
        assertTrue(VideoAction.LISTEN in video && VideoAction.UNLIST in video && VideoAction.PRIVATE in video)
        assertTrue(MusicFiles.isMusic("content://media/external/audio/media/3") && MusicFiles.isMusic("smb://n/s/a.FLAC?user=x")); assertFalse(MusicFiles.isMusic("content://media/external/video/media/3") || MusicFiles.isMusic("https://a.org/audio/x.mp4"))
    }
    @Test fun hiddenFolders() {
        val l = listOf("A", "B").map { LibraryVideo("u$it", it, it, 0, 0, 0, 0) }
        assertEquals(listOf("B"), LibraryRules.visible(l, setOf("A")).map { it.title }); assertEquals(l, LibraryRules.visible(l, emptySet()))
    }
    @Test fun shelvesInTheCar() {
        val songs = listOf(Song("u1", "Zed", "x", "One", 2, 0, 0, 0), Song("u2", "abc", "y", "One", 1, 0, 0, 0), Song("u3", "Mid", "x", "Two", 0, 0, 0, 0))
        val lists = mapOf("Trip" to listOf("u3", "gone", "u1"))
        assertEquals(listOf("Songs", "Albums", "Playlists"), MusicShelves.open("root", songs, lists)!!.map { it.title }); assertEquals(2, MusicShelves.open("root", songs, emptyMap())!!.size)
        assertEquals(listOf("abc", "Mid", "Zed"), MusicShelves.open("songs", songs, lists)!!.map { it.title }); assertEquals("in the order of the album", listOf("abc", "Zed"), MusicShelves.open("album:One", songs, lists)!!.map { it.title })
        val (queue, at) = MusicShelves.queue("list:Trip|u1", songs, lists)!!
        assertEquals(listOf("u3", "u1"), queue.map { it.uri }); assertEquals(1, at)
        assertNull(MusicShelves.open("nonsense", songs, lists)); assertNull(MusicShelves.queue("songs|other", songs, lists)); assertNull(MusicShelves.queue("u1", songs, lists))
        assertEquals(listOf("u1"), MusicShelves.search("zed one", songs).map { it.uri })
    }
}

class SubtitleLettersTest {
    @Test fun lettersAreReadRight() {
        val word = "Привет, déjà"
        for (b in listOf(word.toByteArray(), byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + word.toByteArray(), byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + word.toByteArray(Charsets.UTF_16LE), byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + word.toByteArray(Charsets.UTF_16BE)))
            assertEquals(word, SubtitleLetters.decode(b, "windows-1253", "en"))
        assertEquals("Привет", SubtitleLetters.decode("Привет".toByteArray(charset("windows-1251")), "", "ru")); assertEquals("déjà", SubtitleLetters.decode("déjà".toByteArray(charset("windows-1252")), "", "fr"))
        assertEquals("the user's choice counts", "Привет", SubtitleLetters.decode("Привет".toByteArray(charset("windows-1251")), "windows-1251", "en"))
        for ((c, _) in SubtitleLetters.choices) if (c.isNotEmpty()) SubtitleLetters.decode(byteArrayOf(-28, -10), c, "en")
    }
    @Test fun theFileBesideTheVideo() {
        val files = listOf("Film.en.srt", "Film.fr.srt", "Film.srt", "Film 2.srt", "Film.nfo", "Film.xml", "Other.srt")
        assertEquals("Film.fr.srt", SubtitleLetters.match("Film.mkv", files, listOf("fr", "en"))); assertEquals("Film.srt", SubtitleLetters.match("film.MKV", files, listOf("de")))
        assertEquals("Film.eng.ass", SubtitleLetters.match("Film.mkv", listOf("Film.ger.ass", "Film.eng.ass"), listOf("en")))
        assertNull("the second film is another film", SubtitleLetters.match("Film.mkv", listOf("Film-2.srt", "Film_S01E02.srt", "Film.Returns.srt"), listOf("en")))
        for (f in listOf("Film.pt-BR.srt", "Film_sdh.srt", "Film.forced.ass", "Film.ger.srt")) assertEquals(f, SubtitleLetters.match("Film.mkv", listOf(f), listOf("en")))
        assertNull(SubtitleLetters.match("Film 3.mkv", files, listOf("en")))
    }
}

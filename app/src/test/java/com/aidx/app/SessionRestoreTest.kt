@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Regression tests with Media3's real track classes: what a rebuilt player must keep. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SessionRestoreTest {
    private fun track(id: String, mime: String, language: String, label: String? = null) =
        TrackGroup(id, Format.Builder().setSampleMimeType(mime).setLanguage(language).setLabel(label).build())

    /** [prefix] stands for the ids Media3 changes when a source is rebuilt or a subtitle is added. */
    private fun tracks(prefix: String = "", extra: Boolean = false): Tracks {
        val groups = listOfNotNull(
            track(prefix + "1", "video/avc", "und"),
            track(prefix + "2", "audio/mp4a-latm", "en"),
            track(prefix + "3", "audio/mp4a-latm", "fr"),
            track(prefix + "4", "application/x-subrip", "en"),
            track(prefix + "5", "application/x-subrip", "fr"),
            if (extra) track(prefix + "6", "application/x-subrip", "und", "Added file") else null,
        )
        return Tracks(groups.map { Tracks.Group(it, false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(false)) })
    }
    private val fresh = TrackSelectionParameters.DEFAULT
    private fun chosen(p: TrackSelectionParameters, type: Int) = p.overrides.values.singleOrNull { it.type == type }?.mediaTrackGroup?.getFormat(0)?.language
    private fun TrackMemory.pick(t: Tracks, type: Int, place: Int) = chose(type, TrackMemory.keys(t, type)[place].first)

    @Test fun frenchSoundAndSubtitlesSurviveADecoderSwitch() {
        val m = TrackMemory()
        m.pick(tracks(), C.TRACK_TYPE_AUDIO, 1)
        m.pick(tracks(), C.TRACK_TYPE_TEXT, 1)
        m.newPlayer()
        val p = m.restore(tracks("new"), m.prepare(fresh, true))!!
        assertEquals("fr", chosen(p, C.TRACK_TYPE_AUDIO))
        assertEquals("fr", chosen(p, C.TRACK_TYPE_TEXT))
        assertTrue(p.overrides.keys.all { it.id.startsWith("new") })
    }

    @Test fun subtitlesTurnedOffStayOff() {
        val m = TrackMemory()
        m.chose(C.TRACK_TYPE_TEXT, null)
        m.newPlayer()
        val before = m.prepare(fresh, true)
        assertTrue("off before the first track list", C.TRACK_TYPE_TEXT in before.disabledTrackTypes)
        assertTrue(C.TRACK_TYPE_TEXT in m.restore(tracks("b"), before)!!.disabledTrackTypes)
    }

    @Test fun soundChoiceSurvivesAddingASubtitleFile() {
        val m = TrackMemory()
        m.pick(tracks(), C.TRACK_TYPE_AUDIO, 1)
        m.chose(C.TRACK_TYPE_TEXT, null)
        m.forget(C.TRACK_TYPE_TEXT)
        m.newPlayer()
        val p = m.restore(tracks("0:", extra = true), m.prepare(fresh, true))!!
        assertEquals("fr", chosen(p, C.TRACK_TYPE_AUDIO))
        assertFalse(C.TRACK_TYPE_TEXT in p.disabledTrackTypes)
    }

    @Test fun aRebuildInTheBackgroundDoesNotDecodeThePicture() {
        val m = TrackMemory()
        assertTrue(C.TRACK_TYPE_VIDEO in m.prepare(fresh, pictureVisible = false).disabledTrackTypes)
        m.pick(tracks(), C.TRACK_TYPE_AUDIO, 1)
        m.newPlayer()
        val p = m.restore(tracks("b"), m.prepare(fresh, pictureVisible = false))!!
        assertTrue("restoring tracks must not bring the picture back", C.TRACK_TYPE_VIDEO in p.disabledTrackTypes)
        assertFalse(C.TRACK_TYPE_VIDEO in m.prepare(p, pictureVisible = true).disabledTrackTypes)
    }

    @Test fun restoringHappensOncePerPlayer() {
        val m = TrackMemory()
        assertNull(m.apply { newPlayer() }.restore(tracks(), fresh))
        m.pick(tracks(), C.TRACK_TYPE_AUDIO, 1)
        m.newPlayer()
        assertNull("no tracks yet", m.restore(Tracks.EMPTY, fresh))
        assertNotNull(m.restore(tracks(), fresh))
        assertNull("a later choice is not overruled", m.restore(tracks(), fresh))
        m.forget(); m.newPlayer()
        assertNull("a new video starts clean", m.restore(tracks(), fresh))
    }

    @Test fun neverPicksAnotherLanguage() {
        val k = { l: String?, n: String?, at: Int -> TrackMemory.Key(l, n, "a", at) }
        assertNull(TrackMemory.best(listOf(k("en", null, 0)), k("fr", null, 0)))
        assertEquals(1, TrackMemory.best(listOf(k("en", null, 0), k("en", "Commentary", 1)), k("en", "Commentary", 5)))
        assertEquals("position settles equal tracks", 2, TrackMemory.best(listOf(k("en", null, 0), k("en", null, 1), k("en", null, 2)), k("en", null, 2)))
    }

    @Test fun movingTheDecoderKeepsEverythingElse() {
        val m = TrackMemory()
        m.pick(tracks(), C.TRACK_TYPE_AUDIO, 1)
        m.pick(tracks(), C.TRACK_TYPE_TEXT, 1)
        m.newPlayer()
        val before = m.restore(tracks(), m.prepare(fresh, pictureVisible = false))!!
        val after = TrackMemory.askAgain(before)
        assertNotEquals("Media3 ignores equal parameters", before, after)
        assertEquals(before.overrides, after.overrides)
        assertEquals("the hidden picture stays hidden", before.disabledTrackTypes, after.disabledTrackTypes)
        assertNotEquals("works again the next time", after, TrackMemory.askAgain(after))
        assertEquals(before, TrackMemory.askAgain(after))
    }

    /** Media3's own selector with two video decoders: refusing in the first must hand over to the second. */
    @Test fun refusingAVideoHandsItToTheNextDecoder() {
        var accepts = true
        class Fake(private val type: Int, private val yes: () -> Boolean) : RendererCapabilities {
            override fun getName() = "fake"
            override fun getTrackType() = type
            override fun supportsFormat(format: Format): Int = RendererCapabilities.create(
                if (MimeTypes.getTrackType(format.sampleMimeType) != type) C.FORMAT_UNSUPPORTED_TYPE else if (yes()) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE)
            override fun supportsMixedMimeTypeAdaptation() = RendererCapabilities.ADAPTIVE_NOT_SUPPORTED
        }
        val selector = DefaultTrackSelector(RuntimeEnvironment.getApplication())
        val both = arrayOf<RendererCapabilities>(Fake(C.TRACK_TYPE_VIDEO) { accepts }, Fake(C.TRACK_TYPE_VIDEO) { true }, Fake(C.TRACK_TYPE_AUDIO) { true })
        val groups = TrackGroupArray(track("1", "video/avc", "und"), track("2", "audio/mp4a-latm", "en"), track("3", "audio/mp4a-latm", "fr"))
        // Media3 now delivers parameter changes to the playback thread through this callback.
        // A real ExoPlayer activates the parameters before reselection; this standalone selector must too.
        var activations = 0
        selector.init({ parameters ->
            selector.onParametersActivated(parameters)
            if (parameters != null) activations++
        }, DefaultBandwidthMeter.Builder(RuntimeEnvironment.getApplication()).build())
        val timeline = SinglePeriodTimeline(1_000_000, true, false, false, null, MediaItem.EMPTY)
        fun select() = selector.selectTracks(both, groups, MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0)), timeline).selections

        selector.parameters = selector.buildUponParameters().setOverrideForType(TrackSelectionOverride(groups[2], 0)).build()
        val first = select()
        assertNotNull(first[0]); assertNull(first[1])
        assertTrue("the original override reached playback", activations > 0)
        assertEquals(groups[2], first[2]!!.trackGroup)
        assertEquals("the initial sound track is French", "fr", first[2]!!.selectedFormat.language)
        accepts = false
        val before = activations
        selector.setParameters(TrackMemory.askAgain(selector.parameters))
        assertTrue("moving the decoder invalidates selection", activations > before)
        val second = select()
        assertNull(second[0]); assertNotNull(second[1])
        assertEquals("the same audio group survives the handover", first[2]!!.trackGroup, second[2]!!.trackGroup)
        assertEquals("the same audio track survives the handover", first[2]!!.selectedIndexInTrackGroup, second[2]!!.selectedIndexInTrackGroup)
        assertEquals("the sound track is untouched", "fr", second[2]!!.selectedFormat.language)
        selector.release()
    }

    @Test fun theNextVideoKeepsOffButNotTracks() {
        val m = TrackMemory()
        m.pick(tracks(), C.TRACK_TYPE_AUDIO, 1)
        m.chose(C.TRACK_TYPE_TEXT, null)
        m.nextVideo()
        m.newPlayer()
        val p = m.restore(tracks(), m.prepare(fresh, true))!!
        assertTrue(p.overrides.isEmpty())
        assertTrue(C.TRACK_TYPE_TEXT in p.disabledTrackTypes)
    }

    /** The player screen itself needs a phone, so its use of the rules above is checked in the source. */
    @Test fun thePlayerUsesTheseRules() {
        val code = listOf(File("app/src/main/java/com/aidx/app/PlayerActivity.kt"), File("../app/src/main/java/com/aidx/app/PlayerActivity.kt")).first { it.isFile }.readText()
        val start = code.substringAfter("private fun start()").substringBefore("private fun item(")
        assertTrue(start.indexOf("memory.prepare(p.trackSelectionParameters") in 0 until start.indexOf("p.prepare()") && start.contains(".build(), visible && !ui.soundOnly)"))
        assertTrue(start.contains("memory.newPlayer()"))
        assertTrue("the real player owns selector activation", start.contains("ExoPlayer.Builder("))
        assertTrue(code.substringAfter("override fun onStart()").substringBefore("start()\n    }").contains("visible = true"))
        assertTrue(code.substringAfter("override fun onStop()").substringBefore("super.onStop()").contains("visible = false"))
        assertTrue(code.substringAfter("override fun onTracksChanged").substringBefore("choices(").contains("memory.restore("))
        val move = code.substringAfter("private fun moveToChip").substringBefore("private fun attachSubtitle")
        assertFalse("changing the decoder must not rebuild the player", move.contains(" stop()") || move.contains(" start()"))
        assertTrue("decoder changes go through ExoPlayer parameters", move.contains("p.trackSelectionParameters = TrackMemory.askAgain(p.trackSelectionParameters)"))
        val failed = code.substringAfter("private fun takeTurns").substringBefore("// ---- The connection broke")
        assertTrue("an error continues in the same player", failed.indexOf("tuning.refuse = true") in 0 until failed.indexOf("p.prepare()"))
        assertTrue("failure recovery also goes through ExoPlayer parameters", failed.contains("p.trackSelectionParameters = TrackMemory.askAgain(p.trackSelectionParameters)"))
    }

    @Test fun subtitlesThatWereSwitchedOffStayOff() {
        val m = TrackMemory()
        assertFalse(m.off(C.TRACK_TYPE_TEXT))
        m.chose(C.TRACK_TYPE_TEXT, null)
        m.nextVideo()
        assertTrue("also for the next video", m.off(C.TRACK_TYPE_TEXT))
        m.newPlayer()
        assertTrue(C.TRACK_TYPE_TEXT in m.prepare(TrackSelectionParameters.Builder().build(), true).disabledTrackTypes)
        m.chose(C.TRACK_TYPE_TEXT, TrackMemory.Key("en", null, null, 0))
        assertFalse("until some are picked", m.off(C.TRACK_TYPE_TEXT))
        val player = File("src/main/java/com/aidx/app/PlayerActivity.kt").takeIf { it.isFile } ?: File("app/src/main/java/com/aidx/app/PlayerActivity.kt")
        assertTrue("the brain asks before it shows any", player.readText().contains("if (memory.off(C.TRACK_TYPE_TEXT) || !ui.brainOn"))
        assertTrue("and AIDX remembers it", player.readText().contains("settings.subtitlesOff = choice == null"))
    }
}

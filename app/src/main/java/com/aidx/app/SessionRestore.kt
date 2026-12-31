@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks

/**
 * Remembers which sound and subtitles the user picked. Changing the decoder builds a new player, and a
 * new player starts with its own defaults, so the choice has to be found again in the new track list.
 */
internal class TrackMemory {
    /** Describes a track without relying on ids, which change when a subtitle file is added. */
    data class Key(val language: String?, val label: String?, val mime: String?, val place: Int)

    private sealed interface Choice { data object Off : Choice; data class Track(val key: Key) : Choice }
    private val chosen = HashMap<Int, Choice>()
    private var waiting = false

    fun chose(type: Int, key: Key?) { chosen[type] = if (key == null) Choice.Off else Choice.Track(key) }
    fun off(type: Int) = chosen[type] == Choice.Off
    /** A new video starts with its own defaults. */
    fun forget() { chosen.clear(); waiting = false }
    /** Track choices belong to one video; "off" stays, exactly as Media3 does within one player. */
    fun nextVideo() { chosen.values.removeAll { it is Choice.Track }; waiting = false }
    /** The user added a subtitle file and expects to see it. */
    fun forget(type: Int) { chosen.remove(type) }
    /** Call for every new player, before its tracks are known. */
    fun newPlayer() { waiting = chosen.isNotEmpty() }

    /** Parameters for a new player. "Off" and a hidden picture must hold before the first track list arrives. */
    fun prepare(from: TrackSelectionParameters, pictureVisible: Boolean): TrackSelectionParameters {
        val b = from.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !pictureVisible)
        chosen.forEach { (type, c) -> if (c == Choice.Off) b.setTrackTypeDisabled(type, true) }
        return b.build()
    }

    /** Null when nothing has to change. Works once per player, so later choices are not overruled. */
    fun restore(tracks: Tracks, from: TrackSelectionParameters): TrackSelectionParameters? {
        if (!waiting || tracks.groups.isEmpty()) return null
        waiting = false
        val b = from.buildUpon()
        chosen.forEach { (type, c) ->
            when (c) {
                Choice.Off -> b.setTrackTypeDisabled(type, true)
                is Choice.Track -> {
                    val all = keys(tracks, type)
                    best(all.map { it.first }, c.key)?.let { i ->
                        val (_, group, track) = all[i]
                        b.setTrackTypeDisabled(type, false).setOverrideForType(TrackSelectionOverride(tracks.groups[group].mediaTrackGroup, track))
                    }
                }
            }
        }
        return b.build()
    }

    companion object {
        /**
         * The same choices with one harmless difference, which makes Media3 ask every renderer again.
         * That moves the video to another decoder inside the running player: sound, position, subtitles and
         * a picture hidden in the background all stay as they are.
         */
        fun askAgain(from: TrackSelectionParameters): TrackSelectionParameters =
            from.buildUpon().setMaxVideoBitrate(if (from.maxVideoBitrate == Int.MAX_VALUE) Int.MAX_VALUE - 1 else Int.MAX_VALUE).build()

        fun key(f: Format, place: Int) = Key(f.language, f.label, f.sampleMimeType, place)

        /** Playable tracks of one kind with their group and track position. */
        fun keys(tracks: Tracks, type: Int): List<Triple<Key, Int, Int>> {
            val list = ArrayList<Triple<Key, Int, Int>>()
            tracks.groups.forEachIndexed { g, group ->
                if (group.type == type) for (t in 0 until group.length) if (group.isTrackSupported(t)) list += Triple(key(group.getTrackFormat(t), list.size), g, t)
            }
            return list
        }

        /** The same track again: language and label decide, position settles ties. Null rather than a wrong language. */
        fun best(all: List<Key>, wanted: Key): Int? = all.indices.filter { all[it].language == wanted.language && all[it].label == wanted.label }
            .minByOrNull { (if (all[it].mime == wanted.mime) 0 else 100) + kotlin.math.abs(all[it].place - wanted.place) }
    }
}

package com.aidx.app

/**
 * Single screen-owned playback lease, called on the Android main thread.
 * The previous screen retires synchronously before the replacement allocates
 * its player. Generation IDs remain unique when Android delays onStop/onDestroy.
 * Only the current owner may publish or clear the service's session.
 */
internal class PlaybackOwnership<S : Any> {
    private data class Lease(val owner: Any, val id: String, val retire: () -> Unit)
    private var generation = 0L
    private var active: Lease? = null
    @Volatile var session: S? = null
        private set

    fun claim(owner: Any, retire: () -> Unit): String? {
        val previous = active
        if (previous?.owner === owner) return previous.id
        if (previous != null) {
            // A previous activity can be finishing but still own an audible player.
            // Do not start another if its cleanup cannot complete.
            try { previous.retire() } catch (_: Exception) { return null }
            if (active != null || session != null) return null
        }
        val id = "aidx-player-${++generation}"
        active = Lease(owner, id, retire)
        return id
    }

    fun publish(owner: Any, value: S): Boolean {
        if (active?.owner !== owner || session != null) return false
        session = value
        return true
    }

    fun release(owner: Any, value: S?): Boolean {
        if (active?.owner !== owner || session !== value) return false
        session = null
        active = null
        return true
    }
}

@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import android.content.Context
import android.net.Uri
import androidx.media3.cast.CastPlayer
import androidx.media3.cast.SessionAvailabilityListener
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider
import java.util.concurrent.Executors

/** Uses Google's standard receiver, so no registration or paid service is involved. */
class CastSetup : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions =
        CastOptions.Builder().setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID).setStopReceiverApplicationWhenEndingSession(true).build()
    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

internal data class CastDevice(val id: String, val name: String)

/** Finds Cast devices and moves one video to the chosen device. Only active while its screen asks for it. */
internal class CastControl(
    private val context: Context,
    private val devices: (List<CastDevice>) -> Unit,
    private val connected: (CastPlayer) -> Unit,
    private val ended: (positionMs: Long) -> Unit,
) {
    private val router = MediaRouter.getInstance(context)
    private val selector = MediaRouteSelector.Builder()
        .addControlCategory(CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)).build()
    private var player: CastPlayer? = null
    private var server: ShareServer? = null
    private var searching = false
    var active = false
        private set

    private val found = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = publish()
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = publish()
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = publish()
    }

    private fun publish() = devices(router.routes.filter { it.matchesSelector(selector) && !it.isDefault && it.isEnabled }.map { CastDevice(it.id, it.name) })

    /** Needs Google Play services; without them [failed] is called and nothing else changes. */
    fun search(failed: () -> Unit) {
        if (searching) { publish(); return }
        runCatching {
            CastContext.getSharedInstance(context.applicationContext, Executors.newSingleThreadExecutor())
                .addOnSuccessListener { cast ->
                    if (player == null) player = CastPlayer(cast).also { p ->
                        p.setSessionAvailabilityListener(object : SessionAvailabilityListener {
                            override fun onCastSessionAvailable() { active = true; connected(p) }
                            override fun onCastSessionUnavailable() {
                                val at = p.currentPosition
                                active = false
                                server?.close(); server = null
                                ended(at)
                            }
                        })
                    }
                    searching = true
                    router.addCallback(selector, found, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY)
                    publish()
                }
                .addOnFailureListener { failed() }
        }.onFailure { failed() }
    }

    fun connect(device: CastDevice) { router.routes.firstOrNull { it.id == device.id }?.let(router::selectRoute) }

    /** False when the phone has no home-network address or the video type is unknown. */
    fun play(uri: String, title: String, positionMs: Long): Boolean {
        val p = player ?: return false
        val web = uri.startsWith("http", true)
        val mime = VideoFiles.mime(title) ?: VideoFiles.mime(WebAddress.plain(uri)) ?: context.contentResolver.getType(Uri.parse(uri)) ?: "video/mp4"
        server?.close()
        server = null
        val address = if (web) WebAddress.plain(uri) else ShareServer(RoutingDataSource.Factory(context), Uri.parse(uri), mime).also { server = it }.address() ?: return false
        p.setMediaItem(MediaItem.Builder().setUri(address).setMimeType(mime).setMediaMetadata(MediaMetadata.Builder().setTitle(title).build()).build(), positionMs)
        p.prepare()
        p.play()
        return true
    }

    fun disconnect() = router.unselect(MediaRouter.UNSELECT_REASON_DISCONNECTED)

    fun release() {
        if (searching) router.removeCallback(found)
        searching = false
        player?.setSessionAvailabilityListener(null)
        if (active) disconnect()
        active = false
        player?.release()
        player = null
        server?.close()
        server = null
    }
}

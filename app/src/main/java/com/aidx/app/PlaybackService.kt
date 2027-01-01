@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import android.content.Intent
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/** The player screen owns the session; the service only keeps it alive and shows its notification. */
internal object SessionHolder {
    val ownership = PlaybackOwnership<MediaSession>()
    val session: MediaSession? get() = ownership.session
}

class PlaybackService : MediaSessionService() {
    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(DefaultMediaNotificationProvider.Builder(this).build().apply {
            setSmallIcon(com.aidx.app.R.drawable.ic_stat_app)
        })
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = SessionHolder.session

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val session = SessionHolder.session
        if (session == null) stopSelf() else if (!isSessionAdded(session)) addSession(session)
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) = stopSelf()
}

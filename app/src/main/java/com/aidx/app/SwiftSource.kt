@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Timeline
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

internal object WebSource {
    /** Servers often send a player from http to https or back; Java follows such a hint only when told to. */
    fun factory(wishes: Map<String, String> = emptyMap()) = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true).setDefaultRequestProperties(wishes)
}

/** Every channel gets the requests its server asks for, also for the pieces of its stream. */
internal class ChannelSources(private val context: Context, private val meter: NetMeter?) : MediaSource.Factory {
    private val made = HashMap<Map<String, String>, DefaultMediaSourceFactory>()
    private var drm: DrmSessionManagerProvider? = null
    private var errors: LoadErrorHandlingPolicy? = null
    private fun factory(wishes: Map<String, String>) = made.getOrPut(wishes) {
        DefaultMediaSourceFactory(RoutingDataSource.Factory(context, meter, wishes)).apply { drm?.let(::setDrmSessionManagerProvider); errors?.let(::setLoadErrorHandlingPolicy) }
    }
    override fun createMediaSource(mediaItem: MediaItem): MediaSource = factory(WebAddress.wishes(mediaItem.mediaId)).createMediaSource(mediaItem)
    override fun getSupportedTypes(): IntArray = factory(emptyMap()).supportedTypes
    override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider): MediaSource.Factory { drm = provider; made.values.forEach { it.setDrmSessionManagerProvider(provider) }; return this }
    override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy): MediaSource.Factory { errors = policy; made.values.forEach { it.setLoadErrorHandlingPolicy(policy) }; return this }
}

/** A web video loaded over several connections. Servers that cannot jump inside a file get one ordinary connection. */
internal class SwiftSource(private val meter: NetMeter) : BaseDataSource(true) {
    private var reader: SwiftReader? = null
    private var plain: DataSource? = null
    private var uri: Uri? = null
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val host = dataSpec.uri.host.orEmpty()
        val total = if (host in simple) null else look(dataSpec)
        val length = if (total == null || total - dataSpec.position < SMALL) {
            val s = WebSource.factory().createDataSource().also { plain = it }
            s.open(dataSpec).also { uri = s.uri }
        } else {
            meter.fileBytes = total
            val near = checkNotNull(uri)
            reader = SwiftReader(dataSpec.position, total, meter = meter) { at, n, take ->
                val s = WebSource.factory().createDataSource()
                try {
                    s.open(dataSpec.buildUpon().setUri(near).setPosition(at).setLength(n.toLong()).build())
                    val b = ByteArray(32_768)
                    while (true) { val k = s.read(b, 0, b.size); if (k == C.RESULT_END_OF_INPUT || !take(b, k)) break }
                } finally { runCatching { s.close() } }
            }
            total - dataSpec.position
        }
        opened = true
        transferStarted(dataSpec)
        return length
    }

    /** Asks for two bytes to learn the size and whether the server can jump. Failures are left to the real request. */
    private fun look(spec: DataSpec): Long? {
        val s = WebSource.factory().createDataSource()
        return try {
            s.open(spec.buildUpon().setPosition(0).setLength(2).build())
            uri = s.uri
            val range = s.responseHeaders.entries.firstOrNull { it.key.equals("Content-Range", true) }?.value?.firstOrNull()
            SwiftReader.total(range).also { if (it == null) simple += spec.uri.host.orEmpty() }
        } catch (e: IOException) { null } finally { runCatching { s.close() } }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val n = try { reader?.read(buffer, offset, length) ?: checkNotNull(plain).read(buffer, offset, length) }
        catch (e: DataSourceException) { throw e }
        catch (e: IOException) { throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED) }
        if (n > 0) bytesTransferred(n)
        return if (n < 0) C.RESULT_END_OF_INPUT else n
    }

    override fun getUri(): Uri? = uri
    override fun getResponseHeaders(): Map<String, List<String>> = plain?.responseHeaders ?: emptyMap()
    override fun close() {
        reader?.close(); reader = null
        try { plain?.close() } finally {
            plain = null; uri = null
            if (opened) { opened = false; transferEnded() }
        }
    }

    private companion object {
        const val SMALL = 4_000_000L
        val simple: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }
}

/** Waits once and long enough when the connection is slower than the video. */
internal class PatientLoadControl(private val meter: NetMeter) : DefaultLoadControl() {
    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        if (!super.shouldStartPlayback(parameters)) return false
        val bytes = meter.fileBytes
        if (bytes <= 0 || parameters.timeline.isEmpty) return true
        val length = parameters.timeline.getPeriodByUid(parameters.mediaPeriodId.periodUid, Timeline.Period()).durationUs
        if (length == C.TIME_UNSET || length <= 0) return true
        val needMs = WaitPlan.bufferMs(meter.speed(), bytes * 8000 / length, (length - parameters.playbackPositionUs) / 1000, parameters.rebuffering)
        return parameters.bufferedDurationUs / 1000 >= minOf(needMs, (length - parameters.playbackPositionUs) / 1000 - 500)
    }
}

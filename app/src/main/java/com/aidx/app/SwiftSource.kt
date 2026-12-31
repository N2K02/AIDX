@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import com.aidx.app.ArneTelemetry.*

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
import dev.n2k02.networkcore.StreamingPlanner

internal object WebSource {
    /** Servers often send a player from http to https or back; Java follows such a hint only when told to. */
    fun factory(wishes: Map<String, String> = emptyMap()) = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true).setDefaultRequestProperties(wishes)
}

/** Every channel gets the requests its server asks for, also for the pieces of its stream. */
internal class ChannelSources(private val context: Context, private val meter: NetMeter?, private val segments: AdaptiveSegments? = null) : MediaSource.Factory {
    private val made = HashMap<Map<String, String>, DefaultMediaSourceFactory>()
    private var drm: DrmSessionManagerProvider? = null
    private var errors: LoadErrorHandlingPolicy? = null
    private fun factory(wishes: Map<String, String>) = made.getOrPut(wishes) {
        DefaultMediaSourceFactory(RoutingDataSource.Factory(context, meter, wishes)).apply { drm?.let(::setDrmSessionManagerProvider); errors?.let(::setLoadErrorHandlingPolicy) }
    }
    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val wishes=WebAddress.wishes(mediaItem.mediaId)
        val root=mediaItem.localConfiguration?.uri
        val type=root?.let { androidx.media3.common.util.Util.inferContentType(it) }
        if(segments!=null&&wishes.isEmpty()&&type in listOf(C.CONTENT_TYPE_HLS,C.CONTENT_TYPE_DASH)){
            val base=RoutingDataSource.Factory(context,null,wishes)
            return DefaultMediaSourceFactory(segments.playback(mediaItem,base)).apply{
                drm?.let(::setDrmSessionManagerProvider);errors?.let(::setLoadErrorHandlingPolicy)
            }.createMediaSource(mediaItem)
        }
        return factory(wishes).createMediaSource(mediaItem)
    }
    override fun getSupportedTypes(): IntArray = factory(emptyMap()).supportedTypes
    override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider): MediaSource.Factory { drm = provider; made.values.forEach { it.setDrmSessionManagerProvider(provider) }; return this }
    override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy): MediaSource.Factory { errors = policy; made.values.forEach { it.setLoadErrorHandlingPolicy(policy) }; return this }
}

/** A web video loaded over several connections. Servers that cannot jump inside a file get one ordinary connection. */
internal class SwiftSource(private val context: Context, private val meter: NetMeter) : BaseDataSource(true) {
    private var reader: SwiftReader? = null
    private var boost: PlaybackBoost? = null
    private var plain: DataSource? = null
    private var uri: Uri? = null
    private var opened = false
    private var plainStats:ArneTelemetry.Attempt?=null

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val settings = AppSettings(context)
        val mode = settings.networkMode
        val identity = if (mode == PlaybackNetworkMode.ECO || dataSpec.httpRequestHeaders.isNotEmpty() || dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET) null else look(dataSpec)
        val total = identity?.total
        val length = if (total == null || total - dataSpec.position < SMALL) {
            val reason=when {
                mode==PlaybackNetworkMode.ECO -> Reason.MODE
                dataSpec.httpRequestHeaders.isNotEmpty() || dataSpec.httpMethod!=DataSpec.HTTP_METHOD_GET -> Reason.UNSUPPORTED
                total==null -> Reason.RANGE_REJECTED
                else -> Reason.INELIGIBLE
            }
            ArneDiagnostics.log.event(Event.FALLBACK,Purpose.PLAYBACK,reason)
            val s = WebSource.factory().createDataSource().also { plain = it }
            val stats=ArneDiagnostics.log.begin(Route.DEFAULT,Purpose.PLAYBACK);plainStats=stats
            try { s.open(dataSpec).also { uri = s.uri } } catch(e:Exception){stats.close();plainStats=null;throw e}
        } else {
            meter.fileBytes = total
            val near = checkNotNull(uri)
            val expected = checkNotNull(identity)
            val mobile = if (AdaptiveWorkers.publicHost(near.host.orEmpty(), near.query != null) && near.scheme.equals("https", true) && settings.networkBoost && !settings.askMobile && !Incognito.on) PlaybackBoost(context).also { boost = it } else null
            if(mobile==null&&settings.networkBoost)ArneDiagnostics.log.event(Event.FALLBACK,Purpose.PLAYBACK,
                if(settings.askMobile)Reason.DISABLED else Reason.UNSUPPORTED)
            val primary = PrimaryRouteMeter()
            val routing = IntelligentRoutePolicy()
            val power = context.getSystemService(android.os.PowerManager::class.java)
            reader = SwiftReader(dataSpec.position, total, connections = mode.workers, piece = OfflinePieces.PIECE, meter = meter, aligned = true, adapt = { current ->
                val powerSave=power.isPowerSaveMode
                val thermal=android.os.Build.VERSION.SDK_INT >= 29 && power.currentThermalStatus >= android.os.PowerManager.THERMAL_STATUS_MODERATE
                val limited=powerSave||thermal
                if(limited)ArneDiagnostics.log.event(Event.BLOCK,Purpose.PLAYBACK,if(powerSave)Reason.POWER_SAVE else Reason.THERMAL)
                val workers=if (mode == PlaybackNetworkMode.TURBO && !limited) mode.workers else if (meter.demandKbps <= 0 || meter.speed() <= 0) AdaptiveWorkers.next(current, mode.workers, meter.speed(), meter.demandKbps, limited) else StreamingPlanner.workers(current, mode.workers, meter.speed(), meter.demandKbps, limited)
                if(workers!=current)ArneDiagnostics.log.event(Event.WORKERS,Purpose.PLAYBACK,value=workers.toLong())
                workers
            }) { at, n, take ->
                val cacheable = settings.rangeCache && !Incognito.on && near.scheme.equals("https",true) && AdaptiveWorkers.publicHost(near.host.orEmpty(),near.query != null) && near.userInfo == null && n <= 2 * 1024 * 1024
                val key = if(cacheable) PlaybackRangeCache.key(near.toString(),expected.etag,expected.total,at,n) else null
                RangeFlights.use(key,1500) {
                    val cached = key?.let { PlaybackRangeCache.get(context,it,n) }
                    if(cached != null) { ArneDiagnostics.log.event(Event.CACHE_HIT,Purpose.PLAYBACK,value=cached.size.toLong()); take(cached,cached.size); return@use }
                    if(key!=null)ArneDiagnostics.log.event(Event.CACHE_MISS,Purpose.PLAYBACK)
                    val saved = if(key != null) java.io.ByteArrayOutputStream(n) else null
                    val consume: (ByteArray,Int)->Boolean = { b,k -> saved?.write(b,0,k); take(b,k) }
                    val route = mobile?.let { routing.choose(mode, meter.demandKbps, primary.sample()) }
                    if (route?.changed == true) ArneDiagnostics.log.event(Event.ROUTE_CHOICE, Purpose.PLAYBACK,
                        when(route.reason) {
                            IntelligentRoutePolicy.Reason.PRIMARY_LIMITED -> Reason.PRIMARY_LIMITED
                            IntelligentRoutePolicy.Reason.PRIMARY_ENOUGH -> Reason.PRIMARY_ENOUGH
                            IntelligentRoutePolicy.Reason.TURBO -> Reason.MODE
                            else -> Reason.NOT_READY
                        }, if(route.mobile)1 else 0)
                    if (mobile != null && route?.mobile == true && at > dataSpec.position) mobile.start()
                    else mobile?.pauseIdle()
                    if (mobile != null && route?.mobile == true && at > dataSpec.position && mobile.fetch(java.net.URL(near.toString()), at, n, expected) { b,k -> meter.pathBytes(k,true); consume(b,k) }) {
                        if(key != null && saved != null && saved.size() == n) PlaybackRangeCache.put(context,key,saved.toByteArray())
                        return@use
                    }
                    val s = WebSource.factory().createDataSource()
                    val stats=ArneDiagnostics.log.begin(Route.DEFAULT,Purpose.PLAYBACK)
                    primary.begin()
                    try {
                        s.setRequestProperty("If-Range", expected.etag)
                        s.setRequestProperty("Accept-Encoding", "identity")
                        s.open(dataSpec.buildUpon().setUri(near).setPosition(at).setLength(n.toLong()).build())
                        if (s.uri != near || RangeIdentity.inspect(s.responseCode, s.responseHeaders, at, n.toLong()) != expected || !NativeRangePolicy.valid(s.responseCode,s.responseHeaders,at,n,expected)) throw RangeRejected()
                        val b = ByteArray(32_768)
                        while (true) { val k = s.read(b, 0, b.size); if (k == C.RESULT_END_OF_INPUT) break; stats.payload(k); primary.read(k); meter.pathBytes(k,false); if (!consume(b, k)) break }
                        if(key != null && saved != null && saved.size() == n) PlaybackRangeCache.put(context,key,saved.toByteArray())
                    } finally { runCatching { s.close() }; primary.end(); stats.close() }
                }
            }
            total - dataSpec.position
        }
        opened = true
        transferStarted(dataSpec)
        return length
    }

    /** Asks for two bytes to learn the size and whether the server can jump. Failures are left to the real request. */
    private fun look(spec: DataSpec): RangeIdentity? {
        val s = WebSource.factory().createDataSource()
        val stats=ArneDiagnostics.log.begin(Route.DEFAULT,Purpose.PROBE)
        return try {
            s.setRequestProperty("Accept-Encoding", "identity")
            s.open(spec.buildUpon().setPosition(0).setLength(2).build())
            uri = s.uri
            RangeIdentity.inspect(s.responseCode, s.responseHeaders, 0, 2)?.takeIf { NativeRangePolicy.valid(s.responseCode,s.responseHeaders,0,2,it) }
        } catch (e: IOException) { null } finally { runCatching { s.close() };stats.close() }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val n = try { reader?.read(buffer, offset, length) ?: checkNotNull(plain).read(buffer, offset, length) }
        catch (e: DataSourceException) { throw e }
        catch (e: IOException) { throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED) }
        if (n > 0) { plainStats?.payload(n); bytesTransferred(n) }
        return if (n < 0) C.RESULT_END_OF_INPUT else n
    }

    override fun getUri(): Uri? = uri
    override fun getResponseHeaders(): Map<String, List<String>> = plain?.responseHeaders ?: emptyMap()
    override fun close() {
        boost?.close(); boost = null
        reader?.close(); reader = null
        try { plain?.close() } finally {
            plainStats?.close();plainStats=null
            plain = null; uri = null
            if (opened) { opened = false; transferEnded() }
        }
    }

    private companion object {
        const val SMALL = 4_000_000L
    }
}

/** Waits once and long enough when the connection is slower than the video. */
internal class PatientLoadControl(private val meter: NetMeter, private val context: Context? = null) : DefaultLoadControl() {
    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        if (!super.shouldContinueLoading(parameters)) return false
        val app = context ?: return true
        if (parameters.timeline.isEmpty) return true
        val period = parameters.timeline.getPeriodByUid(parameters.mediaPeriodId.periodUid, Timeline.Period())
        val window = parameters.timeline.getWindow(period.windowIndex, Timeline.Window())
        val config = window.mediaItem.localConfiguration ?: return true
        val type = androidx.media3.common.util.Util.inferContentType(config.uri)
        if (window.isLive() || config.drmConfiguration != null || type !in listOf(C.CONTENT_TYPE_HLS,C.CONTENT_TYPE_DASH)) return true
        val pm = app.getSystemService(android.os.PowerManager::class.java)
        val constrained = pm.isPowerSaveMode || (android.os.Build.VERSION.SDK_INT >= 29 && pm.currentThermalStatus >= android.os.PowerManager.THERMAL_STATUS_MODERATE)
        return parameters.bufferedDurationUs < AdaptivePrefetch.limitMs(AppSettings(app).networkMode,constrained) * 1000
    }
    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        if (!super.shouldStartPlayback(parameters)) return false
        val bytes = meter.fileBytes
        if (bytes <= 0 || parameters.timeline.isEmpty) return true
        val length = parameters.timeline.getPeriodByUid(parameters.mediaPeriodId.periodUid, Timeline.Period()).durationUs
        if (length == C.TIME_UNSET || length <= 0) return true
        meter.demandKbps = bytes * 8000 / length
        val needMs = WaitPlan.bufferMs(meter.speed(), meter.demandKbps, (length - parameters.playbackPositionUs) / 1000, parameters.rebuffering)
        return parameters.bufferedDurationUs / 1000 >= minOf(needMs, (length - parameters.playbackPositionUs) / 1000 - 500)
    }
}

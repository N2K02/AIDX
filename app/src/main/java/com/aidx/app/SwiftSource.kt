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
import dev.n2k02.networkcore.AdaptiveRoute
import dev.n2k02.networkcore.AdaptiveReason
import dev.n2k02.networkcore.AdaptiveOutcome
import android.os.SystemClock

internal object WebSource {
    /** Servers often send a player from http to https or back; Java follows such a hint only when told to. */
    fun factory(wishes: Map<String, String> = emptyMap()) = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true).setDefaultRequestProperties(wishes)
}

/** Every channel gets the requests its server asks for, also for the pieces of its stream. */
internal class ChannelSources(private val context: Context, private val meter: NetMeter?, private val segments: AdaptiveSegments? = null, private val foreground: ()->Boolean = {false}) : MediaSource.Factory {
    private val made = HashMap<Map<String, String>, DefaultMediaSourceFactory>()
    private var drm: DrmSessionManagerProvider? = null
    private var errors: LoadErrorHandlingPolicy? = null
    private fun make(wishes: Map<String,String>, originalProgressive:Uri?=null) =
        DefaultMediaSourceFactory(RoutingDataSource.Factory(context,meter,wishes,originalProgressive,foreground)).apply {
            drm?.let(::setDrmSessionManagerProvider);errors?.let(::setLoadErrorHandlingPolicy)
        }
    private fun factory(wishes: Map<String, String>) = made.getOrPut(wishes) { make(wishes) }
    override fun createMediaSource(mediaItem: MediaItem): MediaSource {
        val wishes=WebAddress.wishes(mediaItem.mediaId)
        val configuration=mediaItem.localConfiguration
        val root=configuration?.uri
        val type=configuration?.let { androidx.media3.common.util.Util.inferContentTypeForUriAndMimeType(it.uri,it.mimeType) }
        if(segments!=null&&wishes.isEmpty()&&type in listOf(C.CONTENT_TYPE_HLS,C.CONTENT_TYPE_DASH)){
            val base=RoutingDataSource.Factory(context,null,wishes)
            return DefaultMediaSourceFactory(segments.playback(mediaItem,base)).apply{
                drm?.let(::setDrmSessionManagerProvider);errors?.let(::setLoadErrorHandlingPolicy)
            }.createMediaSource(mediaItem)
        }
        // Only this internally built, non-DRM progressive Media3 source may
        // supply the known ICY negotiation header, and only for its exact URI.
        // Do not keep a factory map keyed by every media URL in a large list.
        val original=root?.takeIf { ProgressiveRequestPolicy.mayMarkOriginal(type==C.CONTENT_TYPE_OTHER,configuration?.drmConfiguration!=null,wishes.isNotEmpty(),meter!=null) }
        return (if(original!=null)make(wishes,original) else factory(wishes)).createMediaSource(mediaItem)
    }
    override fun getSupportedTypes(): IntArray = factory(emptyMap()).supportedTypes
    override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider): MediaSource.Factory { drm = provider; made.values.forEach { it.setDrmSessionManagerProvider(provider) }; return this }
    override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy): MediaSource.Factory { errors = policy; made.values.forEach { it.setLoadErrorHandlingPolicy(policy) }; return this }
}

/** A web video loaded over several connections. Servers that cannot jump inside a file get one ordinary connection. */
internal class SwiftSource(private val context: Context, private val meter: NetMeter, private val trustedOriginal:Boolean=false, private val foreground: ()->Boolean = {false}) : BaseDataSource(true) {
    private val lifetime=ProgressiveLifetime()
    private val bound=java.util.Collections.synchronizedSet(mutableSetOf<StrictNetworkSource>())
    private var reader: SwiftReader? = null
    private var boost: PlaybackBoost? = null
    private var plain: DataSource? = null
    private var uri: Uri? = null
    private var opened = false
    private var plainStats:ArneTelemetry.Attempt?=null

    override fun open(dataSpec: DataSpec): Long {
        val token=lifetime.begin()
        fun alive()=lifetime.active(token)
        transferInitializing(dataSpec)
        val settings = AppSettings(context)
        val mode = settings.networkMode
        val privateAddress=dataSpec.uri.query!=null||dataSpec.uri.userInfo!=null||dataSpec.uri.fragment!=null
        val customized=!ProgressiveRequestPolicy.permitted(trustedOriginal,dataSpec.httpRequestHeaders,privateAddress,Incognito.on)||
            dataSpec.httpMethod!=DataSpec.HTTP_METHOD_GET||dataSpec.httpBody!=null
        val icyRequested=dataSpec.httpRequestHeaders[ProgressiveRequestPolicy.ICY_HEADER]==ProgressiveRequestPolicy.ICY_VALUE
        val identity = if (mode == PlaybackNetworkMode.ECO || customized) null else look(dataSpec)?.takeIf { uri==dataSpec.uri }
        val total = identity?.total
        val length = if (total == null || total - dataSpec.position < SMALL) {
            val reason=when {
                mode==PlaybackNetworkMode.ECO -> Reason.MODE
                customized -> Reason.UNSUPPORTED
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
            // Do not move redirected, private-address syntax, credentialed or query media to alternate routes.
            // The platform owns DNS/TLS; publicHost is lexical, not connected-IP validation.
            val mobile = if (SharedProgressiveRoutes.sourceEligible(near==dataSpec.uri,near.scheme,near.host,near.query!=null,near.userInfo!=null,near.fragment!=null,customized) && settings.networkBoost && !settings.askMobile && !Incognito.on) PlaybackBoost(context) { alive() && foreground() }.also { boost = it } else null
            if(mobile==null&&settings.networkBoost)ArneDiagnostics.log.event(Event.FALLBACK,Purpose.PLAYBACK,
                if(settings.askMobile)Reason.DISABLED else Reason.UNSUPPORTED)
            val routing = SharedProgressiveRoutes()
            val nativeReady=routing.verifyDefaultNative()
            ArneDiagnostics.log.event(Event.SELECTOR_SELF_CHECK,Purpose.PLAYBACK,if(nativeReady)Reason.NONE else Reason.UNSUPPORTED,if(nativeReady)1 else 0)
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
                    if(!alive())throw IOException("Playback closed")
                    val cached = key?.let { PlaybackRangeCache.get(context,it,n) }
                    if(cached != null) { ArneDiagnostics.log.event(Event.CACHE_HIT,Purpose.PLAYBACK,value=cached.size.toLong()); take(cached,cached.size); return@use }
                    if(key!=null)ArneDiagnostics.log.event(Event.CACHE_MISS,Purpose.PLAYBACK)
                    val saved = if(key != null) java.io.ByteArrayOutputStream(n) else null
                    val consume: (ByteArray,Int)->Boolean = { b,k -> saved?.write(b,0,k); take(b,k) }
                    if(!alive())throw IOException("Playback closed")
                    if(settings.networkMode.strict)throw IOException("Network policy changed; reopen media")
                    val intelligent=nativeReady&&mode==PlaybackNetworkMode.INTELLIGENT&&settings.networkMode==mode
                    val route=mobile?.let { if(intelligent) routing.choose(it.snapshot(meter.demandKbps),n,at>dataSpec.position) else null }
                    val turbo=mode==PlaybackNetworkMode.TURBO&&settings.networkMode==mode&&at>dataSpec.position
                    val useMobile=route?.tryMobile==true||turbo
                    val reason=when(route?.reason) {
                        AdaptiveReason.MEASURED_BENEFIT -> Reason.PRIMARY_LIMITED
                        AdaptiveReason.WIFI_ADEQUATE -> Reason.PRIMARY_ENOUGH
                        AdaptiveReason.QUOTA -> Reason.QUOTA
                        AdaptiveReason.POLICY -> Reason.NETWORK_POLICY
                        AdaptiveReason.TRANSPORT_FAILURES -> Reason.IO
                        else -> Reason.NOT_READY
                    }
                    if(route!=null)ArneDiagnostics.log.event(Event.ROUTE_CHOICE,Purpose.PLAYBACK,reason,if(useMobile)1 else 0)
                    if(useMobile)mobile?.start() else if(route?.keepSecondary!=true)mobile?.pauseIdle()
                    val observer:((Long,Long,Long,AdaptiveOutcome)->Unit)?=if(route!=null) { bytes,elapsed,header,outcome ->
                        routing.observe(mobile.snapshot(meter.demandKbps),route,AdaptiveRoute.MOBILE,bytes,elapsed,header,outcome)
                    } else null
                    if (mobile != null && useMobile && mobile.fetch(java.net.URL(near.toString()), at, n, expected,icyRequested,observer) { b,k -> meter.pathBytes(k,true); consume(b,k) }) {
                        if(key != null && saved != null && saved.size() == n) PlaybackRangeCache.put(context,key,saved.toByteArray())
                        return@use
                    }
                    // Same already-needed range. When no explicit Wi-Fi remains eligible, the old
                    // ordinary path owns routing. Trust/representation failures never downgrade.
                    val wifi=mobile!=null && route?.route in setOf(AdaptiveRoute.WIFI,AdaptiveRoute.MOBILE) && mobile.wifiStillEligible(route?.generation)
                    val boundSource=if(wifi) StrictNetworkSource(context,PlaybackNetworkMode.WIFI_ONLY,mapOf("If-Range" to expected.etag),Purpose.PLAYBACK,adaptiveExactRange=true) {
                        alive()&&mobile?.wifiStillEligible(route?.generation)==true
                    } else null
                    val ordinary=if(boundSource==null)WebSource.factory().createDataSource() else null
                    val s:DataSource=boundSource?:checkNotNull(ordinary)
                    val stats=if(boundSource==null)ArneDiagnostics.log.begin(Route.DEFAULT,Purpose.PLAYBACK) else null
                    val started=SystemClock.elapsedRealtime()
                    var header=0L;var bytes=0L
                    if(boundSource!=null)bound.add(boundSource)
                    try {
                        ordinary?.setRequestProperty("If-Range", expected.etag)
                        ordinary?.setRequestProperty("Accept-Encoding", "identity")
                        if(!alive()||settings.networkMode.strict)throw IOException("Network policy changed; reopen media")
                        s.open(dataSpec.buildUpon().setUri(near).setPosition(at).setLength(n.toLong()).build())
                        header=(SystemClock.elapsedRealtime()-started).coerceAtLeast(0)
                        val code=boundSource?.responseCode?:checkNotNull(ordinary).responseCode
                        if (s.uri != near || RangeIdentity.inspect(code, s.responseHeaders, at, n.toLong()) != expected || !NativeRangePolicy.valid(code,s.responseHeaders,at,n,expected)) throw RangeRejected()
                        val b = ByteArray(32_768)
                        while (true) { val k = s.read(b, 0, b.size); if (k == C.RESULT_END_OF_INPUT) break; stats?.payload(k); bytes+=k; meter.pathBytes(k,false,boundSource!=null); if (!consume(b, k)) break }
                        if(boundSource!=null&&route!=null&&bytes==n.toLong()&&alive())routing.observe(mobile.snapshot(meter.demandKbps),route,AdaptiveRoute.WIFI,bytes,(SystemClock.elapsedRealtime()-started).coerceAtLeast(0),header,AdaptiveOutcome.COMPLETE)
                        if(key != null && saved != null && saved.size() == n) PlaybackRangeCache.put(context,key,saved.toByteArray())
                    } catch(e:IOException) {
                        // Security/range rejection must not be retried on an alternate route.
                        if(boundSource!=null && generateSequence<Throwable>(e){it.cause}.take(8).any{it is javax.net.ssl.SSLException})throw RangeRejected()
                        if(boundSource!=null&&route!=null&&alive()&&(e is java.net.SocketException||e is java.net.SocketTimeoutException))routing.observe(mobile.snapshot(meter.demandKbps),route,AdaptiveRoute.WIFI,bytes,(SystemClock.elapsedRealtime()-started).coerceAtLeast(0),header,AdaptiveOutcome.TRANSPORT_FAILURE)
                        throw e
                    } finally {
                        runCatching { s.close() }; if(boundSource!=null)bound.remove(boundSource); stats?.close()
                    }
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
        lifetime.end()
        synchronized(bound){bound.toList()}.forEach { runCatching { it.close() } }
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

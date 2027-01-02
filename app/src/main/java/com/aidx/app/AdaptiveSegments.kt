@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aidx.app

import com.aidx.app.ArneTelemetry.*

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.Util
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.dash.offline.DashDownloader
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.offline.HlsDownloader
import androidx.media3.exoplayer.offline.Downloader
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** A single bounded cache, with session-private hashed keys. No manifest URL in a key.
 * Never used for ordinary streams or private sessions. Cache misses remain ordinary playback. */
internal object AdaptiveSegmentCache {
    @Volatile private var cache:SimpleCache?=null
    @Synchronized fun get(context:Context):SimpleCache {
        return cache ?: SimpleCache(File(context.cacheDir,"arne-adaptive-v1"),
            LeastRecentlyUsedCacheEvictor(64L*1024*1024),StandaloneDatabaseProvider(context.applicationContext)).also{cache=it}
    }
    @Synchronized fun clear(){cache?.let{c->c.keys.toList().forEach{runCatching{c.removeResource(it)}}}}
}

internal object SegmentWindowPolicy {
    const val MAX_BYTES=24L*1024*1024
    fun backgroundDataAllowed(status:Int):Boolean = status==ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED
    fun durationMs(mode:PlaybackNetworkMode):Long = when(mode){
        PlaybackNetworkMode.INTELLIGENT->12_000
        PlaybackNetworkMode.TURBO->20_000
        else->0
    }
    // Avoid speculative competition with a starving player or one already
    // comfortably buffered. Limit each window to remaining useful headroom.
    fun usefulWindowMs(mode:PlaybackNetworkMode,bufferedMs:Long):Long {
        if(bufferedMs<8_000)return 0
        val goal=when(mode){PlaybackNetworkMode.INTELLIGENT->35_000L;PlaybackNetworkMode.TURBO->50_000L;else->0L}
        return minOf(durationMs(mode),(goal-bufferedMs).coerceAtLeast(0)).takeIf{it>=2_000}?:0L
    }
    fun allowedUri(root:Uri,uri:Uri):Boolean = uri.scheme.equals("https",true)&&
        uri.host.equals(root.host,true)&&uri.port==root.port&&uri.userInfo==null&&uri.query==null&&
        AdaptiveWorkers.publicHost(uri.host.orEmpty(),false)
}

/** Per-player controller. Media3 handles adaptive manifests and segments; speculative
 * requests are fixed-rendition, same-origin and separately budgeted, never mobile.
 * Active playback uses the same session cache. Cancellation never waits on the UI. */
internal class AdaptiveSegments(context:Context) {
    private val app=context.applicationContext
    private val settings=AppSettings(app)
    private val cm=app.getSystemService(ConnectivityManager::class.java)
    private val pm=app.getSystemService(PowerManager::class.java)
    private val control=Executors.newSingleThreadExecutor{r->Thread(r,"arne-prefetch-control").apply{isDaemon=true}}
    private val workers=Executors.newFixedThreadPool(2){r->Thread(r,"arne-prefetch").apply{isDaemon=true}}
    private data class Session(val root:Uri,val namespace:String,val cache:SimpleCache)
    private class Task(val root:Uri,val window:Long){
        val stopped=AtomicBoolean()
        @Volatile var downloader:Downloader?=null
        fun cancel(){stopped.set(true);downloader?.cancel()}
    }
    @Volatile private var session:Session?=null
    @Volatile private var task:Task?=null
    @Volatile private var closed=false
    private var lastRoot:Uri?=null
    private var lastWindow=-1L
    private var lastTime=0L

    private fun permitted():Boolean=try{
        val n=cm.activeNetwork
        val c=n?.let{cm.getNetworkCapabilities(it)}
        val reason=when {
            closed -> Reason.CANCELLED
            !settings.segmentPrefetch -> Reason.DISABLED
            Incognito.on -> Reason.PRIVATE
            !settings.networkMode.permitsBoost -> Reason.MODE
            pm.isPowerSaveMode -> Reason.POWER_SAVE
            Build.VERSION.SDK_INT>=29&&pm.currentThermalStatus>=PowerManager.THERMAL_STATUS_MODERATE -> Reason.THERMAL
            n==null||c==null||!c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)||
                c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)||!c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)||
                !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)||cm.isActiveNetworkMetered||cm.defaultProxy!=null||
                cm.getLinkProperties(n)?.httpProxy!=null||
                !SegmentWindowPolicy.backgroundDataAllowed(cm.restrictBackgroundStatus)||
                cm.allNetworks.any{cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)==true}->Reason.NETWORK_POLICY
            else -> null
        }
        if(reason!=null)ArneDiagnostics.log.event(Event.BLOCK,Purpose.PREFETCH,reason)
        reason==null
    }catch(_:RuntimeException){ArneDiagnostics.log.event(Event.BLOCK,Purpose.PREFETCH,Reason.NETWORK_POLICY);false}
    private fun key(s:Session,spec:DataSpec):String {
        val input="${s.namespace}\u0000${spec.uri}\u0000${spec.key.orEmpty()}"
        return MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it.toInt() and 255)}
    }
    private fun cacheFactory(s:Session,upstream:DataSource.Factory,purpose:Purpose=Purpose.PLAYBACK):CacheDataSource.Factory =
        CacheDataSource.Factory().setCache(s.cache).setUpstreamDataSourceFactory(DataSource.Factory{
            val delegate=upstream.createDataSource()
            object:DataSource by delegate{
                override fun open(spec:DataSpec):Long{
                    ArneDiagnostics.log.event(Event.CACHE_MISS,purpose)
                    return delegate.open(spec)
                }
            }
        })
            .setCacheKeyFactory(CacheKeyFactory{spec->key(s,spec)})
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .setEventListener(object:CacheDataSource.EventListener {
                override fun onCachedBytesRead(cacheSizeBytes:Long,cachedBytesRead:Long) {
                    ArneDiagnostics.log.event(Event.CACHE_HIT,purpose,value=cachedBytesRead)
                }
                override fun onCacheIgnored(reason:Int) {
                    ArneDiagnostics.log.event(Event.BLOCK,purpose,Reason.CACHE_ERROR)
                }
            })

    /** Select cache only after a clear VOD manifest has been inspected, and only
     * for the exact same public origin; credentialed and unknown requests bypass. */
    fun playback(item:MediaItem,base:DataSource.Factory):DataSource.Factory = DataSource.Factory{
        val root=item.localConfiguration?.uri
        object:DataSource{
            private val listeners=mutableListOf<TransferListener>()
            private var active:DataSource?=null
            override fun addTransferListener(listener:TransferListener){listeners+=listener}
            override fun open(spec:DataSpec):Long{
                val s=session
                val use=s!=null&&root==s.root&&permitted()&&spec.httpRequestHeaders.isEmpty()&&
                    spec.httpMethod==DataSpec.HTTP_METHOD_GET&&SegmentWindowPolicy.allowedUri(s.root,spec.uri)
                // Playback cache is read-only. A miss uses the original routed source;
                // only the constrained speculative worker writes into the session cache.
                val chosen=if(use&&s!=null)cacheFactory(s,base).setCacheWriteDataSinkFactory(null).createDataSource()
                    else base.createDataSource()
                listeners.forEach(chosen::addTransferListener);active=chosen;return chosen.open(spec)
            }
            override fun read(b:ByteArray,o:Int,n:Int)=checkNotNull(active).read(b,o,n)
            override fun getUri()=active?.uri
            override fun getResponseHeaders()=active?.responseHeaders?:emptyMap()
            override fun close(){active?.close();active=null}
        }
    }

    private fun eligible(p:ExoPlayer):MediaItem? {
        val item=p.currentMediaItem?:return null
        val config=item.localConfiguration?:return null
        if(!SegmentWindowPolicy.allowedUri(config.uri,config.uri)||config.drmConfiguration!=null||
            WebAddress.wishes(item.mediaId).isNotEmpty()||p.isCurrentMediaItemLive||p.isCurrentMediaItemDynamic||
            p.duration<=0||p.currentTracks.groups.any{g->(0 until g.length).any{g.getTrackFormat(it).drmInitData!=null}})return null
        // Avoid speculative downloads of all ABR renditions, AES keys and alternate subtitles.
        val known=when(val m=p.currentManifest){
            is HlsManifest->m.mediaPlaylist.hasEndTag&&m.mediaPlaylist.protectionSchemes==null&&
                m.multivariantPlaylist.variants.size==1&&m.multivariantPlaylist.audios.size<=1&&
                m.multivariantPlaylist.subtitles.isEmpty()&&m.mediaPlaylist.segments.none{it.fullSegmentEncryptionKeyUri!=null}
            is DashManifest->!m.dynamic&&m.periodCount==1&&m.getPeriod(0).adaptationSets.all{
                it.representations.size==1&&it.representations.all{r->r.format.drmInitData==null}}
            else->false
        }
        return item.takeIf{known}
    }
    fun tick(p:ExoPlayer,visible:Boolean,privatePlayback:Boolean,now:Long){
        if(!visible||privatePlayback||!permitted()||!p.isPlaying||p.playbackState!=Player.STATE_READY||p.totalBufferedDuration<8_000){
            if(task!=null)ArneDiagnostics.log.event(Event.PREFETCH_CANCEL,Purpose.PREFETCH,Reason.NOT_READY)
            cancel();return
        }
        val item=eligible(p)?:run{ArneDiagnostics.log.event(Event.BLOCK,Purpose.PREFETCH,Reason.INELIGIBLE);cancel();return}
        val root=item.localConfiguration!!.uri
        val duration=SegmentWindowPolicy.usefulWindowMs(settings.networkMode,p.totalBufferedDuration)
        if(duration<=0){cancel();return}
        val from=p.bufferedPosition.coerceAtLeast(p.currentPosition)
        if(from>=p.duration-1000)return
        val remaining=p.duration-from
        val window=from/10_000
        if(task!=null||now-lastTime<5000||(lastRoot==root&&lastWindow==window))return
        lastTime=now;lastRoot=root;lastWindow=window
        val t=Task(root,window);task=t
        ArneDiagnostics.log.event(Event.PREFETCH_START,Purpose.PREFETCH,value=minOf(duration,remaining))
        control.execute{
            try{
                if(t.stopped.get()||!permitted())return@execute
                val s=session?.takeIf{it.root==root}?:Session(root,UUID.randomUUID().toString(),AdaptiveSegmentCache.get(app)).also{session=it}
                val budget=AtomicLong(SegmentWindowPolicy.MAX_BYTES)
                val upstream=DataSource.Factory{
                    val delegate=StrictNetworkSource(app,PlaybackNetworkMode.WIFI_ONLY,emptyMap(),Purpose.PREFETCH){
                        !t.stopped.get()&&permitted()
                    }
                    object:DataSource by delegate{
                        override fun open(spec:DataSpec):Long{
                            if(t.stopped.get()||!permitted()||!SegmentWindowPolicy.allowedUri(root,spec.uri)||
                                spec.httpRequestHeaders.isNotEmpty())throw IOException("Speculative request blocked")
                            return delegate.open(spec)
                        }
                        override fun read(buffer:ByteArray,offset:Int,length:Int):Int{
                            if(length==0)return 0
                            val reserved=budget.getAndUpdate{(it-length).coerceAtLeast(0)}.coerceAtMost(length.toLong()).toInt()
                            if(reserved<=0||t.stopped.get()){
                                ArneDiagnostics.log.event(Event.BLOCK,Purpose.PREFETCH,if(t.stopped.get())Reason.CANCELLED else Reason.BUDGET)
                                throw IOException("Prefetch budget exhausted")
                            }
                            val n=delegate.read(buffer,offset,reserved)
                            budget.addAndGet(reserved-maxOf(n,0).toLong())
                            return n
                        }
                    }
                }
                val factory=cacheFactory(s,upstream,Purpose.PREFETCH)
                val downloader=when(Util.inferContentType(root)){
                    C.CONTENT_TYPE_HLS->HlsDownloader.Factory(factory).setExecutor(workers)
                        .setStartPositionUs(from*1000).setDurationUs(minOf(duration,remaining)*1000).create(item)
                    C.CONTENT_TYPE_DASH->DashDownloader.Factory(factory).setExecutor(workers)
                        .setStartPositionUs(from*1000).setDurationUs(minOf(duration,remaining)*1000).create(item)
                    else->return@execute
                }
                t.downloader=downloader
                if(t.stopped.get()||!permitted())return@execute
                downloader.download(null)
                ArneDiagnostics.log.event(Event.PREFETCH_END,Purpose.PREFETCH,value=SegmentWindowPolicy.MAX_BYTES-budget.get())
            }catch(_:Exception){ArneDiagnostics.log.event(if(t.stopped.get())Event.PREFETCH_CANCEL else Event.BLOCK,Purpose.PREFETCH,if(t.stopped.get())Reason.CANCELLED else Reason.IO)}
            finally{t.downloader=null;if(task===t)task=null}
        }
    }
    fun cancel(){task?.cancel()}
    fun discontinuity(){cancel();session=null;lastRoot=null;lastWindow=-1;lastTime=0}
    fun close(){closed=true;discontinuity();control.shutdownNow();workers.shutdownNow()}
}

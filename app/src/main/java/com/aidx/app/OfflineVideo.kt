@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aidx.app

import com.aidx.app.ArneTelemetry.*

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.File
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex

/** User-selected offline export, independent of playback. One bounded private
 * resume slot, strong ETag and exact validated ranges; ordinary single-stream
 * fallback when the server cannot provide a stable representation. */
internal object OfflineVideo {
    const val MAX_BYTES = OfflinePieces.MAX
    private val slot = Mutex()
    private fun root(context:Context)=File(context.noBackupFilesDir,"arne-offline-resume-v1")
    fun discard(context:Context):Boolean {
        if(!slot.tryLock())return false
        try{return root(context).deleteRecursively()}finally{slot.unlock()}
    }
    fun supported(address:String):Boolean = runCatching {
        val uri=java.net.URI(address)
        uri.scheme.equals("https",true) && uri.userInfo==null &&
            AdaptiveWorkers.publicHost(uri.host.orEmpty(),uri.rawQuery!=null) &&
            VideoFiles.isVideo(address) && WebAddress.wishes(address).isEmpty()
    }.getOrDefault(false)

    suspend fun save(context:Context,address:String,destination:Uri,progress:suspend (Int)->Unit) {
        require(supported(address) && !Incognito.on)
        if(!slot.tryLock())throw IOException("Another offline export is active")
        val job=currentCoroutineContext()
        val app=context.applicationContext
        val settings=AppSettings(app)
        val cm=app.getSystemService(ConnectivityManager::class.java)
        val mode=settings.networkMode
        fun check() {
            job.ensureActive()
            if(Incognito.on || settings.networkMode!=mode || (settings.askMobile && cm.isActiveNetworkMetered))
                throw IOException("Network or privacy policy blocks export")
        }
        fun source():DataSource = if(mode.strict) StrictNetworkSource(app,mode,emptyMap(),Purpose.OFFLINE)
            else DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(false).createDataSource().also {
                it.addTransferListener(object:TransferListener {
                    private var stats:ArneTelemetry.Attempt?=null
                    override fun onTransferInitializing(source:DataSource,dataSpec:DataSpec,isNetwork:Boolean) {}
                    override fun onTransferStart(source:DataSource,dataSpec:DataSpec,isNetwork:Boolean) {
                        if(isNetwork)stats=ArneDiagnostics.log.begin(Route.DEFAULT,Purpose.OFFLINE)
                    }
                    override fun onBytesTransferred(source:DataSource,dataSpec:DataSpec,isNetwork:Boolean,bytesTransferred:Int) { stats?.payload(bytesTransferred) }
                    override fun onTransferEnd(source:DataSource,dataSpec:DataSpec,isNetwork:Boolean) {stats?.close();stats=null}
                })
            }
        fun code(s:DataSource):Int = when(s) {
            is DefaultHttpDataSource -> s.responseCode
            is StrictNetworkSource -> s.responseCode
            else -> -1
        }
        fun request(uri:Uri,at:Long,n:Long,tag:String?=null):DataSpec =
            DataSpec.Builder().setUri(uri).setPosition(at).setLength(n)
                .setHttpRequestHeaders(if(tag==null)mapOf("Accept-Encoding" to "identity") else mapOf("Accept-Encoding" to "identity","If-Range" to tag)).build()
        try {
            check()
            val original=Uri.parse(address)
            val probe=source()
            val inspected=try {
                probe.open(request(original,0,2))
                val actual=probe.uri ?: original
                if(actual!=original || !supported(actual.toString()))null
                else RangeIdentity.inspect(code(probe),probe.responseHeaders,0,2)
                    ?.takeIf{NativeRangePolicy.valid(code(probe),probe.responseHeaders,0,2,it)}
            }catch(_:IOException){null}finally{runCatching{probe.close()}}
            if(inspected==null) {
                ArneDiagnostics.log.event(Event.FALLBACK,Purpose.OFFLINE,Reason.RANGE_REJECTED)
                // No trusted range identity: do not reuse earlier bytes.
                root(app).deleteRecursively()
                val temp=File.createTempFile("offline-",".part",app.cacheDir)
                val stream=source()
                try {
                    check()
                    val size=stream.open(request(original,0,C.LENGTH_UNSET.toLong()))
                    if(size !in 1..MAX_BYTES || size>app.cacheDir.usableSpace || stream.uri?.scheme!="https")
                        throw IOException("Only known-size HTTPS videos up to 1 GiB can be exported")
                    var done=0L;var last=-1
                    temp.outputStream().use { out ->
                        val b=ByteArray(65536)
                        while(done<size){
                            check();val n=stream.read(b,0,minOf(b.size.toLong(),size-done).toInt())
                            if(n<=0)throw IOException("Video ended early")
                            out.write(b,0,n);done+=n
                            val pc=(done*95/size).toInt()
                            if(pc!=last){last=pc;progress(pc)}
                        }
                    }
                    stream.close();check()
                    app.contentResolver.openOutputStream(destination,"wt")?.use { out ->
                        temp.inputStream().use { input ->
                            val b=ByteArray(65536)
                            while(true){check();val n=input.read(b);if(n<0)break;out.write(b,0,n)}
                        }
                    }?:throw IOException("Cannot write destination")
                }finally{runCatching{stream.close()};temp.delete()}
            }else{
                val size=inspected.total
                if(size !in 1..MAX_BYTES)throw IOException("Offline file exceeds 1 GiB")
                val pieces=OfflinePieces(root(app),OfflinePieces.identity(address,inspected.etag,size),size)
                var at=0L
                var last=-1
                while(at<size) {
                    check()
                    val n=pieces.length(at)
                    val retained=pieces.read(at)
                    if(retained!=null) ArneDiagnostics.log.event(Event.CACHE_HIT,Purpose.OFFLINE,value=retained.size.toLong())
                    else {
                        val reusable = settings.rangeCache && !mode.strict && !Incognito.on
                        val key = if(reusable) PlaybackRangeCache.key(address,inspected.etag,size,at,n) else null
                        RangeFlights.use(key,-1,::check) {
                            val cached=key?.let{PlaybackRangeCache.get(app,it,n)}
                            if(cached!=null){
                                ArneDiagnostics.log.event(Event.CACHE_HIT,Purpose.OFFLINE,value=cached.size.toLong())
                                check();pieces.write(at,cached)
                            }else{
                                if(key!=null)ArneDiagnostics.log.event(Event.CACHE_MISS,Purpose.OFFLINE)
                                if(app.noBackupFilesDir.usableSpace<n.toLong()+65536)throw IOException("Not enough space")
                                val stream=source()
                                val bytes=ByteArray(n)
                                try {
                                    stream.open(request(original,at,n.toLong(),inspected.etag))
                                    if(stream.uri!=original || RangeIdentity.inspect(code(stream),stream.responseHeaders,at,n.toLong())!=inspected ||
                                        !NativeRangePolicy.valid(code(stream),stream.responseHeaders,at,n,inspected))throw RangeRejected()
                                    var got=0
                                    while(got<n){check();val k=stream.read(bytes,got,n-got);if(k<=0)throw IOException("Range ended early");got+=k}
                                    check()
                                    pieces.write(at,bytes)
                                    if(key!=null)PlaybackRangeCache.put(app,key,bytes)
                                }catch(e:RangeRejected){pieces.discard();throw e}
                                finally{runCatching{stream.close()}}
                            }
                        }
                    }
                    at+=n
                    val pc=(at*95/size).toInt()
                    if(pc!=last){last=pc;progress(pc)}
                }
                check()
                app.contentResolver.openOutputStream(destination,"wt")?.use { out ->
                    var pos=0L
                    while(pos<size){check();val bytes=pieces.read(pos)?:throw IOException("Saved range damaged; retry export");out.write(bytes);pos+=bytes.size}
                }?:throw IOException("Cannot write destination")
                pieces.discard()
            }
            progress(100)
        }finally{
            if(Incognito.on)root(app).deleteRecursively()
            slot.unlock()
            ArneDiagnostics.log.flush(true)
        }
    }
}

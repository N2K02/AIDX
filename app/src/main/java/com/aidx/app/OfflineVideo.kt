@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.aidx.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import java.io.File
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Explicit, bounded progressive-video export. The complete file is staged before writing
 * the user-selected document. No live capture, credentials, DRM bypass or stored URL. */
internal object OfflineVideo {
    const val MAX_BYTES = 1024L * 1024 * 1024
    fun supported(address:String):Boolean = runCatching {
        val uri=java.net.URI(address)
        uri.scheme.equals("https",true) && uri.userInfo==null &&
            AdaptiveWorkers.publicHost(uri.host.orEmpty(),uri.rawQuery!=null) &&
            VideoFiles.isVideo(address) && WebAddress.wishes(address).isEmpty()
    }.getOrDefault(false)

    suspend fun save(context:Context,address:String,destination:Uri,progress:suspend (Int)->Unit) {
        require(supported(address) && !Incognito.on)
        val job=currentCoroutineContext()
        val app=context.applicationContext
        val settings=AppSettings(app)
        val cm=app.getSystemService(ConnectivityManager::class.java)
        fun check() {
            job.ensureActive()
            if(Incognito.on || (settings.askMobile && cm.isActiveNetworkMetered))
                throw IOException("Network or privacy policy blocks export")
        }
        check()
        val temp=File.createTempFile("offline-",".part",app.cacheDir)
        val source=RoutingDataSource.Factory(app,NetMeter()).createDataSource()
        try {
            val size=source.open(DataSpec(Uri.parse(address)))
            if(size !in 1..MAX_BYTES || size > app.cacheDir.usableSpace)
                throw IOException("Only known-size videos up to 1 GiB with available space can be exported")
            var done=0L
            var last=-1
            temp.outputStream().use { out ->
                val b=ByteArray(65536)
                while(done<size) {
                    check()
                    val n=source.read(b,0,minOf(b.size.toLong(),size-done).toInt())
                    if(n==C.RESULT_END_OF_INPUT||n<=0)throw IOException("Video ended early")
                    out.write(b,0,n);done+=n
                    val percent=(done*95/size).toInt()
                    if(percent!=last){last=percent;progress(percent)}
                }
            }
            if(temp.length()!=size)throw IOException("Incomplete file")
            source.close()
            check()
            app.contentResolver.openOutputStream(destination,"wt")?.use { out ->
                temp.inputStream().use { input ->
                    val b=ByteArray(65536)
                    while(true){check();val n=input.read(b);if(n<0)break;out.write(b,0,n)}
                }
            } ?: throw IOException("Cannot write destination")
            progress(100)
        } finally { runCatching{source.close()};temp.delete() }
    }
}

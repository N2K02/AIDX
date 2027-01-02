@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.aidx.app

import com.aidx.app.ArneTelemetry.*

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import java.io.Closeable
import java.io.IOException
import java.util.EnumSet
import java.util.concurrent.TimeUnit

internal data class SmbEntry(val name: String, val folder: Boolean, val bytes: Long)

/** One open connection to a shared folder. */
internal class SmbLink private constructor(private val client: SMBClient, private val connection: Connection, val share: DiskShare) : Closeable {
    override fun close() {
        runCatching { share.close() }
        runCatching { connection.close(true) }
        runCatching { client.close() }
    }

    fun list(path: String): List<SmbEntry> = share.list(path.replace('/', '\\')).mapNotNull {
        val folder = it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L
        val hidden = it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_HIDDEN.value != 0L
        if (it.fileName == "." || it.fileName == ".." || hidden || (!folder && !VideoFiles.isVideo(it.fileName))) null
        else SmbEntry(it.fileName, folder, it.endOfFile)
    }.sortedWith(compareByDescending<SmbEntry> { it.folder }.thenBy { it.name.lowercase() })

    /** Names of all files in a folder. */
    fun names(path: String): List<String> = share.list(path.replace('/', '\\')).filter { it.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value == 0L }.map { it.fileName }

    fun open(path: String): File = share.openFile(path, EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null)

    companion object {
        fun connect(server: SmbServer, password: String): SmbLink {
            val client = SMBClient(SmbConfig.builder().withTimeout(15, TimeUnit.SECONDS).withSoTimeout(20, TimeUnit.SECONDS).build())
            try {
                val connection = client.connect(server.host)
                val who = if (server.user.isEmpty()) AuthenticationContext.guest() else AuthenticationContext(server.user, password.toCharArray(), server.domain)
                val share = connection.authenticate(who).connectShare(server.share) as? DiskShare ?: throw IOException("Not a file share")
                return SmbLink(client, connection, share)
            } catch (e: Exception) {
                runCatching { client.close() }
                throw if (e is IOException) e else IOException(e.message ?: "Could not connect", e)
            }
        }
    }
}

/** Streams a file from a share with random access, so seeking works. */
internal class SmbDataSource(context: Context) : BaseDataSource(true) {
    private val store = SmbStore(context)
    private var uri: Uri? = null
    private var link: SmbLink? = null
    private var file: File? = null
    private var at = 0L
    private var left = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        try {
            val p = SmbPath.parse(dataSpec.uri.toString()) ?: throw IOException("Bad share address")
            val server = store.find(p.host, p.share, p.user) ?: SmbServer(p.host, p.share, p.user)
            val l = SmbLink.connect(server, store.password(server)).also { link = it }
            val f = l.open(p.path).also { file = it }
            val size = f.fileInformation.standardInformation.endOfFile
            if (dataSpec.position > size) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            at = dataSpec.position
            left = if (dataSpec.length == C.LENGTH_UNSET.toLong()) size - at else minOf(dataSpec.length, size - at)
        } catch (e: DataSourceException) {
            throw e
        } catch (e: Exception) {
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        }
        opened = true
        transferStarted(dataSpec)
        return left
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (left <= 0) return C.RESULT_END_OF_INPUT
        val n = try {
            checkNotNull(file).read(buffer, at, offset, minOf(length.toLong(), left).toInt())
        } catch (e: Exception) {
            throw DataSourceException(e, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        }
        if (n <= 0) return C.RESULT_END_OF_INPUT
        at += n
        left -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        runCatching { file?.close() }
        link?.close()
        file = null
        link = null
        uri = null
        if (opened) { opened = false; transferEnded() }
    }
}

/** Sends smb addresses to [SmbDataSource], web files to [SwiftSource] when a [meter] is given, and everything else to Media3's standard source. */
internal class RoutingDataSource(private val context: Context, private val meter: NetMeter? = null, private val wishes: Map<String, String> = emptyMap(), private val originalProgressive:Uri?=null, private val foreground: ()->Boolean = {false}) : DataSource {
    /** No [meter] for adaptive streams: they come in small pieces and measure the network themselves. */
    class Factory(private val context: Context, private val meter: NetMeter? = null, private val wishes: Map<String, String> = emptyMap(), private val originalProgressive:Uri?=null, private val foreground: ()->Boolean = {false}) : DataSource.Factory { override fun createDataSource() = RoutingDataSource(context.applicationContext, meter, wishes, originalProgressive, foreground) }

    private val listeners = ArrayList<TransferListener>()
    private var active: DataSource? = null
    private var stats:ArneTelemetry.Attempt?=null

    override fun addTransferListener(transferListener: TransferListener) { listeners += transferListener }
    override fun open(spec: DataSpec): Long {
        val asked = spec.uri.toString()
        val own = wishes.ifEmpty { WebAddress.wishes(asked) }
        val dataSpec = if (WebAddress.plain(asked) == asked) spec else spec.withUri(Uri.parse(WebAddress.plain(asked)))
        val mode = AppSettings(context).networkMode
        val web = dataSpec.uri.scheme?.lowercase() in listOf("http", "https")
        val source: DataSource = if (web && mode.strict) StrictNetworkSource(context, mode, own)
            else if (dataSpec.uri.scheme.equals("smb", true)) SmbDataSource(context)
            else if (meter != null && own.isEmpty() && dataSpec.uri.scheme?.lowercase() in listOf("http", "https") && dataSpec.length == C.LENGTH_UNSET.toLong()) SwiftSource(context,meter,ProgressiveRequestPolicy.exactOriginal(originalProgressive?.toString(),dataSpec.uri.toString()),foreground)
            else DefaultDataSource.Factory(context, WebSource.factory(own)).createDataSource()
        listeners.forEach(source::addTransferListener)
        active = source
        if(web && source !is StrictNetworkSource && source !is SwiftSource) {
            stats=ArneDiagnostics.log.begin(Route.DEFAULT,Purpose.PLAYBACK)
        }
        return try {source.open(dataSpec)}catch(e:Exception){stats?.close();stats=null;throw e}
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        checkNotNull(active).read(buffer, offset, length).also { stats?.payload(it) }
    override fun getUri(): Uri? = active?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders ?: emptyMap()
    override fun close() { try { active?.close() } finally { active=null;stats?.close();stats=null } }
}

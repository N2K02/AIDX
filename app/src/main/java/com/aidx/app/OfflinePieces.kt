package com.aidx.app

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/** One private resume slot. Only complete pieces with a matching digest are reused.
 * The key binds the representation, not a stored raw URL. Caller serializes access. */
internal class OfflinePieces(private val root: File, val identity: String, val total: Long) {
    companion object {
        const val PIECE = 2 * 1024 * 1024
        const val MAX = 1024L * 1024 * 1024
        private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        fun identity(address:String, etag:String, total:Long):String =
            digest("$address\u0000$etag\u0000$total".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private val dir: File
    init {
        require(identity.matches(Regex("[0-9a-f]{64}")) && total in 1..MAX)
        if (!root.isDirectory && !root.mkdirs()) throw IOException("Cannot create resume folder")
        // A different representation or URL replaces the one retained job.
        root.listFiles()?.forEach { if(it.name!=identity && !it.deleteRecursively()) throw IOException("Cannot clear old resume slot") }
        dir=File(root,identity)
        if(!dir.isDirectory && !dir.mkdirs())throw IOException("Cannot create resume slot")
        dir.listFiles()?.forEach { if(it.name.endsWith(".tmp"))it.delete() }
    }
    fun length(at:Long):Int {
        require(at>=0 && at<total && at%PIECE==0L)
        return minOf(PIECE.toLong(),total-at).toInt()
    }
    private fun file(at:Long)=File(dir,"$at.part")
    fun read(at:Long):ByteArray? {
        val n=length(at)
        val f=file(at)
        return try {
            if(f.length()!=n.toLong()+32){f.delete();null}
            else {
                val all=f.readBytes()
                if(all.size!=n+32){f.delete();null}
                else {
                    val bytes=all.copyOfRange(32,all.size)
                    if(!MessageDigest.isEqual(all.copyOfRange(0,32),digest(bytes))){f.delete();null}
                    else bytes
                }
            }
        }catch(_:IOException){null}
    }
    fun write(at:Long,bytes:ByteArray) {
        require(bytes.size==length(at))
        val tmp=File(dir,"$at.tmp")
        try {
            FileOutputStream(tmp).use { out -> out.write(digest(bytes));out.write(bytes);out.fd.sync() }
            if(!tmp.renameTo(file(at)))throw IOException("Cannot commit complete piece")
        }finally{tmp.delete()}
    }
    fun discard(){dir.deleteRecursively()}
}

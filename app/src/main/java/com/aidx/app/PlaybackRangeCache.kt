package com.aidx.app

import android.content.Context
import java.io.File
import java.security.MessageDigest

/** Complete validated ranges only, bounded private disk storage. */
internal object PlaybackRangeCache {
    const val LIMIT = 128L * 1024 * 1024
    private const val MAX_RANGE = 2 * 1024 * 1024
    private fun hash(bytes:ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun hex(bytes:ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    fun key(url:String,tag:String,total:Long,start:Long,length:Int):String =
        hex(hash("$url\u0000$tag\u0000$total\u0000$start\u0000$length".toByteArray(Charsets.UTF_8)))
    private fun dir(context:Context) = File(context.cacheDir,"arne-ranges-v1")
    private fun valid(k:String) = k.length==64 && k.all{it in '0'..'9'||it in 'a'..'f'}
    @Synchronized fun get(context:Context,key:String,length:Int):ByteArray? {
        if(!valid(key)||length !in 1..MAX_RANGE)return null
        return runCatching {
            val file=File(dir(context),key)
            if(file.length()!=length.toLong()+32){file.delete();return null}
            val all=file.readBytes()
            if(all.size!=length+32){file.delete();return null}
            val bytes=all.copyOfRange(32,all.size)
            if(!MessageDigest.isEqual(all.copyOfRange(0,32),hash(bytes))){file.delete();return null}
            file.setLastModified(System.currentTimeMillis());bytes
        }.getOrNull()
    }
    @Synchronized fun put(context:Context,key:String,bytes:ByteArray) {
        if(!valid(key)||bytes.size !in 1..MAX_RANGE||Incognito.on||!AppSettings(context).rangeCache)return
        runCatching {
            val root=dir(context);root.mkdirs()
            val target=File(root,key);val tmp=File.createTempFile("range-",".part",root)
            try {
                tmp.outputStream().use { it.write(hash(bytes));it.write(bytes) }
                if(!tmp.renameTo(target))return
                var used=root.listFiles()?.sumOf{it.length()}?:0L
                root.listFiles()?.sortedBy{it.lastModified()}?.forEach{if(used>LIMIT){val n=it.length();if(it.delete())used-=n}}
            } finally { tmp.delete() }
        }
    }
    @Synchronized fun clear(context:Context){runCatching{dir(context).deleteRecursively()}}
}

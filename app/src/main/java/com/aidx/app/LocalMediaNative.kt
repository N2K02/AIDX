package com.aidx.app

import android.util.Log

/** Numeric app-owned local media index and timeline operations. No remote
 * requests, strings, keys, Android handles or retained state cross JNI. */
internal object LocalMediaNative {
    private external fun hashNative(size:Long,first:ByteArray,last:ByteArray):LongArray?
    private external fun orderNative(flags:IntArray,downloads:IntArray):IntArray?
    private external fun nextNative(watched:IntArray,ranks:IntArray):Int
    private external fun ruleNative(op:Int,a:Long,b:Long,c:Long,flags:Int):Long
    private val ready by lazy {
        try{
            System.loadLibrary("aidx")
            val yes=hashNative(131072,ByteArray(65536){-1},ByteArray(65536))?.contentEquals(longArrayOf(122880))==true&&
                orderNative(intArrayOf(0,1,3,1,0),intArrayOf(8,4,99,4,8))?.contentEquals(intArrayOf(1,3,2,0,4))==true&&
                nextNative(intArrayOf(0,1,0),intArrayOf(3,-1,2))==2&&ruleNative(0,0,0,0,0)==500L
            if(yes)runCatching{Log.i("AIDX-AI","RUST_LOCAL_MEDIA_DOMAIN_OK")}
            yes
        }catch(_:LinkageError){false}catch(_:SecurityException){false}
    }
    fun verified():Boolean=ready
    fun hash(size:Long,first:ByteArray,last:ByteArray):Long?{
        if(size<131072||first.size!=65536||last.size!=65536||!ready)return null
        return try{hashNative(size,first,last)?.singleOrNull()}catch(_:LinkageError){null}catch(_:SecurityException){null}
    }
    fun order(list:List<FoundSubtitle>):List<FoundSubtitle>?{
        if(list.size !in 16..4096||!ready)return null
        val flags=IntArray(list.size){i->(if(list[i].exact)1 else 0) or (if(list[i].machine)2 else 0)}
        val downloads=IntArray(list.size){list[it].downloads}
        val out=try{orderNative(flags,downloads)}catch(_:LinkageError){null}catch(_:SecurityException){null}?:return null
        val seen=BooleanArray(list.size)
        if(out.size!=list.size)return null
        for(i in out){if(i !in list.indices||seen[i])return null;seen[i]=true}
        return out.map{list[it]}
    }
    fun next(watched:IntArray,ranks:IntArray):Int?{
        if(watched.size !in 1..4096||ranks.size!=watched.size||!ready)return null
        val i=try{nextNative(watched,ranks)}catch(_:LinkageError){-2}catch(_:SecurityException){-2}
        return i.takeIf{it==-1||it in watched.indices&&watched[it]==0}
    }
    fun rule(op:Int,a:Long,b:Long=0,c:Long=0,flags:Int=0):Long?{
        if(!ready)return null
        val value=try{ruleNative(op,a,b,c,flags)}catch(_:LinkageError){-2L}catch(_:SecurityException){-2L}
        return value.takeIf{when(op){0->it==-1L||it in 500L..60000L;1->it in 0L..2L;2->it==-1L||it==a;3->it==-1L||it>=a;4->it in 0L..1L;5->it in 0L..Int.MAX_VALUE.toLong();else->false}}
    }
}

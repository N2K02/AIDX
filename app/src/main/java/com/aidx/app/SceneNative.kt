package com.aidx.app

import android.util.Log

/** Numeric frames and timestamps only; Android retains bitmap/media ownership. */
internal object SceneNative {
    private external fun describeNative(px:IntArray,w:Int,h:Int):FloatArray?
    private external fun startsNative(times:LongArray,features:FloatArray,duration:Long):LongArray?
    private val ready by lazy {
        try {
            System.loadLibrary("aidx")
            val px=IntArray(24){if(it%2==0)0xCC8844 else 0x114488}
            val expected=SceneRules.describeReference(px,6,4)
            val actual=describeNative(px,6,4)
            val times=LongArray(240){it*5000L}
            val features=FloatArray(240*70){i->if(i%70==(i/70/60)%4)1f else 0f}
            val ok=actual?.contentEquals(expected)==true &&
                startsNative(times,features,1_200_000)?.contentEquals(longArrayOf(0,300000,600000,900000))==true
            if(ok)runCatching{Log.i("AIDX-AI","RUST_SCENE_ANALYSIS_PARITY_OK")}
            ok
        }catch(_:LinkageError){false}catch(_:SecurityException){false}
    }
    fun verified():Boolean=ready
    fun describe(px:IntArray,w:Int,h:Int):FloatArray? {
        if(w<=0||h<=0||w.toLong()*h!=px.size.toLong()||px.size !in 1..65536||!ready)return null
        return try{describeNative(px,w,h)?.takeIf{it.size==70&&it.all{v->v.isFinite()&&v>=0f}}}
        catch(_:LinkageError){null}catch(_:SecurityException){null}
    }
    fun starts(pictures:List<Pair<Long,FloatArray>>,duration:Long):List<Long>? {
        if(pictures.size !in 12..1024||duration<0||pictures.any{it.second.size!=70}||!ready)return null
        val times=LongArray(pictures.size)
        val features=FloatArray(pictures.size*70)
        for(i in pictures.indices){times[i]=pictures[i].first;pictures[i].second.copyInto(features,i*70)}
        val result=try{startsNative(times,features,duration)}catch(_:LinkageError){null}catch(_:SecurityException){null}?:return null
        if(result.size>SceneRules.MOST||result.isNotEmpty()&&(result[0]!=0L||result.any{it !in 0..duration}
               ||result.indices.drop(1).any{result[it]<result[it-1]}))return null
        return result.toList()
    }
}

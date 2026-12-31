package com.aidx.app

import dev.n2k02.networkcore.StreamingPlanner

/** The exact pinned Rust core makes the final range-validation decision. */
internal object NativeRangePolicy {
    fun valid(code:Int,headers:Map<String,List<String>>,start:Long,length:Int,identity:RangeIdentity):Boolean {
        if(length<=0||start<0||start>Long.MAX_VALUE-length)return false
        fun header(name:String):String? = headers.entries.filter{it.key.equals(name,true)}.flatMap{it.value}.singleOrNull()
        return StreamingPlanner.validRange(code,header("Content-Range")?:return false,
            header("Content-Length")?.toLongOrNull()?:return false,header("Content-Encoding").orEmpty(),
            start,start+length,identity.total,header("ETag")?:return false,identity.etag)
    }
}

internal object AdaptivePrefetch {
    /** VOD prebuffer ceiling within Media3's allocator and live/DRM safeguards. */
    fun limitMs(mode:PlaybackNetworkMode,constrained:Boolean):Long =
        if(constrained) 10_000 else when(mode) {
            PlaybackNetworkMode.ECO -> 15_000
            PlaybackNetworkMode.INTELLIGENT -> 35_000
            PlaybackNetworkMode.TURBO -> 50_000
            PlaybackNetworkMode.WIFI_ONLY, PlaybackNetworkMode.MOBILE_ONLY -> 25_000
        }
}

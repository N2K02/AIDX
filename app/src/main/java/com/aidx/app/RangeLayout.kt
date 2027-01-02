package com.aidx.app
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/** Startup remains a small read; later pieces align to the offline journal's
 * exact boundaries so that playback and offline export can reuse cached ranges. */
internal object RangeLayout {
    fun length(at:Long,end:Long,first:Boolean,piece:Int):Int {
        require(at>=0&&end>at&&piece>0)
        val boundary=piece-(at%piece).toInt()
        return minOf(end-at,boundary.toLong(),if(first)SwiftReader.FIRST.toLong() else piece.toLong()).toInt()
    }
}
/** Bounded striped single-flight. Playback never waits indefinitely on export.
 * The offline path waits cooperatively; both recheck the cache after acquiring. */
internal object RangeFlights {
    private val stripes=Array(32){ReentrantLock(true)}
    fun <T> use(key:String?,waitMs:Long,check:()->Unit={},action:()->T):T{
        if(key==null)return action()
        val lock=stripes[(key.hashCode() and Int.MAX_VALUE)%stripes.size]
        val start=System.nanoTime()
        while(true){
            check()
            if(lock.tryLock(100,TimeUnit.MILLISECONDS)){
                try{check();return action()}finally{lock.unlock()}
            }
            if(waitMs>=0&&TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)>=waitMs)return action()
        }
    }
}

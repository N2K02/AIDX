package com.aidx.app

/** Local playback policy; mobile boost is independently opt-in. */
internal enum class PlaybackNetworkMode(val label: String,val workers: Int) {
    ECO("Eco",1), INTELLIGENT("Intelligent",4), TURBO("Turbo",6),
    WIFI_ONLY("Wi-Fi only",1), MOBILE_ONLY("Mobile only",1);
    val strict: Boolean get() = this == WIFI_ONLY || this == MOBILE_ONLY
    val permitsBoost: Boolean get() = this == INTELLIGENT || this == TURBO
}
internal object BoostQuota {
    const val DAILY = 1_000_000_000L
    const val MONTHLY = 5_000_000_000L
    data class Record(val day:String,val month:String,val daily:Long,val monthly:Long)
    fun remaining(old:Record,today:String):Long {
        if(old.daily<0||old.monthly<0||today<old.day||old.month!=old.day.take(7))return 0
        val d=if(today==old.day)old.daily else 0
        val m=if(today.take(7)==old.month)old.monthly else 0
        if(d>DAILY||m>MONTHLY)return 0
        return minOf(DAILY-d,MONTHLY-m)
    }
    fun reserve(old:Record,today:String,n:Long):Record? {
        if(n<=0||old.daily<0||old.monthly<0||today<old.day||old.month!=old.day.take(7))return null
        val month=today.take(7)
        val d=if(today==old.day)old.daily else 0
        val m=if(month==old.month)old.monthly else 0
        if(d>DAILY||m>MONTHLY||n>DAILY-d||n>MONTHLY-m)return null
        return Record(today,month,d+n,m+n)
    }
}

/** One step per completed piece; do not add workers above demand or thermal headroom. */
internal object AdaptiveWorkers {
    fun next(current:Int,cap:Int,speed:Long,need:Long,constrained:Boolean):Int {
        val max=cap.coerceIn(1,6)
        val now=current.coerceIn(1,max)
        if(constrained)return 1
        if(need<=0||speed<=0)return (now+1).coerceAtMost(max)
        if(speed>=need && speed-need>=need/2)return (now-1).coerceAtLeast(1)
        if(speed<need)return (now+1).coerceAtMost(max)
        return now
    }
    /** Do not send local, literal-IP or query-bearing URLs to the secondary network. */
    fun publicHost(host:String,hasQuery:Boolean):Boolean{
        val h=host.lowercase().trimEnd('.')
        return !hasQuery&&h.length<=253&&h.contains('.')&&h.last().isLetter()&&
            h.split('.').all{it.isNotEmpty()&&it.length<=63&&it.first().isLetterOrDigit()&&it.last().isLetterOrDigit()&&it.all{c->c in 'a'..'z'||c in '0'..'9'||c=='-'}}&&
            listOf(".local",".localhost",".lan",".home",".internal",".test",".invalid",".example",".onion",".arpa").none{h.endsWith(it)}
    }
}

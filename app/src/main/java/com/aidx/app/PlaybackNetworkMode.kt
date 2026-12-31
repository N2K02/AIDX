package com.aidx.app

/** Local playback policy; mobile boost is independently opt-in. */
internal enum class PlaybackNetworkMode(val label: String,val workers: Int) {
    ECO("Eco",1), INTELLIGENT("Intelligent",4), TURBO("Turbo",6)
}
internal object BoostQuota {
    const val DAILY = 1_000_000_000L
    const val MONTHLY = 5_000_000_000L
    data class Record(val day:String,val month:String,val daily:Long,val monthly:Long)
    fun reserve(old:Record,today:String,n:Long):Record? {
        if(n<=0||old.daily<0||old.monthly<0||today<old.day||old.month!=old.day.take(7))return null
        val month=today.take(7)
        val d=if(today==old.day)old.daily else 0
        val m=if(month==old.month)old.monthly else 0
        if(d>DAILY||m>MONTHLY||n>DAILY-d||n>MONTHLY-m)return null
        return Record(today,month,d+n,m+n)
    }
}

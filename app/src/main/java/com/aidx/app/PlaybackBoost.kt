package com.aidx.app

import com.aidx.app.ArneTelemetry.*

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities as Caps
import android.net.NetworkRequest
import android.os.Build
import android.os.PowerManager
import java.io.Closeable
import java.io.IOException
import java.net.URL
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

/** Experimental platform bridge. Never binds the process or overrides VPN/proxy. */
internal class PlaybackBoost(context:Context):Closeable {
    private val app=context.applicationContext
    private val settings=AppSettings(app)
    private val cm=app.getSystemService(ConnectivityManager::class.java)
    private val pm=app.getSystemService(PowerManager::class.java)
    private val prefs=app.getSharedPreferences("aidx_playback_boost_quota",Context.MODE_PRIVATE)
    private val lock=Any()
    private val busy=AtomicBoolean()
    @Volatile private var closed=false
    @Volatile private var cell:Network?=null
    private var requested=false
    private var active:HttpsURLConnection?=null
    private fun eligible(n:Network?,transport:Int):Boolean {
        val network=n?:return false
        val c=cm.getNetworkCapabilities(network)?:return false
        return c.hasTransport(transport)&&!c.hasTransport(Caps.TRANSPORT_VPN)&&
            c.hasCapability(Caps.NET_CAPABILITY_NOT_VPN)&&c.hasCapability(Caps.NET_CAPABILITY_VALIDATED)&&
            c.hasCapability(Caps.NET_CAPABILITY_INTERNET)&&cm.getLinkProperties(network)?.httpProxy==null&&
            (transport!=Caps.TRANSPORT_CELLULAR||c.hasCapability(Caps.NET_CAPABILITY_NOT_ROAMING)) &&
            (transport!=Caps.TRANSPORT_WIFI||c.hasCapability(Caps.NET_CAPABILITY_NOT_METERED))
    }
    private fun restriction():Reason?=try {
        when {
            closed -> Reason.CANCELLED
            Build.VERSION.SDK_INT<29 -> Reason.UNSUPPORTED
            !settings.networkBoost || settings.askMobile -> Reason.DISABLED
            Incognito.on -> Reason.PRIVATE
            !settings.networkMode.permitsBoost -> Reason.MODE
            !eligible(cm.activeNetwork,Caps.TRANSPORT_WIFI)||cm.defaultProxy!=null||
                cm.allNetworks.any{cm.getNetworkCapabilities(it)?.hasTransport(Caps.TRANSPORT_VPN)==true}||
                cm.restrictBackgroundStatus!=ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED -> Reason.NETWORK_POLICY
            pm.isPowerSaveMode -> Reason.POWER_SAVE
            pm.currentThermalStatus>=PowerManager.THERMAL_STATUS_MODERATE -> Reason.THERMAL
            else -> null
        }
    }catch(_:RuntimeException){Reason.NETWORK_POLICY}
    private fun allowed():Boolean {
        val reason=restriction()
        if(reason!=null)ArneDiagnostics.log.event(Event.BLOCK,Purpose.PLAYBACK,reason)
        return reason==null
    }
    private fun fallback(reason:Reason):Boolean {
        ArneDiagnostics.log.event(Event.FALLBACK,Purpose.PLAYBACK,reason)
        return false
    }
    private fun revoke(n:Network){
        NetworkTransportPool.forget(n)
        val c=synchronized(lock){if(cell!=n)return;cell=null;active}
        runCatching{c?.disconnect()}
    }
    private val callback=object:ConnectivityManager.NetworkCallback(){
        override fun onCapabilitiesChanged(n:Network,c:Caps){
            if(!closed&&allowed()&&eligible(n,Caps.TRANSPORT_CELLULAR))synchronized(lock){if(!closed&&requested)cell=n}
            else revoke(n)
        }
        override fun onLost(n:Network){revoke(n)}
        override fun onUnavailable(){synchronized(lock){requested=false}}
    }
    fun start(){
        if(!allowed())return
        synchronized(lock){
            if(closed||requested)return
            try{
                cm.requestNetwork(NetworkRequest.Builder().addTransportType(Caps.TRANSPORT_CELLULAR)
                    .addCapability(Caps.NET_CAPABILITY_INTERNET).addCapability(Caps.NET_CAPABILITY_NOT_VPN).build(),callback,5000)
                requested=true
            }catch(_:RuntimeException){}
        }
    }
    /** Release the secondary request when Intelligent mode no longer needs it.
     * A live piece is not interrupted merely for an efficiency decision. */
    fun pauseIdle() {
        synchronized(lock) {
            if (closed || busy.get() || !requested) return
            runCatching { cm.unregisterNetworkCallback(callback) }
            requested = false
            cell?.let(NetworkTransportPool::forget)
            cell = null
        }
    }
    private fun reserve(n:Long):Boolean=synchronized(quotaLock){
        try{
            val today=LocalDate.now().toString()
            val day=prefs.getString("day",today)?:return@synchronized false
            val month=prefs.getString("month",day.take(7))?:return@synchronized false
            val next=BoostQuota.reserve(BoostQuota.Record(day,month,prefs.getLong("daily",0),prefs.getLong("monthly",0)),today,n)
                ?:return@synchronized false
            prefs.edit().putString("day",next.day).putString("month",next.month)
                .putLong("daily",next.daily).putLong("monthly",next.monthly).commit()
        }catch(_:RuntimeException){false}
    }
    /** False means caller should use ordinary transport. Once bytes are delivered,
     *  failures propagate so SwiftReader retries from its actual consumed offset. */
    fun fetch(url:URL,at:Long,n:Int,identity:RangeIdentity,take:(ByteArray,Int)->Boolean):Boolean{
        restriction()?.let{return fallback(it)}
        if(!url.protocol.equals("https",true)||url.userInfo!=null)return fallback(Reason.UNSUPPORTED)
        if(!busy.compareAndSet(false,true))return fallback(Reason.BUSY)
        var delivered=0
        var c:HttpsURLConnection?=null
        var stats:ArneTelemetry.Attempt?=null
        try{
            val network=cell?.takeIf{eligible(it,Caps.TRANSPORT_CELLULAR)}?:return fallback(Reason.UNAVAILABLE)
            if(!reserve(n.toLong()))return fallback(Reason.QUOTA)
            if(!allowed()||cell!=network)return fallback(Reason.POLICY_CHANGED)
            stats=ArneDiagnostics.log.begin(Route.MOBILE,Purpose.PLAYBACK)
            val connection=NetworkTransportPool.shared(network).openConnection(url) as? HttpsURLConnection?:return fallback(Reason.UNSUPPORTED)
            c=connection
            synchronized(lock){if(closed||cell!=network)return fallback(Reason.POLICY_CHANGED);active=connection}
            connection.instanceFollowRedirects=false
            connection.connectTimeout=5000;connection.readTimeout=5000;connection.useCaches=false
            connection.setRequestProperty("Range","bytes=$at-${at+n-1}")
            connection.setRequestProperty("If-Range",identity.etag)
            connection.setRequestProperty("Accept-Encoding","identity")
            if(!allowed()||cell!=network)return fallback(Reason.POLICY_CHANGED)
            val code=connection.responseCode
            val headers=connection.headerFields.entries.filter{it.key!=null}.associate{it.key!! to it.value}
            if(RangeIdentity.inspect(code,headers,at,n.toLong())!=identity || !NativeRangePolicy.valid(code,headers,at,n,identity))return fallback(Reason.RANGE_REJECTED)
            connection.inputStream.use{input->
                val b=ByteArray(32768)
                while(delivered<n){
                    if(!allowed()||cell!=network||!eligible(network,Caps.TRANSPORT_CELLULAR))throw IOException("Mobile boost policy changed")
                    val k=input.read(b,0,minOf(b.size,n-delivered))
                    if(k<=0)throw IOException("Mobile range ended early")
                    stats?.payload(k)
                    if(!allowed()||cell!=network)throw IOException("Mobile boost policy changed")
                    delivered+=k
                    if(!take(b,k))return true
                }
            }
            return true
        }catch(e:Exception){
            if(delivered>0){
                ArneDiagnostics.log.event(Event.FALLBACK,Purpose.PLAYBACK,Reason.RETRY)
                throw IOException("Mobile range interrupted",e)
            }
            return fallback(if(e is javax.net.ssl.SSLException)Reason.TLS else Reason.IO)
        }finally{
            synchronized(lock){if(active===c)active=null}
            runCatching{c?.disconnect()};stats?.close();busy.set(false)
        }
    }
    override fun close(){
        val c=synchronized(lock){closed=true;cell=null;active.also{active=null}}
        runCatching{c?.disconnect()}
        synchronized(lock){if(requested)runCatching{cm.unregisterNetworkCallback(callback)};requested=false}
    }
    companion object{private val quotaLock=Any()}
}

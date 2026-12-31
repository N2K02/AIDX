package com.aidx.app

import android.net.Network
import android.os.SystemClock

/** Retain at most four Android Network objects so their network-scoped HTTP
 * pools can reuse connections between media segments. This is platform TLS,
 * not an independent Rust TLS pool. Revoked handles are never selected anew. */
internal object NetworkTransportPool {
    private data class Entry(val network:Network,val touched:Long)
    private val entries=LinkedHashMap<Long,Entry>()
    @Synchronized fun shared(network:Network):Network {
        val now=SystemClock.elapsedRealtime()
        entries.entries.removeAll { now-it.value.touched>30_000 }
        val key=network.networkHandle
        val selected=entries.remove(key)?.network?.takeIf{it==network}?:network
        entries[key]=Entry(selected,now)
        while(entries.size>4)entries.remove(entries.keys.first())
        return selected
    }
    @Synchronized fun forget(network:Network){entries.remove(network.networkHandle)}
}

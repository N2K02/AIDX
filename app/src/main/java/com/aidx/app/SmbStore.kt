package com.aidx.app

import android.content.Context

/** Saved shares. Passwords are encrypted, see [Secret]. */
internal class SmbStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("aidx_smb", Context.MODE_PRIVATE)

    fun servers(): List<SmbServer> = prefs.getStringSet("servers", emptySet()).orEmpty().mapNotNull { line ->
        line.split('\t').takeIf { it.size == 4 }?.let { SmbServer(it[0], it[1], it[2], it[3]) }
    }.sortedBy { it.label.lowercase() }

    fun save(server: SmbServer, password: String) {
        val list = servers().filter { it.id != server.id } + server
        prefs.edit().putStringSet("servers", list.map(::line).toSet()).putString("pw:${server.id}", Secret.encrypt(password)).apply()
    }

    fun remove(server: SmbServer) {
        prefs.edit().putStringSet("servers", servers().filter { it.id != server.id }.map(::line).toSet()).remove("pw:${server.id}").apply()
    }

    fun find(host: String, share: String, user: String): SmbServer? = servers().firstOrNull { it.id == SmbServer(host, share, user).id }
    fun password(server: SmbServer): String = prefs.getString("pw:${server.id}", null)?.let(Secret::decrypt).orEmpty()

    private fun line(s: SmbServer) = listOf(s.host, s.share, s.user, s.domain).joinToString("\t") { it.replace('\t', ' ') }
}

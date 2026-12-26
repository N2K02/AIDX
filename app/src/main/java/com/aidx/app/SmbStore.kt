package com.aidx.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Saved shares. Passwords are encrypted with a key that never leaves the phone's secure hardware. */
internal class SmbStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("aidx_smb", Context.MODE_PRIVATE)

    fun servers(): List<SmbServer> = prefs.getStringSet("servers", emptySet()).orEmpty().mapNotNull { line ->
        line.split('\t').takeIf { it.size == 4 }?.let { SmbServer(it[0], it[1], it[2], it[3]) }
    }.sortedBy { it.label.lowercase() }

    fun save(server: SmbServer, password: String) {
        val list = servers().filter { it.id != server.id } + server
        prefs.edit().putStringSet("servers", list.map(::line).toSet()).putString("pw:${server.id}", encrypt(password)).apply()
    }

    fun remove(server: SmbServer) {
        prefs.edit().putStringSet("servers", servers().filter { it.id != server.id }.map(::line).toSet()).remove("pw:${server.id}").apply()
    }

    fun find(host: String, share: String, user: String): SmbServer? = servers().firstOrNull { it.id == SmbServer(host, share, user).id }
    fun password(server: SmbServer): String = prefs.getString("pw:${server.id}", null)?.let(::decrypt).orEmpty()

    private fun line(s: SmbServer) = listOf(s.host, s.share, s.user, s.domain).joinToString("\t") { it.replace('\t', ' ') }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    private fun encrypt(text: String): String {
        val c = Cipher.getInstance(MODE).apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(c.iv + c.doFinal(text.toByteArray()), Base64.NO_WRAP)
    }

    private fun decrypt(text: String): String? = runCatching {
        val b = Base64.decode(text, Base64.NO_WRAP)
        val c = Cipher.getInstance(MODE).apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12)) }
        String(c.doFinal(b, 12, b.size - 12))
    }.getOrNull()

    private companion object {
        const val ALIAS = "aidx_smb"
        const val MODE = "AES/GCM/NoPadding"
    }
}

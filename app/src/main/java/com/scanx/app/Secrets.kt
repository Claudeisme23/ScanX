package com.scanx.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Small secrets (the backup password, the WebDAV password) kept in their own preferences file,
 * encrypted with an AES key that lives in the Android Keystore and never leaves it. No extra
 * library needed. Values that can't be read back (key reset, restored to a new phone) read as null.
 */
object Secrets {
    private const val FILE = "scanx_secrets"
    private const val ALIAS = "scanx_secrets_key"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Saves [value] encrypted, or removes it when null or empty. Returns false if the Keystore failed. */
    fun put(ctx: Context, name: String, value: String?): Boolean {
        if (value.isNullOrEmpty()) {
            sp(ctx).edit().remove(name).apply()
            return true
        }
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key())
            val sealed = c.doFinal(value.toByteArray(Charsets.UTF_8))
            val stored = Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(sealed, Base64.NO_WRAP)
            sp(ctx).edit().putString(name, stored).apply()
            true
        } catch (_: Exception) {
            false
        }
    }

    fun get(ctx: Context, name: String): String? = try {
        val stored = sp(ctx).getString(name, null)
        if (stored == null) null else {
            val (iv, sealed) = stored.split(':', limit = 2).map { Base64.decode(it, Base64.NO_WRAP) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(c.doFinal(sealed), Charsets.UTF_8)
        }
    } catch (_: Exception) {
        null
    }

    fun has(ctx: Context, name: String) = get(ctx, name) != null
}

package app.shareon.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Passwords encrypted with an AES-256-GCM key that never leaves the Android Keystore. */
class SecretStore(context: Context) {
    private val prefs = context.getSharedPreferences("secrets", Context.MODE_PRIVATE)
    private val alias = "shareon_secrets_v1"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun put(id: String, secret: String) {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val plain = secret.toByteArray(Charsets.UTF_8)
        val ct = try { c.doFinal(plain) } finally { plain.fill(0) }
        val blob = Base64.encodeToString(c.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(ct, Base64.NO_WRAP)
        prefs.edit().putString(id, blob).apply()
    }

    /**
     * Returns the stored secret or null. A blob that can no longer be decrypted (corrupted, or the Keystore key
     * was wiped, e.g. after a device restore) is deleted so the user is asked again. Any other Keystore error is
     * treated as transient: nothing is deleted and the caller just gets null this time.
     */
    fun get(id: String): String? {
        val blob = prefs.getString(id, null) ?: return null
        val parts = blob.split(':')
        if (parts.size != 2) { remove(id); return null }
        return try {
            val (iv, ct) = parts.map { Base64.decode(it, Base64.NO_WRAP) }
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
            val bytes = c.doFinal(ct)
            try { String(bytes, Charsets.UTF_8) } finally { bytes.fill(0) }
        } catch (e: javax.crypto.AEADBadTagException) {
            remove(id); null
        } catch (e: IllegalArgumentException) {   // bad Base64
            remove(id); null
        } catch (e: java.security.GeneralSecurityException) {
            null
        }
    }

    fun has(id: String) = prefs.contains(id)
    fun remove(id: String) { prefs.edit().remove(id).apply() }
    fun removeAll(ids: Collection<String>) = prefs.edit().apply { ids.forEach { remove(it) } }.apply()
}

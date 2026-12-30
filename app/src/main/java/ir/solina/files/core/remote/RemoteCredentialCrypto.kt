package ir.solina.files.core.remote

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import ir.solina.files.core.vault.VaultCipher
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Batch A1: saved remote passwords are no longer stored in plaintext
 * (audit finding #1).
 *
 * Each password is sealed with the app's existing vault encryption
 * ([VaultCipher], XChaCha20-Poly1305 via the native bridge) under a random
 * per-device data key. The data key itself is wrapped with an Android
 * Keystore AES/GCM key and stored in a file that is excluded from backups.
 * The connection id is used as associated data, so a sealed password cannot
 * be moved to another connection.
 *
 * Stored forms: "v1:" + Base64(nonce || sealed) for the vault cipher, and
 * "v2:" + Base64(iv || sealed) for the platform AES/GCM fallback, used only
 * when the native vault cipher is unavailable. Anything without a prefix is
 * a legacy plaintext password waiting for migration.
 */
object RemoteCredentialCrypto {

    private const val KEYSTORE_ALIAS = "solina_remote_credentials"
    private const val KEY_FILE_NAME = "remote-credentials.key"
    private const val GCM_IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val DEK_BYTES = 32

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cachedDek: ByteArray? = null

    private val lock = Any()
    private val random = SecureRandom()

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun isEncrypted(stored: String): Boolean = stored.startsWith("v1:") || stored.startsWith("v2:")

    fun encrypt(connectionId: String, password: String): String {
        val dek = dek()
        val plain = password.toByteArray(Charsets.UTF_8)
        try {
            val sealed = VaultCipher.seal(dek, plain, connectionId.toByteArray(Charsets.UTF_8), random)
            return "v1:" + Base64.encodeToString(sealed, Base64.NO_WRAP)
        } catch (_: Exception) {
            // Native vault cipher unavailable: same key, platform AES-GCM.
            val iv = ByteArray(GCM_IV_BYTES).also(random::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(dek, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            val out = cipher.doFinal(plain)
            return "v2:" + Base64.encodeToString(iv + out, Base64.NO_WRAP)
        } finally {
            plain.fill(0)
        }
    }

    fun decrypt(connectionId: String, stored: String): String? {
        if (!isEncrypted(stored)) return null
        val dek = dek()
        return try {
            when {
                stored.startsWith("v1:") -> {
                    val blob = Base64.decode(stored.removePrefix("v1:"), Base64.NO_WRAP)
                    VaultCipher.open(dek, blob, connectionId.toByteArray(Charsets.UTF_8))
                        ?.decodeAndClear()
                }
                else -> {
                    val blob = Base64.decode(stored.removePrefix("v2:"), Base64.NO_WRAP)
                    if (blob.size <= GCM_IV_BYTES) return null
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(
                        Cipher.DECRYPT_MODE,
                        SecretKeySpec(dek, "AES"),
                        GCMParameterSpec(GCM_TAG_BITS, blob, 0, GCM_IV_BYTES),
                    )
                    cipher.doFinal(blob, GCM_IV_BYTES, blob.size - GCM_IV_BYTES).decodeAndClear()
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun ByteArray.decodeAndClear(): String = try {
        toString(Charsets.UTF_8)
    } finally {
        fill(0)
    }

    private fun dek(): ByteArray {
        cachedDek?.let { return it }
        val context = appContext ?: throw IllegalStateException("RemoteCredentialCrypto not initialized")
        synchronized(lock) {
            cachedDek?.let { return it }
            val file = File(context.filesDir, KEY_FILE_NAME)
            val dek = if (file.isFile) {
                val wrapped = file.readBytes()
                require(wrapped.size > GCM_IV_BYTES) { "corrupt credential key" }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(GCM_TAG_BITS, wrapped, 0, GCM_IV_BYTES))
                cipher.doFinal(wrapped, GCM_IV_BYTES, wrapped.size - GCM_IV_BYTES)
            } else {
                val fresh = ByteArray(DEK_BYTES).also(random::nextBytes)
                val iv = ByteArray(GCM_IV_BYTES).also(random::nextBytes)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, keystoreKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
                val wrapped = cipher.doFinal(fresh)
                file.writeBytes(iv + wrapped)
                fresh
            }
            require(dek.size == DEK_BYTES) { "bad credential key length" }
            cachedDek = dek
            return dek
        }
    }

    private fun keystoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return gen.generateKey()
    }
}

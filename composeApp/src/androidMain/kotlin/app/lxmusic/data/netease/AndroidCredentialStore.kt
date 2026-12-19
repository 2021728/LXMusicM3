package app.lxmusic.data.netease

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android 凭据存储：Android Keystore AES-256-GCM 加密 -> SharedPreferences。
 * 不保存明文 Cookie；密钥失效/解密失败时清除旧数据并视为无凭据。
 */
class AndroidCredentialStore(context: Context) : CredentialStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override suspend fun load(): StoredCredentials? = withContext(Dispatchers.IO) {
        val packed = prefs.getString(KEY_SESSION, null) ?: return@withContext null
        try {
            val raw = Base64.getDecoder().decode(packed)
            require(raw.size > IV_LENGTH)
            val iv = raw.copyOfRange(0, IV_LENGTH)
            val ciphertext = raw.copyOfRange(IV_LENGTH, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            CredentialCodec.decode(cipher.doFinal(ciphertext).toString(Charsets.UTF_8))
        } catch (e: Throwable) {
            resetKeyMaterial()
            null
        }
    }

    override suspend fun save(credentials: StoredCredentials) = withContext(Dispatchers.IO) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(CredentialCodec.encode(credentials).toByteArray(Charsets.UTF_8))
        val packed = Base64.getEncoder().encodeToString(iv + ciphertext)
        if (!prefs.edit().putString(KEY_SESSION, packed).commit()) {
            throw NetEaseException("登录凭据保存失败", "CREDENTIAL_SAVE_FAILED")
        }
        Unit
    }

    override suspend fun clear() = withContext(Dispatchers.IO) {
        prefs.edit().remove(KEY_SESSION).commit()
        Unit
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private fun resetKeyMaterial() {
        runCatching { prefs.edit().remove(KEY_SESSION).commit() }
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
        }
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val PREFS = "lxmusic_m3_secure"
        const val KEY_ALIAS = "lxmusic_m3_session_key"
        const val KEY_SESSION = "netease_session"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LENGTH = 12
    }
}

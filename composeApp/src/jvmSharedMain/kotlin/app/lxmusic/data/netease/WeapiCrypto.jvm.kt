package app.lxmusic.data.netease

import java.math.BigInteger
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

actual object WeapiCrypto {
    private const val NONCE = "0CoJUm6Qyw8W8jud"
    private const val IV = "0102030405060708"
    private const val PUBLIC_KEY = "010001"

    // 网易云 WEAPI 公钥模数。即使常量带前导 "00"，RSA 结果也必须严格左补零到 256 位 hex（旧版 258 位 bug）。
    private const val MODULUS =
        "00e0b509f6259df8642dbc35662901477df22677ec152b5ff68ace615bb7b725152b3ab17a876aea8a5aa76d2e417629ec4ee341f56135fccf695280104e0312ecbda92557c93870114af6c9d05c4f7f0c3685b7a46bee255932575cce10b424d813cfe4875d3e82047b97ddef52741d546b8e289dc6935b3ece0462db0a22b8e7"
    private const val KEY_ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    private const val EXPECTED_SEC_KEY_HEX_LENGTH = 256
    private val modulusBig = BigInteger(MODULUS, 16)
    private val publicExponent = BigInteger(PUBLIC_KEY, 16)
    private val secureRandom = SecureRandom()

    actual fun encrypt(payloadJson: String, fixedSecretKey: String?): WeapiEncrypted {
        val secretKey = fixedSecretKey ?: randomSecretKey()
        require(secretKey.length == 16) { "weapi secret key must be 16 characters" }
        val params = aesEncrypt(aesEncrypt(payloadJson, NONCE), secretKey)
        val encSecKey = rsaEncrypt(secretKey)
        return WeapiEncrypted(params = params, encSecKey = encSecKey)
    }

    private fun randomSecretKey(): String = buildString(16) {
        repeat(16) { append(KEY_ALPHABET[secureRandom.nextInt(KEY_ALPHABET.length)]) }
    }

    private fun aesEncrypt(text: String, key: String): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key.toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec(IV.toByteArray(Charsets.UTF_8)),
        )
        return Base64.getEncoder().encodeToString(cipher.doFinal(text.toByteArray(Charsets.UTF_8)))
    }

    private fun rsaEncrypt(secretKey: String): String {
        val reversed = secretKey.reversed().toByteArray(Charsets.UTF_8)
        val message = BigInteger(1, reversed)
        val encrypted = message.modPow(publicExponent, modulusBig).toString(16)
        val normalized = encrypted.padStart(EXPECTED_SEC_KEY_HEX_LENGTH, '0')
        check(normalized.length == EXPECTED_SEC_KEY_HEX_LENGTH) {
            "encSecKey must be 256 hex chars, was ${normalized.length}"
        }
        return normalized
    }
}

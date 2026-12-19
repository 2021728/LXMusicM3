package app.lxmusic.data.script

import java.io.ByteArrayOutputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 提供给 lx.utils.crypto / zlib 的受控宿主实现。
 * 只接受纯数据输入并返回纯数据，不暴露任何文件/网络/系统对象。
 */
object HostCrypto {
    private val random = SecureRandom()
    private val decoder = Base64.getDecoder()
    private val encoder = Base64.getEncoder()

    fun md5(text: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun randomBase64(size: Int): String {
        val n = size.coerceIn(0, 1_048_576)
        val bytes = ByteArray(n)
        random.nextBytes(bytes)
        return encoder.encodeToString(bytes)
    }

    fun aesEncrypt(dataB64: String, mode: String, keyB64: String, ivB64: String): String {
        val data = decoder.decode(dataB64)
        val key = decoder.decode(keyB64)
        val iv = if (ivB64.isEmpty()) null else decoder.decode(ivB64)
        val m = mode.trim().lowercase()
        val parts = m.split("-")
        require(parts.size >= 2 && parts[0] == "aes") { "unsupported AES mode" }
        val blockMode = when (parts.last()) {
            "cbc" -> "CBC"
            "ecb" -> "ECB"
            else -> throw IllegalArgumentException("unsupported AES block mode")
        }
        val expectedKeyLen = when (parts.getOrNull(1)) {
            "128" -> 16
            "192" -> 24
            "256" -> 32
            else -> throw IllegalArgumentException("unsupported AES key size")
        }
        require(key.size == expectedKeyLen) { "invalid AES key length" }
        val transformation = "AES/$blockMode/PKCS5Padding"
        val cipher = Cipher.getInstance(transformation)
        val keySpec = SecretKeySpec(key, "AES")
        if (blockMode == "CBC") {
            require(iv != null && iv.size == 16) { "invalid AES IV" }
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, IvParameterSpec(iv))
        } else {
            cipher.init(Cipher.ENCRYPT_MODE, keySpec)
        }
        return encoder.encodeToString(cipher.doFinal(data))
    }

    fun rsaEncrypt(dataB64: String, pemKey: String): String {
        val keyBody = pemKey
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace("-----BEGIN RSA PUBLIC KEY-----", "")
            .replace("-----END RSA PUBLIC KEY-----", "")
            .replace(Regex("\\s+"), "")
        require(keyBody.isNotEmpty()) { "empty RSA public key" }
        val der = decoder.decode(keyBody)
        val publicKey = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der)) as RSAPublicKey
        val modLen = (publicKey.modulus.bitLength() + 7) / 8
        var input = decoder.decode(dataB64)
        require(input.size <= modLen) { "RSA input too long" }
        if (input.size < modLen) {
            val padded = ByteArray(modLen)
            input.copyInto(padded, modLen - input.size)
            input = padded
        }
        val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, publicKey)
        return encoder.encodeToString(cipher.doFinal(input))
    }

    fun inflateB64(dataB64: String): String {
        val input = decoder.decode(dataB64)
        val inflater = Inflater()
        try {
            inflater.setInput(input)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                    continue
                }
                total += n
                require(total <= 16 * 1024 * 1024) { "inflate output too large" }
                out.write(buf, 0, n)
            }
            return encoder.encodeToString(out.toByteArray())
        } finally {
            inflater.end()
        }
    }

    fun deflateB64(dataB64: String): String {
        val input = decoder.decode(dataB64)
        val deflater = Deflater()
        try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
            return encoder.encodeToString(out.toByteArray())
        } finally {
            deflater.end()
        }
    }
}

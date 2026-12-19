package app.lxmusic.data.netease

data class WeapiEncrypted(
    val params: String,
    val encSecKey: String,
)

/**
 * 网易云 WEAPI 加密（JVM 实现放在 jvmSharedMain：AES-128-CBC 两次 + RSA NoPadding，输出严格 256 hex）。
 * fixedSecretKey 仅用于测试向量；正常调用应传 null。
 */
expect object WeapiCrypto {
    fun encrypt(payloadJson: String, fixedSecretKey: String? = null): WeapiEncrypted
}

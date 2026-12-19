package app.lxmusic.data.netease

import com.sun.jna.platform.win32.Crypt32Util
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Windows 凭据存储：JSON -> DPAPI（当前用户）加密 -> 应用数据目录 session.dat。
 * 不落明文 Cookie；DPAPI 解密失败（换机/损坏）时视为无凭据。
 */
class DpapiCredentialStore(
    private val file: File,
) : CredentialStore {
    override suspend fun load(): StoredCredentials? = withContext(Dispatchers.IO) {
        if (!file.isFile) return@withContext null
        runCatching {
            val blob = file.readBytes()
            val plain = Crypt32Util.cryptUnprotectData(blob)
            CredentialCodec.decode(plain.toString(Charsets.UTF_8))
        }.getOrNull()
    }

    override suspend fun save(credentials: StoredCredentials) = withContext(Dispatchers.IO) {
        file.parentFile?.mkdirs()
        val plain = CredentialCodec.encode(credentials).toByteArray(Charsets.UTF_8)
        val encrypted = Crypt32Util.cryptProtectData(plain)
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeBytes(encrypted)
        try {
            Files.move(
                temp.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: Throwable) {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        Unit
    }

    override suspend fun clear() = withContext(Dispatchers.IO) {
        runCatching { if (file.exists()) file.delete() }
        Unit
    }
}

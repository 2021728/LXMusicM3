package app.lxmusic.data.script

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path

/**
 * 应用私有目录下的脚本文本存储：sources/<id>.js。
 * 只做纯文件读写；不存储、不接触任何 Cookie。
 */
class LocalScriptStore(
    private val root: Path,
    private val fileSystem: FileSystem = FileSystem.SYSTEM,
) : ScriptStore {
    private val idRegex = Regex("[a-zA-Z0-9_-]{1,64}")

    private fun requireValidId(id: String) {
        require(idRegex.matches(id)) { "invalid script id" }
    }

    override suspend fun listIds(): List<String> = withContext(Dispatchers.IO) {
        if (!fileSystem.exists(root)) return@withContext emptyList()
        fileSystem.list(root)
            .filter { it.name.endsWith(".js") }
            .map { it.name.removeSuffix(".js") }
            .filter { idRegex.matches(it) }
            .sorted()
    }

    override suspend fun read(id: String): String? = withContext(Dispatchers.IO) {
        requireValidId(id)
        val target = root / "$id.js"
        if (!fileSystem.exists(target)) return@withContext null
        fileSystem.read(target) { readUtf8() }
    }

    override suspend fun write(id: String, content: String) = withContext(Dispatchers.IO) {
        requireValidId(id)
        if (!fileSystem.exists(root)) fileSystem.createDirectories(root)
        val target = root / "$id.js"
        val tmp = root / "$id.js.tmp"
        fileSystem.write(tmp, mustCreate = false) { writeUtf8(content) }
        if (fileSystem.exists(target)) fileSystem.delete(target)
        fileSystem.atomicMove(tmp, target)
        Unit
    }

    override suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        requireValidId(id)
        val target = root / "$id.js"
        if (fileSystem.exists(target)) fileSystem.delete(target)
        Unit
    }
}

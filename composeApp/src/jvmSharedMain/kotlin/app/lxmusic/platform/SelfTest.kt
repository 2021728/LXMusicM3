package app.lxmusic.platform

import com.dokar.quickjs.QuickJs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * 打包自检：不打开窗口，验证内嵌 JRE 与 QuickJS 原生库可用。
 * 用法：应用可执行文件 --selftest
 */
fun runSelfTest(): Boolean {
    println("java=${System.getProperty("java.version")}")
    val quickjs = runCatching {
        runBlocking {
            val engine = QuickJs.create(Dispatchers.Default)
            try {
                val version = engine.version
                val result = engine.evaluate<Any?>("'quickjs-ok'")
                "version=$version eval=$result"
            } finally {
                engine.close()
            }
        }
    }
    quickjs.fold(
        onSuccess = { println("quickjs=$it") },
        onFailure = { println("quickjs=failed ${it.message}") },
    )
    val ok = quickjs.isSuccess
    println("selftest=${if (ok) "ok" else "failed"}")
    return ok
}

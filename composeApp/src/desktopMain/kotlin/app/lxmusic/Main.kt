package app.lxmusic

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import app.lxmusic.platform.runSelfTest
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    if (args.contains("--selftest")) {
        val ok = runSelfTest()
        exitProcess(if (ok) 0 else 1)
    }
    application {
        Window(
            onCloseRequest = ::exitApplication,
            title = "洛雪音源音乐下载器",
            state = rememberWindowState(width = 1180.dp, height = 780.dp),
        ) {
            App()
        }
    }
}

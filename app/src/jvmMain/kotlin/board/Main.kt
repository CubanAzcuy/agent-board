package board

import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

actual val boardUrl: String = System.getenv("BOARD_URL") ?: "http://127.0.0.1:8790"
actual val boardToken: String = System.getenv("BOARD_TOKEN").orEmpty()
actual val boardStart: String = ""
private val saved = java.util.prefs.Preferences.userRoot().node("agent-board")
actual fun recall(key: String): String = saved.get(key, "")
actual fun keep(key: String, value: String) = saved.put(key, value)
actual fun copyText(text: String) = Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
actual fun decodeImage(bytes: ByteArray) = org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap()

fun main() = application {
    Window(::exitApplication, rememberWindowState(size = DpSize(1180.dp, 860.dp)), title = "Agent board") { App() }
}

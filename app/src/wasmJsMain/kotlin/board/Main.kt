@file:OptIn(ExperimentalWasmJsInterop::class)

package board

import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.ComposeViewport

private fun origin(): String = js("window.location.origin")
// The part after # is never sent to the server, so the token stays out of its logs.
private fun hashToken(): String = js("(new URLSearchParams(window.location.hash.slice(1)).get('token') || '')")
private fun writeClipboard(text: String): Unit = js("{ navigator.clipboard.writeText(text); }")
private fun load(key: String): String = js("(window.localStorage.getItem(key) || '')")
private fun save(key: String, value: String): Unit = js("{ window.localStorage.setItem(key, value); }")
private fun hideLoading(): Unit = js("{ document.getElementById('loading').remove(); }")

actual val boardUrl: String = origin()
actual val boardToken: String = hashToken()
private fun hashStart(): String = js("(function () { var h = window.location.hash.slice(1).split('&')[0]; return h === 'agents' || /^task=[A-Za-z0-9-]{1,80}$/.test(h) ? h : ''; })()")
actual val boardStart: String = hashStart()
actual fun recall(key: String): String = load(key)
actual fun keep(key: String, value: String) = save(key, value)
actual fun copyText(text: String) = writeClipboard(text)
actual fun decodeImage(bytes: ByteArray) = org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap()

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    hideLoading()
    ComposeViewport("app") { App() }
}

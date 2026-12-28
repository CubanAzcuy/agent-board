package board

expect val boardUrl: String
expect val boardToken: String
/** What the address asks to open first: "agents" for the list of agents, "task=ID" for one task, else "". */
expect val boardStart: String
/** Small things to keep between visits, like which runs are shown. */
expect fun recall(key: String): String
expect fun keep(key: String, value: String)
expect fun copyText(text: String)
expect fun decodeImage(bytes: ByteArray): androidx.compose.ui.graphics.ImageBitmap

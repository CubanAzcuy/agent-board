package board

import java.io.File

// The viewer of listed files: the files of a task and the documents of a run. The same rules as swift/.../Docs.swift.
// Only a listed path is ever opened, and from its own folder the pictures and styles of an HTML page, the pictures of a Markdown page.

/** The most bytes of video or sound sent for one range, so a player asks in pieces. */
private const val MEDIA_PIECE = 4_000_000L
/** What a listed HTML page may load from its own folder. */
private val assetTypes = setOf("html", "htm", "css", "js", "mjs", "png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "woff", "woff2", "ttf", "otf", "mp4", "webm", "mp3")
/** What a listed Markdown page may show from its own folder. */
private val pictureTypes = setOf("png", "jpg", "jpeg", "gif", "webp", "svg")
private val rawTypes = mapOf("html" to "text/html; charset=UTF-8", "htm" to "text/html; charset=UTF-8", "css" to "text/css; charset=UTF-8", "js" to "text/javascript; charset=UTF-8", "mjs" to "text/javascript; charset=UTF-8", "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
    "gif" to "image/gif", "webp" to "image/webp", "svg" to "image/svg+xml", "ico" to "image/x-icon", "pdf" to "application/pdf", "mp4" to "video/mp4", "m4v" to "video/mp4",
    "mov" to "video/quicktime", "webm" to "video/webm", "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "wav" to "audio/wav", "ogg" to "audio/ogg", "aac" to "audio/aac", "flac" to "audio/flac",
    "woff" to "font/woff", "woff2" to "font/woff2", "ttf" to "font/ttf", "otf" to "font/otf")

fun Store.docView(f: File, line: Int?): DocView {
    val v = DocView(name = f.name, path = f.path, kind = docKind(f.path), line = line)
    if (holdsSecrets(f)) return v.copy(problem = "The board doesn't show keys, passwords or sign-in records")
    if (f.isDirectory) return v.copy(problem = "This is a folder")
    if (!f.isFile) return v.copy(problem = "This file doesn't exist")
    val sized = v.copy(size = f.length())
    if (v.kind == "html") {
        // A page too big to read as text is still shown as a page; only its source is left out.
        val t = textOf(f)
        val page = sized.copy(scripts = hasScripts(f))
        return if (t.problem.isEmpty()) page.copy(text = t.text, more = t.more, diff = t.diff, diffNote = t.diffNote) else page
    }
    if (v.kind != "text" && v.kind != "markdown") return sized
    val t = textOf(f)
    return sized.copy(kind = if (t.problem == "Not a text file") "other" else v.kind, text = t.text, more = t.more, problem = t.problem, diff = t.diff, diffNote = t.diffNote)
}

/**
 * A page with scripts is run apart from the board's address; one without keeps it, so the door's sign-in reaches its pictures.
 * It never gets both.
 */
private fun hasScripts(f: File): Boolean = f.inputStream().use { "<script" in it.readNBytes(2_000_000).decodeToString().lowercase() }

/** The folder a page may load from, or null when it lies so high that it would open far more than the page. */
private fun ownFolder(listed: File): File? {
    val folder = listed.absoluteFile.parentFile.canonicalFile
    val home = File(System.getProperty("user.home")).canonicalFile
    val tooWide = folder.path in listOf("/", home.path, "/tmp", "/private/tmp") || folder.parentFile == home
    return folder.takeUnless { tooWide }
}

/** One range of "bytes=a-b", "bytes=a-" or "bytes=-n". Null for anything else, which gets the whole file. */
private fun byteRange(header: String, size: Long): Pair<Long, Long>? {
    if (!header.startsWith("bytes=") || ',' in header) return null
    val parts = header.drop(6).split('-').map { it.trim() }
    if (parts.size != 2) return null
    if (parts[0].isEmpty()) return parts[1].toLongOrNull()?.takeIf { it > 0 }?.let { maxOf(0, size - it) to size - 1 }
    val from = parts[0].toLongOrNull()?.takeIf { it >= 0 } ?: return null
    if (parts[1].isEmpty()) return from to size - 1
    val to = parts[1].toLongOrNull()?.takeIf { it >= from } ?: return null
    return from to minOf(to, size - 1)
}

/** What to send: [length] bytes of [file] from [from]. A null file sends nothing but the headers. */
class DocFile(val code: Int, val type: String, val headers: Map<String, String>, val file: File? = null, val from: Long = 0, val length: Long = 0)

/** The bytes of a listed file ([rest] is ["raw"]) or, for an HTML or Markdown page, of a file beside or below it. */
fun docFile(listed: File, rest: List<String>, range: String?): DocFile {
    var f = listed
    if (rest != listOf("raw")) {
        val none = Problem(404, "Not a file of this document")
        if (rest.any { it.isEmpty() || it.startsWith(".") || '/' in it || '\\' in it || '\u0000' in it }) throw none
        if (rest != listOf(listed.name)) {
            val folder = ownFolder(listed)
            val types = when (docKind(listed.path)) { "html" -> assetTypes; "markdown" -> pictureTypes; else -> emptySet() }
            if (folder == null || rest.last().substringAfterLast('.', "").lowercase() !in types) throw none
            f = File(folder, rest.joinToString("/")).canonicalFile
            // A link in the folder is judged by where it leads: no hidden file and no other kind of file that way.
            if (!f.path.startsWith(folder.path + "/") || f.path.removePrefix(folder.path + "/").split('/').any { it.startsWith(".") } || f.extension.lowercase() !in types) throw none
        }
    }
    if (holdsSecrets(f)) throw Problem(403, "The board doesn't show keys, passwords or sign-in records")
    if (!f.isFile) throw Problem(404, "This file doesn't exist")
    val size = f.length()
    val kind = docKind(f.path)
    val type = rawTypes[f.name.substringAfterLast('.', "").lowercase()] ?: f.inputStream().use { s ->
        val start = s.readNBytes(8000)
        if (start.any { it == 0.toByte() }) "application/octet-stream" else "text/plain; charset=UTF-8"
    }
    // Nothing shown may use the board with the owner's sign-in: scripts run only in a page cut off from the board's address,
    // with no calls out (connect-src) and no forms.
    val policy = when (kind) {
        "html" -> {
            val scripts = hasScripts(f)
            "sandbox " + (if (scripts) "allow-scripts" else "allow-same-origin allow-popups allow-popups-to-escape-sandbox") + "; default-src 'none'; " + (if (scripts) "script-src 'self' 'unsafe-inline'; " else "") +
                "img-src 'self' data:; style-src 'self' 'unsafe-inline'; font-src 'self' data:; media-src 'self' data:; connect-src 'none'; form-action 'none'; base-uri 'none'; frame-ancestors 'self'"
        }
        "pdf" -> "frame-ancestors 'self'"    // the browser's PDF reader does not work in a sandbox
        else -> "sandbox; default-src 'none'; style-src 'unsafe-inline'; img-src 'self' data:; media-src 'self'; frame-ancestors 'self'"
    }
    val headers = mutableMapOf("X-Content-Type-Options" to "nosniff", "Content-Security-Policy" to policy, "Referrer-Policy" to "no-referrer", "Cache-Control" to "no-store", "Accept-Ranges" to "bytes")
    if (type == "application/octet-stream") headers["Content-Disposition"] = "attachment"
    val asked = range?.let { byteRange(it, size) } ?: return DocFile(200, type, headers, f, 0, size)
    if (asked.first >= size) return DocFile(416, "", headers + ("Content-Range" to "bytes */$size"))
    val to = if (kind == "video" || kind == "audio") minOf(asked.second, asked.first + MEDIA_PIECE - 1) else asked.second
    headers["Content-Range"] = "bytes ${asked.first}-$to/$size"
    return DocFile(206, type, headers, f, asked.first, to - asked.first + 1)
}

import Foundation

// The viewer of listed files: the files of a task and the documents of a run. The same rules as server/.../Docs.kt.
// Only a listed path is ever opened, and from its own folder the pictures and styles of an HTML page, the pictures of a Markdown page.

/// The most bytes of video or sound sent for one range, so a player asks in pieces.
let mediaPiece: Int64 = 4_000_000
/// What a listed HTML page may load from its own folder.
private let assetTypes: Set<String> = ["html", "htm", "css", "js", "mjs", "png", "jpg", "jpeg", "gif", "webp", "svg", "ico", "woff", "woff2", "ttf", "otf", "mp4", "webm", "mp3"]
/// What a listed Markdown page may show from its own folder.
private let pictureTypes: Set<String> = ["png", "jpg", "jpeg", "gif", "webp", "svg"]
private let rawTypes = ["html": "text/html; charset=UTF-8", "htm": "text/html; charset=UTF-8", "css": "text/css; charset=UTF-8", "js": "text/javascript; charset=UTF-8", "mjs": "text/javascript; charset=UTF-8", "png": "image/png", "jpg": "image/jpeg", "jpeg": "image/jpeg",
                        "gif": "image/gif", "webp": "image/webp", "svg": "image/svg+xml", "ico": "image/x-icon", "pdf": "application/pdf", "mp4": "video/mp4", "m4v": "video/mp4",
                        "mov": "video/quicktime", "webm": "video/webm", "mp3": "audio/mpeg", "m4a": "audio/mp4", "wav": "audio/wav", "ogg": "audio/ogg", "aac": "audio/aac", "flac": "audio/flac",
                        "woff": "font/woff", "woff2": "font/woff2", "ttf": "font/ttf", "otf": "font/otf"]

func docKind(_ path: String) -> String {
    switch (path as NSString).pathExtension.lowercased() {
    case "md", "markdown": return "markdown"
    case "html", "htm": return "html"
    case "png", "jpg", "jpeg", "gif", "webp", "svg": return "image"
    case "pdf": return "pdf"
    case "mp4", "m4v", "mov", "webm": return "video"
    case "mp3", "m4a", "wav", "ogg", "aac", "flac": return "audio"
    default: return "text"
    }
}

private func regularSize(_ path: String) -> Int64? {
    var dir: ObjCBool = false
    guard FileManager.default.fileExists(atPath: path, isDirectory: &dir), !dir.boolValue else { return nil }
    let real = URL(fileURLWithPath: path).resolvingSymlinksInPath().path
    let attributes = try? FileManager.default.attributesOfItem(atPath: real)
    guard attributes?[.type] as? FileAttributeType == .typeRegular else { return nil }
    return (attributes?[.size] as? NSNumber)?.int64Value
}

extension Store {
    func docView(_ path: String, _ line: Int?) -> DocView {
        var v = DocView(name: (path as NSString).lastPathComponent, path: path, kind: docKind(path), line: line)
        if holdsSecrets(path) { v.problem = "The board doesn't show keys, passwords or sign-in records"; return v }
        var dir: ObjCBool = false
        if FileManager.default.fileExists(atPath: path, isDirectory: &dir), dir.boolValue { v.problem = "This is a folder"; return v }
        guard let size = regularSize(path) else { v.problem = "This file doesn't exist"; return v }
        v.size = size
        if v.kind == "html" { v.scripts = hasScripts(path) }
        // A page too big to read as text is still shown as a page; only its source is left out.
        if v.kind == "html" { let t = textOf(path); if t.problem.isEmpty { v.text = t.text; v.more = t.more; v.diff = t.diff; v.diffNote = t.diffNote } }
        if v.kind == "text" || v.kind == "markdown" {
            let t = textOf(path)
            v.text = t.text; v.more = t.more; v.problem = t.problem; v.diff = t.diff; v.diffNote = t.diffNote
            if v.problem == "Not a text file" { v.kind = "other" }
        }
        return v
    }
}

/// A page with scripts is run apart from the board's address; one without keeps it, so the door's sign-in reaches its pictures.
/// It never gets both.
private func hasScripts(_ path: String) -> Bool {
    let start = FileHandle(forReadingAtPath: path)?.readData(ofLength: 2_000_000) ?? Data()
    return String(decoding: start, as: UTF8.self).range(of: "<script", options: .caseInsensitive) != nil
}

/// The folder a page may load from, or nil when it lies so high that it would open far more than the page.
private func ownFolder(_ listed: String) -> String? {
    let folder = URL(fileURLWithPath: (listed as NSString).deletingLastPathComponent).resolvingSymlinksInPath().path
    let home = URL(fileURLWithPath: NSHomeDirectory()).resolvingSymlinksInPath().path
    let tooWide = ["/", home, "/tmp", "/private/tmp"].contains(folder) || (folder as NSString).deletingLastPathComponent == home
    return tooWide ? nil : folder
}

/// One range of "bytes=a-b", "bytes=a-" or "bytes=-n". Nil for anything else, which gets the whole file.
private func byteRange(_ header: String, _ size: Int64) -> (from: Int64, to: Int64)? {
    guard header.hasPrefix("bytes="), !header.contains(",") else { return nil }
    let parts = header.dropFirst(6).split(separator: "-", omittingEmptySubsequences: false).map { String($0).trimmed }
    guard parts.count == 2 else { return nil }
    if parts[0].isEmpty { guard let n = Int64(parts[1]), n > 0 else { return nil }; return (max(0, size - n), size - 1) }
    guard let from = Int64(parts[0]), from >= 0 else { return nil }
    if parts[1].isEmpty { return (from, size - 1) }
    guard let to = Int64(parts[1]), to >= from else { return nil }
    return (from, min(to, size - 1))
}

/// The bytes of a listed file (`rest` is ["raw"]) or, for an HTML or Markdown page, of a file beside or below it.
func docFile(_ listed: String, _ rest: [String], _ range: String?) throws -> Response {
    var path = listed
    if rest != ["raw"] {
        let none = Problem(404, "Not a file of this document")
        if rest.contains(where: { $0.isEmpty || $0.hasPrefix(".") || $0.contains("/") || $0.contains("\\") || $0.contains("\0") }) { throw none }
        if rest != [(listed as NSString).lastPathComponent] {
            let kind = docKind(listed), types = kind == "html" ? assetTypes : kind == "markdown" ? pictureTypes : []
            guard let folder = ownFolder(listed), types.contains((rest.last! as NSString).pathExtension.lowercased()) else { throw none }
            path = URL(fileURLWithPath: folder + "/" + rest.joined(separator: "/")).resolvingSymlinksInPath().path
            // A link in the folder is judged by where it leads: no hidden file and no other kind of file that way.
            let inside = path.dropFirst(folder.count + 1).split(separator: "/")
            if !path.hasPrefix(folder + "/") || inside.contains(where: { $0.hasPrefix(".") }) || !types.contains((path as NSString).pathExtension.lowercased()) { throw none }
        }
    }
    if holdsSecrets(path) { throw Problem(403, "The board doesn't show keys, passwords or sign-in records") }
    guard let size = regularSize(path) else { throw Problem(404, "This file doesn't exist") }
    let ext = (path as NSString).pathExtension.lowercased()
    let kind = docKind(path)
    var type = rawTypes[ext]
    if type == nil {
        let start = FileHandle(forReadingAtPath: path)?.readData(ofLength: 8000) ?? Data()
        type = start.contains(0) ? "application/octet-stream" : "text/plain; charset=UTF-8"
    }
    // Nothing shown may use the board with the owner's sign-in: scripts run only in a page cut off from the board's address,
    // with no calls out (connect-src) and no forms.
    let policy: String
    switch kind {
    case "html":
        let scripts = hasScripts(path)
        policy = "sandbox " + (scripts ? "allow-scripts" : "allow-same-origin allow-popups allow-popups-to-escape-sandbox") + "; default-src 'none'; " + (scripts ? "script-src 'self' 'unsafe-inline'; " : "") +
            "img-src 'self' data:; style-src 'self' 'unsafe-inline'; font-src 'self' data:; media-src 'self' data:; connect-src 'none'; form-action 'none'; base-uri 'none'; frame-ancestors 'self'"
    case "pdf": policy = "frame-ancestors 'self'"    // the browser's PDF reader does not work in a sandbox
    default: policy = "sandbox; default-src 'none'; style-src 'unsafe-inline'; img-src 'self' data:; media-src 'self'; frame-ancestors 'self'"
    }
    var headers = ["X-Content-Type-Options": "nosniff", "Content-Security-Policy": policy, "Referrer-Policy": "no-referrer", "Cache-Control": "no-store", "Accept-Ranges": "bytes"]
    if type == "application/octet-stream" { headers["Content-Disposition"] = "attachment" }
    var code = 200, from: Int64 = 0, length = size
    if let range, let r = byteRange(range, size) {
        if r.from >= size {
            headers["Content-Range"] = "bytes */\(size)"
            return Response(code: 416, type: "", headers: headers)
        }
        let to = kind == "video" || kind == "audio" ? min(r.to, r.from + mediaPiece - 1) : r.to
        code = 206; from = r.from; length = to - r.from + 1
        headers["Content-Range"] = "bytes \(from)-\(to)/\(size)"
    }
    var response = Response(code: code, type: type!, headers: headers)
    response.file = path; response.from = from; response.length = length
    return response
}

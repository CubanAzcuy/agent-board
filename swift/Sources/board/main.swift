import Foundation

// The agent board's server. Same API, same file, same rules as the Kotlin one in ../server.

setvbuf(stdout, nil, _IOLBF, 0)
if CommandLine.arguments.dropFirst().first == "check-leases" { exit(checkLeases() ? 0 : 1) }
runHooks(Array(CommandLine.arguments.dropFirst()))
if CommandLine.arguments.dropFirst().first == "keepalive" { keepalive() }
if CommandLine.arguments.dropFirst().first == "compare" { compare(Array(CommandLine.arguments.dropFirst(2))) }
if CommandLine.arguments.dropFirst().first == "door" { runDoor(Array(CommandLine.arguments.dropFirst(2))) }
let env = ProcessInfo.processInfo.environment
let host = env["HOST"] ?? "127.0.0.1"
let port = Int(env["PORT"] ?? "") ?? 8790
let token: String? = env["BOARD_TOKEN"].flatMap { $0.isBlank ? nil : $0 }
let isLocal = ["127.0.0.1", "localhost"].contains(host)
func stop(_ why: String) -> Never { FileHandle.standardError.write(Data((why + "\n").utf8)); exit(1) }
if token == nil && !isLocal { stop("Set BOARD_TOKEN before opening the board to other machines (HOST=\(host))") }
// Nothing slows down guessing the token, so its length has to.
if let token, !isLocal, token.count < 32 { stop("BOARD_TOKEN needs at least 32 characters when the board is open to other machines (HOST=\(host))") }

let store: Store
do { store = try Store(file: env["BOARD_DATA"] ?? "data/board.json") } catch { stop("The board's file can't be read, so nothing was started and nothing was overwritten: \(error)") }
let checks = ApiChecks()
/// The folder with guide.txt and web/: what the Kotlin build keeps inside its jar.
let resources = env["BOARD_RES"] ?? "server/build/resources/main"

func apis() -> [ApiStatus] { checks.all(store.apiDefs) }
func runView(_ id: String) throws -> RunView { guard let v = store.board(apis()).runs.first(where: { $0.run.id == id }) else { throw Problem(404, "No run '\(id)'") }; return v }
func sessionsOf(_ tasks: [TaskView]) -> [SessionView] { var out: [SessionView] = []; for t in tasks { if let s = t.session, !out.contains(where: { $0.id == s.id }) { out.append(s) } }; return out }

private let types = ["html": "text/html; charset=UTF-8", "js": "text/javascript; charset=UTF-8", "mjs": "text/javascript; charset=UTF-8", "css": "text/css; charset=UTF-8", "wasm": "application/wasm",
                     "json": "application/json", "png": "image/png", "jpg": "image/jpeg", "jpeg": "image/jpeg", "webp": "image/webp", "svg": "image/svg+xml", "ico": "image/x-icon",
                     "ttf": "font/ttf", "txt": "text/plain; charset=UTF-8", "map": "application/json"]
func fileResponse(_ path: String) -> Response? {
    var dir: ObjCBool = false
    guard FileManager.default.fileExists(atPath: path, isDirectory: &dir), !dir.boolValue, let data = FileManager.default.contents(atPath: path) else { return nil }
    return Response(type: types[(path as NSString).pathExtension.lowercased()] ?? "application/octet-stream", body: data)
}

/// Compares in time that does not depend on where the first difference is.
func sameSecret(_ a: String, _ b: String) -> Bool {
    let x = Array(a.utf8), y = Array(b.utf8)
    var diff = UInt8(x.count == y.count ? 0 : 1)
    for i in 0..<y.count { diff |= (i < x.count ? x[i] : 0) ^ y[i] }
    return diff == 0
}

func api(_ q: Request, _ parts: [String]) throws -> Response {
    // Who may use the API: with a token, whoever sends it; without one, only this machine, asked for by its own name.
    if let token {
        var sent = q.headers["authorization"] ?? ""
        if sent.hasPrefix("Bearer ") { sent.removeFirst(7) }
        if !sameSecret(sent, token) { throw Problem(401, "Missing or wrong token") }
    } else if !["127.0.0.1", "localhost"].contains(q.host) { throw Problem(403, "Use http://127.0.0.1") }
    if ["POST", "PATCH"].contains(q.method) && !q.isJson { throw Problem(415, "Send Content-Type: application/json") }
    func body<T: Body>(_ t: T.Type = T.self) throws -> T { try decodeBody(t, q.body) }
    let m = q.method == "HEAD" ? "GET" : q.method
    let n = parts.count
    func p(_ i: Int) -> String { parts[i] }
    let after = Int(q.query["after"] ?? "") ?? 120

    switch (m, n > 0 ? p(0) : "", n) {
    case ("GET", "", 0):
        guard let guide = try? String(contentsOfFile: resources + "/guide.txt", encoding: .utf8) else { throw Problem(500, "guide.txt is missing from \(resources)") }
        return .text(guide.replacingOccurrences(of: "{{base}}", with: "http://\(q.headers["host"] ?? "null")"))
    case ("GET", "board", 1):
        // A page that asks every second mostly hears "nothing new", which costs neither side anything.
        guard let board = store.boardSince(q.query["since"], apis()) else { return .empty }
        return .json(board)
    case ("GET", "leases", 1): return .json(store.leases())
    case ("POST", "leases", 1): return .json(try store.lease(body()), 201)
    case ("POST", "leases", 2) where p(1) == "release": return .json(["released": store.release(try body())])
    case ("POST", "jobs", 1): return .json(try store.addJob(body()), 201)
    case ("GET", "agents", 1): return .json(try store.allAgents())
    case ("POST", "runs", 1): return .json(try store.addRun(body()), 201)
    case ("POST", "stop", 1): return .json(try store.stopAll(body()))
    case ("POST", "resume", 1): return .json(try store.resumeAll())
    case ("POST", "example", 1): return .json(try store.addExample(), 201)
    case ("POST", "apis", 1): let a: ApiDef = try body(); try store.putApi(a); return .json(checks.check(a))
    case ("DELETE", "apis", 2): try store.deleteApi(p(1)); return .empty
    case ("POST", "archive", 3) where p(2) == "restore": return .json(try store.restoreRun(p(1)))
    case (_, "sessions", 2...):
        let id = p(1)
        switch (m, n > 2 ? p(2) : "", n) {
        case ("PUT", "", 2):
            if !q.isJson { throw Problem(415, "Send Content-Type: application/json") }
            return .json(try store.putSession(id, body()))
        case ("POST", "notes", 3): return .json(try store.addNote(id, body()), 201)
        case ("POST", "notes", 4) where p(3) == "take": return .json(try store.takeNotes(id))
        // These three reach into the terminal the sessions run in. They work only for a pane where Claude Code is still running.
        case ("POST", "type", 3): return .json(try store.typeTo(id, body()), 201)
        case ("GET", "screen", 3): return .text(try store.screen(id))
        case ("POST", "open", 3): try store.openInRex(id); return .empty
        case ("GET", "tail", 3): return .text(try store.tail(id))
        case ("GET", "notices", 3): return .json(store.notices(id, after))
        case ("GET", "quiet", 3): return .json(store.quietTasks(id, after))
        default: break
        }
    case (_, "runs", 2...):
        let id = store.runId(p(1))
        switch (m, n > 2 ? p(2) : "", n) {
        case ("GET", "", 2): return .json(try runView(id))
        case ("PATCH", "", 2): return .json(try store.patchRun(id, body()))
        case ("DELETE", "", 2): try store.deleteRun(id); return .empty
        case ("GET", "handoff", 3):
            let board = store.board(apis())
            guard let run = board.runs.first(where: { $0.run.id == id }) else { throw Problem(404, "No run '\(p(1))'") }
            return .text(handoff(run, sessionsOf(board.runs.flatMap { $0.tasks }), board.now), "text/markdown; charset=utf-8")
        case ("POST", "archive", 3):
            let board = store.board(apis())
            guard let run = board.runs.first(where: { $0.run.id == id }) else { throw Problem(404, "No run '\(id)'") }
            return .json(try store.archiveRun(id, handoff(run, sessionsOf(run.tasks), board.now)))
        case ("POST", "stop", 3): return .json(try store.stopRun(id, body()))
        case ("POST", "resume", 3): return .json(try store.resumeRun(id))
        case ("GET", "ready", 3):
            return .json(try runView(id).tasks.filter { $0.ready.state == .ready }.stableSorted { ($0.order ?? Int.min) < ($1.order ?? Int.min) }.map { $0.task })
        case ("POST", "tasks", 3): return .json(try store.addTasks(id, (body() as NewTasks).tasks), 201)
        default: break
        }
    case (_, "tasks", 3...):
        let id = store.taskId(p(1))
        switch (m, p(2), n) {
        case ("GET", "agents", 3): return .json(try store.agents(id))
        case ("POST", "claim", 3): return .json(try store.claim(id, body(), apis()))
        case ("POST", "usage", 3): return .json(try store.usage(id, body()))
        case ("PUT", "images", 4):
            if q.body.count > 10_000_000 { throw Problem(400, "Images must be under 10 MB") }
            return .json(try store.addImage(id, p(3), q.body))
        case ("GET", "images", 4):
            guard var r = fileResponse(try store.image(id, p(3))) else { throw Problem(404, "No image '\(p(3))'") }
            r.headers["X-Content-Type-Options"] = "nosniff"
            return r
        // Reading files is only for a board on your own computer. One with a token may be on the internet.
        case ("GET", "files", 4):
            if token != nil { throw Problem(403, "Files can only be read when the board runs on your own computer") }
            return .json(try store.viewFile(id, Int(p(3))))
        // Shows the file in Finder. It never opens it, because opening some files would run them.
        case ("POST", "files", 5) where p(4) == "reveal":
            if token != nil { throw Problem(403, "Finder only works when the board runs on your own computer") }
            let (_, f) = try store.listedFile(id, Int(p(3)))
            if !FileManager.default.fileExists(atPath: f) { throw Problem(404, "This file doesn't exist") }
            #if os(macOS)
            _ = runProgram("/usr/bin/open", ["-R", f], seconds: 5)
            #endif
            return .empty
        default: break
        }
    // The viewer: a listed file of a task, or a document of a run. Like files, only on a board on your own computer.
    case ("GET", "view", 4...) where p(1) == "task" || p(1) == "run":
        if token != nil { throw Problem(403, "Files can only be read when the board runs on your own computer") }
        let path: String, line: Int?
        if p(1) == "task" { let (f, full) = try store.listedFile(store.taskId(p(2)), Int(p(3))); path = full; line = f.line }
        else { path = try store.listedDoc(store.runId(p(2)), Int(p(3))).1; line = nil }
        if n == 4 { return .json(store.docView(path, line)) }
        return try docFile(path, Array(parts.dropFirst(4)), q.headers["range"])
    case ("PATCH", "tasks", 2): return .json(try store.patch(store.taskId(p(1)), body(), apis()))
    default: break
    }
    return Response(code: 404, type: "", body: Data())
}

func handle(_ q: Request) -> Response {
    let parts = q.path.split(separator: "/", omittingEmptySubsequences: true).map(String.init)
    do {
        if parts.first == "api" { return try api(q, Array(parts.dropFirst())) }
        // The page. Only what lies in the web folder, by its own name.
        if q.method != "GET" && q.method != "HEAD" { return Response(code: 405, type: "") }
        if parts.contains(where: { $0 == ".." || $0.hasPrefix(".") }) { return Response(code: 404, type: "") }
        let path = resources + "/web/" + parts.joined(separator: "/")
        return fileResponse(path) ?? fileResponse(path + (parts.isEmpty ? "" : "/") + "index.html") ?? Response(code: 404, type: "")
    } catch let e as Problem {
        return .json(ApiError(error: e.message), e.code)
    } catch {
        return .json(ApiError(error: "The board hit a problem it did not expect: \(error)"), 500)
    }
}

print("Agent board (Swift): http://\(host):\(port)")
do { try serve(host: host, port: port, handler: handle) } catch let e as Problem { stop(e.message) } catch { stop("\(error)") }

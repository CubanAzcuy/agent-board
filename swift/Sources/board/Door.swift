import Foundation
#if canImport(zlib)
import zlib
#endif

// The door: lets another device reach the board and the mail page after signing in with a password and an authenticator code.
// The same rules, pages and files as live/remote.py, which it replaces. The board (8790) and the mail page (8791) keep
// answering this computer only; the door listens on one address, lets in whoever signs in, and passes the request on.
//
//     board door ADDRESS [BOARDPORT MAILPORT]   board on ADDRESS:8792, mail on ADDRESS:8793
//     board door reset                          forget the password and the authenticator, so the setup link works again
//     board door signout                        sign out every device; the password and the authenticator stay
//     board door check                          try the hash functions on known answers
//
// Kept in remote.auth.json (readable by the owner only): the password as a salted PBKDF2 hash, never the password;
// the authenticator key; a hash of each sign-in, never the cookie. It is plain HTTP: what protects it is the network or
// the tunnel in front of it. From outside, only the files already listed on a task or a run can be read (the board's
// viewer), and what is listed can't be changed here: otherwise a sign-in could list any file and then read it.

private typealias J = [String: Any]
private let doorEnv = ProcessInfo.processInfo.environment
private let doorHome: String = doorEnv["DOOR_HOME"] ?? URL(fileURLWithPath: CommandLine.arguments[0]).resolvingSymlinksInPath().deletingLastPathComponent().path
private let authFile = doorEnv["DOOR_AUTH"] ?? doorHome + "/remote.auth.json"
private let tokenFile = doorEnv["DOOR_TOKEN_FILE"] ?? doorHome + "/remote.token"
private let namesFile = doorEnv["DOOR_NAMES_FILE"] ?? doorHome + "/door.names"
private let logFile = doorEnv["DOOR_LOG"] ?? NSHomeDirectory() + "/Library/Logs/agent-door.log"
private let passedOn = ["content-type": "Content-Type", "accept": "Accept", "accept-encoding": "Accept-Encoding", "range": "Range"]
private let passedBack = ["content-encoding": "Content-Encoding", "cache-control": "Cache-Control", "x-content-type-options": "X-Content-Type-Options", "etag": "ETag",
                          "last-modified": "Last-Modified", "vary": "Vary",
                          "content-security-policy": "Content-Security-Policy", "referrer-policy": "Referrer-Policy", "content-range": "Content-Range",
                          "accept-ranges": "Accept-Ranges", "content-disposition": "Content-Disposition"]
private let rounds = 600_000
private let stay = 30.0 * 86400
private let doorLock = NSLock()
private var pendingKey: String?                                 // setup in progress: the authenticator key shown, until a code confirms it
private var fails: [String: (count: Int, until: Double)] = [:]  // wrong tries, by the address they came from

private enum Record { case none, broken, set(J) }

private func now() -> Double { Date().timeIntervalSince1970 }
private func sha256hex(_ s: String) -> String { hex(Hash.sha256.of(Array(s.utf8))) }

/// Writes a file only its owner can read, whole or not at all.
private func writePrivate(_ path: String, _ data: Data) {
    let tmp = path + ".tmp"
    try? FileManager.default.removeItem(atPath: tmp)
    FileManager.default.createFile(atPath: tmp, contents: data, attributes: [.posixPermissions: 0o600])
    rename(tmp, path)
}

private func setupToken() -> String {
    if !FileManager.default.fileExists(atPath: tokenFile) {
        let letters = Array("abcdefghjkmnpqrstuvwxyz23456789")      // short enough to stay on one line of a link
        var g = SystemRandomNumberGenerator()
        writePrivate(tokenFile, Data(String((0..<16).map { _ in letters.randomElement(using: &g)! }).utf8))
    }
    return ((try? String(contentsOfFile: tokenFile, encoding: .utf8)) ?? "").trimmed
}

/// The sign-in record. One that can't be read must never count as "not set up".
private func load() -> Record {
    guard FileManager.default.fileExists(atPath: authFile) else { return .none }
    guard let data = FileManager.default.contents(atPath: authFile), let auth = (try? JSONSerialization.jsonObject(with: data)) as? J,
          auth["salt"] is String, auth["hash"] is String, auth["totp"] is String else { return .broken }
    return .set(auth)
}

private func save(_ auth: J) { if let d = try? JSONSerialization.data(withJSONObject: auth) { writePrivate(authFile, d) } }

private func hashed(_ password: String, _ salt: String, _ rounds: Int) -> String { hex(pbkdf2(Array(password.utf8), unhex(salt) ?? [], rounds: rounds)) }

/// The six digits an authenticator shows for a 30-second step (RFC 6238).
func codeAt(_ key: String, _ step: Int) -> String? {
    guard let k = unbase32(key), !k.isEmpty else { return nil }
    let d = Hash.sha1.hmac(k, (0..<8).reversed().map { UInt8(truncatingIfNeeded: step >> (8 * $0)) })
    let at = Int(d[19] & 15)
    let n = (UInt32(d[at]) << 24 | UInt32(d[at + 1]) << 16 | UInt32(d[at + 2]) << 8 | UInt32(d[at + 3])) & 0x7fffffff
    return String(format: "%06d", n % 1_000_000)
}

/// The step `code` belongs to, a step early or late allowed. A step at or before `after` was used already.
private func stepOf(_ key: String, _ code: String, after: Int = 0) -> Int? {
    let at = Int(now()) / 30
    for step in [at, at - 1, at + 1] where step > after { if let c = codeAt(key, step), sameSecret(c, code) { return step } }
    return nil
}

private func locked(_ who: String) -> Int { max(0, Int((fails[who]?.until ?? 0) - now())) }

/// Five wrong tries from one address, then a wait that doubles. Counted by address, so another device's tries don't keep the owner out.
private func failed(_ who: String) {
    let t = now()
    if fails.count > 2000 { fails = fails.filter { $0.value.until >= t } }
    var f = fails[who] ?? (0, 0)
    f.count += 1
    if f.count >= 5 { f.until = t + min(3600, 300 * pow(2, Double(f.count - 5))) }
    fails[who] = f
}

/// A new sign-in: the cookie's value, of which only a hash is kept.
private func signIn(_ auth: inout J) -> String {
    let value = Data(randomBytes(32)).base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    let t = now()
    var sessions = (auth["sessions"] as? J ?? [:]).filter { (($0.value as? NSNumber)?.doubleValue ?? 0) > t }
    sessions[sha256hex(value)] = t + stay
    auth["sessions"] = sessions
    save(auth)
    return value
}

private func escaped(_ s: String) -> String {
    s.replacingOccurrences(of: "&", with: "&amp;").replacingOccurrences(of: "<", with: "&lt;").replacingOccurrences(of: ">", with: "&gt;")
        .replacingOccurrences(of: "\"", with: "&quot;").replacingOccurrences(of: "'", with: "&#x27;")
}

private func pageOf(_ body: String) -> String {
    """
    <!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
    <title>Agent board: sign in</title><style>
    body{margin:0;background:#101a2b;color:#e8edf5;font:16px/1.5 -apple-system,system-ui,sans-serif}
    main{max-width:420px;margin:0 auto;padding:32px 20px}h1{font-size:22px;margin:0 0 4px}p{color:#a9b4c6;margin:8px 0}
    label{display:block;margin:16px 0 4px;font-weight:600}input{width:100%;box-sizing:border-box;font:inherit;padding:12px;border-radius:8px;border:1px solid #3a4a66;background:#0b1320;color:inherit}
    button{margin-top:22px;width:100%;font:inherit;font-weight:600;padding:13px;border:0;border-radius:8px;background:#6db3ff;color:#06203d}
    .bad{color:#ff9a8a;font-weight:600}.key{font:600 18px ui-monospace,Menlo,monospace;letter-spacing:1px;background:#0b1320;border:1px solid #3a4a66;border-radius:8px;padding:12px;word-break:break-all}
    a{color:#8cc4ff}</style></head><body><main>\(body)</main></body></html>
    """
}

private func loginPage(_ problem: String) -> String {
    """
    <h1>Agent board</h1><p>Sign in to see your agents.</p>\(problem)
    <form method="post" action="/door/login"><label for="p">Password</label><input id="p" name="password" type="password" autocomplete="current-password" required autofocus>
    <label for="c">Code from your authenticator</label><input id="c" name="code" inputmode="numeric" pattern="[0-9 ]*" autocomplete="one-time-code" required>
    <button>Sign in</button></form>
    """
}

private func setupForm(_ problem: String, _ token: String, _ key: String, _ link: String) -> String {
    """
    <h1>Set up signing in</h1><p>Once. After this the setup link stops working, and signing in takes your password and a code.</p>\(problem)
    <form method="post" action="/door/setup"><input type="hidden" name="token" value="\(token)">
    <label for="p">Choose a password</label><input id="p" name="password" type="password" autocomplete="new-password" minlength="10" required>
    <p>At least 10 characters. Only a scrambled form of it is kept.</p>
    <label for="q">The same password again</label><input id="q" name="again" type="password" autocomplete="new-password" minlength="10" required>
    <label>Add this key to your authenticator app</label><div class="key">\(key)</div>
    <p><a href="\(link)">Open it in an authenticator on this device</a>, or type the key in by hand (time based, 6 digits).</p>
    <label for="c">Then type the code the app shows</label><input id="c" name="code" inputmode="numeric" pattern="[0-9 ]*" autocomplete="one-time-code" required>
    <button>Save and sign in</button></form>
    """
}

#if canImport(zlib)
private func gzipped(_ data: Data) -> Data? {
    var s = z_stream()
    guard deflateInit2_(&s, 5, Z_DEFLATED, 15 + 16, 8, Z_DEFAULT_STRATEGY, ZLIB_VERSION, Int32(MemoryLayout<z_stream>.size)) == Z_OK else { return nil }
    defer { deflateEnd(&s) }
    var input = [UInt8](data)
    var out = [UInt8](repeating: 0, count: Int(deflateBound(&s, UInt(input.count))) + 64)
    let done: Int32 = input.withUnsafeMutableBufferPointer { i in
        out.withUnsafeMutableBufferPointer { o in
            s.next_in = i.baseAddress; s.avail_in = UInt32(i.count); s.next_out = o.baseAddress; s.avail_out = UInt32(o.count)
            return deflate(&s, Z_FINISH)
        }
    }
    return done == Z_STREAM_END ? Data(out[0..<Int(s.total_out)]) : nil
}
#else
private func gzipped(_ data: Data) -> Data? { nil }       // without zlib the answer goes out as it came
#endif

private func asked(_ port: Int, _ path: String) -> Any? {
    guard let r = ask(port: port, method: "GET", target: path, timeout: 5), r.code == 200 else { return nil }
    return try? JSONSerialization.jsonObject(with: r.body)
}

private func num(_ v: Any?) -> Double { (v as? NSNumber)?.doubleValue ?? 0 }
private func str(_ v: Any?) -> String { v as? String ?? "" }
private func yes(_ v: Any?) -> Bool { (v as? Bool) ?? (num(v) != 0) }

/// The few numbers of the home page, from the board and the mail page.
private func summary(_ boardPort: Int) -> J {
    var out: J = ["board": NSNull(), "agents": NSNull(), "mail": NSNull(), "jobs": NSNull(), "files": [Any]()]
    if let b = asked(boardPort, "/api/board") as? J, let runs = b["runs"] as? [J] {
        func tasks(_ r: J) -> [J] { (r["tasks"] as? [J] ?? []).compactMap { $0["task"] as? J } }
        func sum(_ r: J) -> J { r["summary"] as? J ?? [:] }
        func run(_ r: J) -> J { r["run"] as? J ?? [:] }
        let all = runs.flatMap(tasks)
        func count(_ status: String) -> Int { all.filter { str($0["status"]) == status }.count }
        func reviews(_ r: J) -> Int { tasks(r).filter { str($0["status"]) == "review" }.count }
        let going = runs.filter { num(sum($0)["open"]) != 0 || num(sum($0)["running"]) != 0 || reviews($0) > 0 }
        let jobs = runs.filter { str(run($0)["code"]) == "JOBS" }.flatMap(tasks)
        out["jobs"] = ["waiting": jobs.filter { str($0["status"]) == "queued" }.count, "going": jobs.filter { str($0["status"]) == "running" }.count,
                       "list": Array(jobs.filter { str($0["status"]) != "done" }.map { ["id": str($0["id"]), "title": str($0["title"]).take(120), "status": str($0["status"])] }.suffix(12))] as J
        let held = asked(boardPort, "/api/leases") as? [J] ?? []
        out["files"] = Array(held.map { ["file": str($0["path"]).after(last: "/"), "by": str($0["name"]).isEmpty ? str($0["holder"]).take(8) : str($0["name"])] }.prefix(20))
        out["board"] = [
            "running": count("running"), "queued": count("queued"), "done": count("done"), "review": count("review"), "active": going.count,
            "stranded": Int(runs.reduce(0) { $0 + num(sum($1)["stranded"]) }), "stalled": runs.filter { yes(sum($0)["stalled"]) }.count,
            "stopped": runs.filter { yes(run($0)["stopped"]) }.count, "problems": Array((b["problems"] as? [Any] ?? []).map { "\($0)".take(300) }.prefix(10)),
            "runs": Array(going.map { r -> J in
                ["code": str(run(r)["code"]), "name": str(run(r)["name"]).take(80), "progress": sum(r)["progress"] ?? 0, "running": sum(r)["running"] ?? 0, "review": reviews(r),
                 "flag": yes(run(r)["stopped"]) ? "Stopped" : yes(sum(r)["stalled"]) ? "Stalled" : ""]
            }.prefix(30))] as J
    }
    if let a = asked(boardPort, "/api/agents") as? [J] {
        let mains = a.filter { !yes($0["helper"]) }.compactMap { $0["session"] as? J }
        out["agents"] = ["working": mains.filter { str($0["state"]) == "working" }.count, "idle": mains.filter { str($0["state"]) == "idle" }.count,
                         "helpers": a.filter { yes($0["helper"]) }.count, "large": mains.filter { num($0["contextTokens"]) >= 250_000 }.count] as J
    }
    if let m = asked(8791, "/api/state") as? J, let agents = m["agents"] as? [J] {
        // The same rule as the mail page: mail came since it last looked, and that was over half an hour ago.
        let silent = agents.filter { str($0["name"]) != "robert" && num($0["unread"]) != 0 && num($0["seen"]) >= 1800 && yes($0["newest"]) && num($0["seenAt"]) < num($0["newest"]) }.map { str($0["name"]) }
        out["mail"] = ["forYou": Int(agents.filter { str($0["name"]) == "robert" }.reduce(0) { $0 + num($1["unread"]) }), "messages": (m["stats"] as? J)?["messages"] ?? 0,
                       "inboxes": agents.count, "silent": Array(silent.prefix(12))] as J
    }
    return out
}

private enum Kind { case board, mail }

/// The answers of one door. `inner` is the port of the program behind it.
private struct Door {
    let here: String, port: Int, inner: Int, kind: Kind, known: Set<String>, boardPort: Int

    func say(_ code: Int, _ text: String, _ headers: [String: String] = [:], kind: String = "text/plain") -> Response {
        var h = headers
        h["Cache-Control"] = "no-store"
        return Response(code: code, type: kind + "; charset=utf-8", body: Data(text.utf8), headers: h)
    }
    func page(_ body: String, _ code: Int = 200) -> Response { say(code, pageOf(body), kind: "text/html") }
    func go(_ place: String, cookie: String? = nil) -> Response {
        var h = ["Location": place]
        if let cookie { h["Set-Cookie"] = "door=\(cookie); HttpOnly; SameSite=Strict; Path=/; Max-Age=\(cookie.isEmpty ? 0 : Int(stay))" }
        return say(303, "", h)
    }
    func cookie(_ r: Request) -> String {
        for part in (r.headers["cookie"] ?? "").split(separator: ";") {
            let p = String(part).trimmed
            if p.contains("="), p.before(first: "=") == "door" { return p.after(first: "=") }
        }
        return ""
    }
    func form(_ r: Request) -> [String: String] {
        if r.body.count > 10_000 { return [:] }
        var out: [String: String] = [:]
        for pair in String(decoding: r.body, as: UTF8.self).split(separator: "&") {
            let p = String(pair)
            let k = p.before(first: "=").replacingOccurrences(of: "+", with: " ").removingPercentEncoding ?? ""
            let v = p.contains("=") ? (p.after(first: "=").replacingOccurrences(of: "+", with: " ").removingPercentEncoding ?? "") : ""
            if out[k] == nil && !v.isEmpty { out[k] = v }
        }
        return out
    }
    func home() -> String { kind == .board ? "/home" : "/" }

    func setupPage(_ given: String, _ problem: String = "") -> Response {
        if pendingKey == nil { pendingKey = base32(randomBytes(20)) }
        let key = pendingKey!
        let link = "otpauth://totp/Agent%20board?secret=\(key)&issuer=Agent%20board"
        let shown = stride(from: 0, to: key.count, by: 4).map { String(Array(key)[$0..<min($0 + 4, key.count)]) }.joined(separator: " ")
        return page(setupForm(problem.isEmpty ? "" : "<p class=\"bad\">\(escaped(problem))</p>", escaped(given), shown, escaped(link)), problem.isEmpty ? 200 : 400)
    }

    /// The pages of the door itself. nil when the request was not one of them.
    func signing(_ r: Request, _ path: String) -> Response? {
        guard path.hasPrefix("/door") else { return nil }
        let who = r.peer
        let sent = r.method == "POST" ? form(r) : [:]
        doorLock.lock(); defer { doorLock.unlock() }
        var auth: J?
        if case .set(let a) = load() { auth = a }
        if path == "/door/out" {
            if var a = auth {
                var sessions = a["sessions"] as? J ?? [:]
                sessions[sha256hex(cookie(r))] = nil
                a["sessions"] = sessions
                save(a)
            }
            return go("/door", cookie: "")
        }
        if r.method == "GET" && path == "/door" {
            if auth != nil { return page(loginPage("")) }
            // A link that was copied picks up things: a quote mark, a full stop, a capital from the phone's keyboard.
            let given = (r.query["token"] ?? "").lowercased().replacingOccurrences(of: "[^a-z0-9]", with: "", options: .regularExpression)
            if sameSecret(given, setupToken()) { return setupPage(given) }
            let wrong = given.isEmpty ? "" : "<p class=\"bad\">That token is not the right one. Type it again, 16 letters and digits.</p>"
            return page("<h1>Agent board</h1><p>Signing in is not set up yet. Type the setup token to begin.</p>\(wrong)<form method=\"get\" action=\"/door\">"
                        + "<label for=\"t\">Setup token</label><input id=\"t\" name=\"token\" autocapitalize=\"none\" autocorrect=\"off\" spellcheck=\"false\" autocomplete=\"off\" required autofocus>"
                        + "<button>Continue</button></form>", 401)
        }
        if r.method != "POST" { return say(405, "not here") }
        let wait = locked(who)
        if wait > 0 { return page("<h1>Agent board</h1><p class=\"bad\">Too many wrong tries. Try again in \(wait / 60 + 1) min.</p>", 429) }
        let code = (sent["code"] ?? "").replacingOccurrences(of: "[^0-9]", with: "", options: .regularExpression)
        if path == "/door/setup" {
            let given = sent["token"] ?? ""
            if auth != nil || !sameSecret(given, setupToken()) {
                failed(who)
                return page("<h1>Agent board</h1><p class=\"bad\">This setup link is not valid any more.</p>", 403)
            }
            let password = sent["password"] ?? ""
            if password.count < 10 { return setupPage(given, "The password needs at least 10 characters.") }
            if password != (sent["again"] ?? "") { return setupPage(given, "The two passwords are not the same.") }
            guard let key = pendingKey, let step = stepOf(key, code) else {
                return setupPage(given, "That code does not fit the key. Add the key to the app, then type the code it shows now.")
            }
            let salt = hex(randomBytes(16))
            var made: J = ["salt": salt, "hash": hashed(password, salt, rounds), "rounds": rounds, "totp": key, "last_step": step, "sessions": J()]
            pendingKey = nil
            fails[who] = nil
            let value = signIn(&made)
            try? FileManager.default.removeItem(atPath: tokenFile)      // used up: from here on only `board door reset` makes a setup link
            return go(home(), cookie: value)
        }
        if path == "/door/login", var a = auth {
            // Both are always checked, so a wrong password and a wrong code take the same time and say the same thing.
            let right = sameSecret(hashed(sent["password"] ?? "", str(a["salt"]), (a["rounds"] as? NSNumber)?.intValue ?? rounds), str(a["hash"]))
            let step = stepOf(str(a["totp"]), code, after: (a["last_step"] as? NSNumber)?.intValue ?? 0)
            guard right, let step else {
                failed(who)
                return page(loginPage("<p class=\"bad\">The password or the code is not right. A code works once.</p>"), 401)
            }
            a["last_step"] = step
            fails[who] = nil
            return go(home(), cookie: signIn(&a))
        }
        return say(404, "not here")
    }

    /// nil when the request may pass.
    func signedIn(_ r: Request, _ path: String) -> Response? {
        if case .set(let auth) = load() {
            let mine = cookie(r)
            let until = num((auth["sessions"] as? J)?[sha256hex(mine)])
            if !mine.isEmpty && until > now() { return nil }
            // A page is sent to the sign-in. A call from the page is told plainly, so the board can say so.
            if r.method == "GET" && !path.hasPrefix("/api") { return go("/door") }
            return say(401, "{\"error\":\"Signed out. Open the board again to sign in\"}", kind: "application/json")
        }
        // Until signing in is set up, the token alone lets in.
        let secret = setupToken()
        let sent = r.headers["authorization"] ?? ""
        if (sent.hasPrefix("Bearer ") && sameSecret(String(sent.dropFirst(7)), secret)) || sameSecret(cookie(r), secret) { return nil }
        if path == "/" && sameSecret(r.query["token"] ?? "", secret) { return go("/", cookie: secret) }
        return say(401, "{\"error\":\"Open the setup link first: /door?token=TOKEN\"}", kind: "application/json")
    }

    func answer(_ r: Request) -> Response {
        // Only by the address it was started for: a page elsewhere must not be able to reach in under another name.
        guard known.contains((r.headers["host"] ?? "").lowercased()) else { return say(403, "use http://" + here) }
        guard ["GET", "HEAD", "POST", "PATCH", "PUT", "DELETE"].contains(r.method) else { return say(405, "not here") }
        // One plain spelling of an address only, so this door and the program behind it can't read it two ways.
        let t = r.target
        if !t.hasPrefix("/") || t.hasPrefix("//") || t.contains("#") || t.contains("\\") { return say(400, "not a plain address") }
        if case .broken = load() { return say(503, "The sign-in record can't be read. On the computer, run: board door reset") }
        let path = t.before(first: "?")
        if let done = signing(r, path) { return done }
        if let done = signedIn(r, path) { return done }
        // The home page: the door's own, with numbers from both tools.
        if kind == .board && r.method == "GET" && ["/home", "/home/summary", "/home/changes"].contains(path) {
            if path == "/home/summary" {
                return say(200, String(decoding: (try? JSONSerialization.data(withJSONObject: summary(boardPort))) ?? Data("{}".utf8), as: UTF8.self), kind: "application/json")
            }
            guard let text = try? String(contentsOfFile: path == "/home" ? doorHome + "/home.html" : doorHome + "/../docs/changes.md", encoding: .utf8) else { return say(404, "not here") }
            return say(200, text, kind: path == "/home" ? "text/html" : "text/plain")
        }
        let parts = path.lowercased().split(separator: "/").map(String.init)
        // The viewer's own addresses pass with any file name: the board reads them itself and refuses whatever is not listed.
        let viewed = kind == .board && (r.method == "GET" || r.method == "HEAD") && path.range(of: "^/api/view/(task|run)/[A-Za-z0-9-]+/[0-9]+/", options: .regularExpression) != nil
        if !viewed && (path.lowercased().contains("/files/") || parts.contains("files") || path.contains("%")) {
            return say(403, "{\"error\":\"Files can only be read on the computer the board runs on\"}")
        }
        // What only the sessions on the computer do: say which pane and process they are, and take what was written to them.
        // From outside, the first would let a pane be named that is not an agent's, and words typed there would be commands.
        if kind == .board && Array(parts.prefix(2)) == ["api", "sessions"] && (r.method == "PUT" || Array(parts.suffix(2)) == ["notes", "take"]) {
            return say(403, "{\"error\":\"Only a session on the computer the board runs on can do this\"}")
        }
        // Which files can be read is decided on the computer itself.
        if kind == .board && r.method == "PATCH" {
            guard let sent = (try? JSONSerialization.jsonObject(with: r.body)) as? J else { return say(400, "{\"error\":\"Bad JSON\"}", kind: "application/json") }
            if sent["files"] != nil || sent["docs"] != nil {
                return say(403, "{\"error\":\"Files and documents can only be listed on the computer the board runs on\"}", kind: "application/json")
            }
        }
        // The mail page reads, and does the two things its owner can do there: mark as read and answer.
        if kind == .mail && r.method != "GET" && !(r.method == "POST" && ["/api/read", "/api/answer"].contains(path)) {
            return say(405, "the mail page only reads, marks as read and answers")
        }
        var headers: [String: String] = [:]
        for (low, name) in passedOn { if let v = r.headers[low], !v.isEmpty { headers[name] = v } }
        guard let got = ask(port: inner, method: r.method, target: t, headers: headers, body: r.body) else {
            return say(502, kind == .board ? "the board is not answering" : "the mail page is not answering")
        }
        var back: [String: String] = [:]
        for (low, name) in passedBack { if let v = got.headers[low], !v.isEmpty { back[name] = v } }
        var data = got.body
        // Over a slow line the size counts. What the inner server did not pack is packed here.
        let sentKind = (got.headers["content-type"] ?? "").before(first: ";").trimmed
        if got.code == 200, data.count > 1000, got.headers["content-encoding"] == nil, (r.headers["accept-encoding"] ?? "").contains("gzip"),
           sentKind.hasPrefix("text/") || ["application/json", "application/wasm", "image/svg+xml"].contains(sentKind), let packed = gzipped(data) {
            data = packed
            back["Content-Encoding"] = "gzip"
            back["Vary"] = "Accept-Encoding"
        }
        return Response(code: got.code, type: got.headers["content-type"] ?? "", body: data, headers: back)
    }
}

private let logLock = NSLock()
/// Who asked for what and what was answered. Never a body, and a token in the address is left out.
private func logLine(_ r: Request, _ port: Int, _ code: Int) {
    let f = DateFormatter()
    f.locale = Locale(identifier: "en_US_POSIX")
    f.dateFormat = "dd/MMM/yyyy HH:mm:ss"
    let target = r.target.replacingOccurrences(of: "token=[^ &]+", with: "token=…", options: .regularExpression)
    let line = "\(f.string(from: Date())) \(r.peer) :\(port) \"\(r.method) \(target) HTTP/1.1\" \(code) -\n"
    logLock.lock(); defer { logLock.unlock() }
    if let h = FileHandle(forWritingAtPath: logFile) { h.seekToEndOfFile(); h.write(Data(line.utf8)); try? h.close() }
    else { FileManager.default.createFile(atPath: logFile, contents: Data(line.utf8)) }
}

private func leave(_ why: String, _ code: Int32 = 1) -> Never { FileHandle.standardError.write(Data((why + "\n").utf8)); exit(code) }

/// Known answers for every function in Hashes.swift, and one authenticator code.
private func checkHashes() -> Bool {
    let abc = Array("abc".utf8)
    let long = [UInt8](repeating: UInt8(ascii: "a"), count: 1000)
    let checks: [(String, String, String)] = [
        ("SHA-256 of abc", hex(Hash.sha256.of(abc)), "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"),
        ("SHA-256 of nothing", hex(Hash.sha256.of([])), "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
        ("SHA-256 of 1000 a", hex(Hash.sha256.of(long)), "41edece42d63e8d9bf515a9ba6932e1c20cbc9f5a5d134645adb5db1b9737ea3"),
        ("SHA-1 of abc", hex(Hash.sha1.of(abc)), "a9993e364706816aba3e25717850c26c9cd0d89d"),
        ("HMAC-SHA-1, RFC 2202 case 2", hex(Hash.sha1.hmac(Array("Jefe".utf8), Array("what do ya want for nothing?".utf8))), "effcdf6ae5eb2fa2d27416d5f184df9c259a7c79"),
        ("HMAC-SHA-256, RFC 4231 case 2", hex(Hash.sha256.hmac(Array("Jefe".utf8), Array("what do ya want for nothing?".utf8))), "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"),
        ("PBKDF2, 1 round", hex(pbkdf2(Array("password".utf8), Array("salt".utf8), rounds: 1)), "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b"),
        ("PBKDF2, 4096 rounds", hex(pbkdf2(Array("password".utf8), Array("salt".utf8), rounds: 4096)), "c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a"),
        ("base32", base32(Array("foobar".utf8)), "MZXW6YTBOI======"),
        ("base32 back", String(decoding: unbase32("MZXW6YTBOI======") ?? [], as: UTF8.self), "foobar"),
        ("authenticator code, RFC 6238 at 59 s", codeAt(base32(Array("12345678901234567890".utf8)), 1) ?? "", "287082"),
        ("authenticator code, RFC 6238 at 1111111109 s", codeAt(base32(Array("12345678901234567890".utf8)), 1111111109 / 30) ?? "", "081804"),
    ]
    var good = true
    for (name, got, want) in checks where got != want { good = false; print("WRONG: \(name): got \(got), should be \(want)") }
    let began = Date()
    _ = pbkdf2(Array("a password to time".utf8), randomBytes(16), rounds: rounds)
    print(String(format: "Scrambling a password at a sign-in takes %.2f s here", Date().timeIntervalSince(began)))
    print(good ? "The door's hash functions give the known answers: \(checks.count) of \(checks.count)" : "The door must not be used until these are right")
    return good
}

func runDoor(_ args: [String]) -> Never {
    setvbuf(stdout, nil, _IOLBF, 0)
    if args == ["check"] { exit(checkHashes() ? 0 : 1) }
    if args == ["reset"] {
        for path in [authFile, tokenFile] { try? FileManager.default.removeItem(atPath: path) }
        print("Forgotten. The new setup link ends in /door?token=\(setupToken()) (start the door again first)")
        exit(0)
    }
    if args == ["signout"] {
        guard case .set(var auth) = load() else { leave("Signing in is not set up, so nobody is signed in") }
        auth["sessions"] = J()
        save(auth)
        print("Every device is signed out. The password and the authenticator still work")
        exit(0)
    }
    guard args.count == 1 || args.count == 3, !args[0].isEmpty, args.count == 1 || (Int(args[1]) != nil && Int(args[2]) != nil) else {
        leave("board door ADDRESS [BOARDPORT MAILPORT] | board door reset | board door signout | board door check")
    }
    let address = args[0]
    if case .set = load() { try? FileManager.default.removeItem(atPath: tokenFile) }     // signing in is set up, so the setup token is of no more use
    let ports = args.count == 3 ? [Int(args[1])!, Int(args[2])!] : [8792, 8793]
    let boardPort = Int(doorEnv["DOOR_BOARD_PORT"] ?? "") ?? 8790
    // Other names this door may be asked for by, one a line in door.names: the name a tunnel gives it, as the browser sends it.
    let named = Set(((try? String(contentsOfFile: namesFile, encoding: .utf8)) ?? "").split(separator: "\n").map { String($0) }
        .filter { !$0.trimmed.isEmpty && !$0.hasPrefix("#") }.map { $0.trimmed.lowercased() })
    func door(_ port: Int, _ inner: Int, _ kind: Kind) -> Door {
        let here = "\(address):\(port)"
        return Door(here: here, port: port, inner: inner, kind: kind, known: Set([here]).union(named).union(named.filter { !$0.contains(":") }.map { "\($0):\(port)" }), boardPort: boardPort)
    }
    func run(_ d: Door) -> Never {
        do { try serve(host: address, port: d.port, lenient: true) { r in let a = d.answer(r); logLine(r, d.port, a.code); return a } }
        catch { leave("\(error)") }
    }
    let state: String
    switch load() {
    case .broken: state = "the sign-in record can't be read: run board door reset"
    case .set: state = "sign in with password and code"
    case .none: state = "set up at /door?token=… (token in remote.token)"
    }
    print("board http://\(address):\(ports[0])/   mail http://\(address):\(ports[1])/   \(state)")
    let mail = door(ports[1], 8791, .mail)
    Thread.detachNewThread { run(mail) }
    run(door(ports[0], boardPort, .board))
}

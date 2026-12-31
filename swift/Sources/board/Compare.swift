import Foundation

// board compare URL URL [STEPS]: sends the same requests to two boards on this computer and says where their answers differ.
//
//     board compare http://127.0.0.1:8798 http://127.0.0.1:8797
//
// It is how the Swift board is held to the Kotlin one. Start both on spare ports, each with its own copy of the same
// board.json: the requests change what they are given. Times differ between two servers by a few milliseconds, so a time
// counts as equal to any other time (TIME_SLACK_MS apart at most), and a number of minutes as equal within a twentieth.

private typealias J = [String: Any]
private let slack = Double(ProcessInfo.processInfo.environment["TIME_SLACK_MS"] ?? "") ?? 120_000
private var ports = [0, 0]
private var bad = 0, done = 0

private func portOf(_ url: String) -> Int { Int(url.after(first: "/").after(first: "/").before(first: "/").after(last: ":")) ?? 0 }
private func isBool(_ n: NSNumber) -> Bool { String(cString: n.objCType) == "c" }
private func short(_ v: Any, _ n: Int) -> String { String("\(v)".prefix(n)) }
private func json(_ v: Any) -> String {
    guard JSONSerialization.isValidJSONObject([v]), let d = try? JSONSerialization.data(withJSONObject: [v]) else { return "\(v)" }
    return String(String(decoding: d, as: UTF8.self).dropFirst().dropLast())
}

/// The first place two answers differ, or nil.
private func differ(_ a: Any, _ b: Any, _ at: String = "") -> String? {
    if let x = a as? J, let y = b as? J {
        for k in Set(x.keys).union(y.keys).sorted() where k != "version" {
            guard let p = x[k], let q = y[k] else { return "\(at).\(k): only in \(x[k] != nil ? "first" : "second") (\(short(json(x[k] ?? y[k]!), 80)))" }
            if let d = differ(p, q, "\(at).\(k)") { return d }
        }
        return nil
    }
    if let x = a as? [Any], let y = b as? [Any] {
        if x.count != y.count { return "\(at): \(x.count) against \(y.count) entries" }
        for i in x.indices { if let d = differ(x[i], y[i], "\(at)[\(i)]") { return d } }
        return nil
    }
    if let x = a as? NSNumber, let y = b as? NSNumber {
        if isBool(x) || isBool(y) { return isBool(x) && isBool(y) && x.boolValue == y.boolValue ? nil : "\(at): \(x) against \(y)" }
        let p = x.doubleValue, q = y.doubleValue
        if p > 1.6e12 && q > 1.6e12 { return abs(p - q) < slack ? nil : "\(at): times \(x) against \(y)" }
        return abs(p - q) <= 0.05 ? nil : "\(at): \(x) against \(y)"
    }
    if let x = a as? String, let y = b as? String { return x == y ? nil : "\(at): '\(short(x, 120))' against '\(short(y, 120))'" }
    if a is NSNull && b is NSNull { return nil }
    return "\(at): '\(short(a, 120))' against '\(short(b, 120))'"
}

private func send(_ port: Int, _ method: String, _ path: String, _ body: Any?, _ kind: String?, _ raw: Data?) -> (code: Int, body: Data) {
    let writes = ["POST", "PATCH", "PUT"].contains(method)
    let data = raw ?? body.flatMap { try? JSONSerialization.data(withJSONObject: $0) } ?? Data()
    var headers: [String: String] = [:]
    if let kind, writes { headers["Content-Type"] = kind }
    guard let r = ask(port: port, method: method, target: path, headers: headers, body: data, timeout: 60) else { return (0, Data("no answer".utf8)) }
    return (r.code, r.body)
}

/// Text with the parts that may differ between two boards taken out: dates, ports, and lengths of time.
private func settled(_ d: Data) -> String {
    let s = String(data: d, encoding: .isoLatin1) ?? ""
    return s.replacingOccurrences(of: #"\d{4}-\d\d-\d\d \d\d:\d\d|:\d{4,5}\b|\d+ h \d+ min|\d+ h\b"#, with: "T", options: .regularExpression)
}

@discardableResult
private func same(_ method: String, _ path: String, _ body: Any? = nil, text: Bool = false, kind: String? = "application/json", raw: Data? = nil) -> Any {
    done += 1
    let a = send(ports[0], method, path, body, kind, raw), b = send(ports[1], method, path, body, kind, raw)
    var why: String?
    let pa = try? JSONSerialization.jsonObject(with: a.body, options: [.fragmentsAllowed]), pb = try? JSONSerialization.jsonObject(with: b.body, options: [.fragmentsAllowed])
    if a.code != b.code {
        why = "status \(a.code) against \(b.code): \(short(String(decoding: a.body, as: UTF8.self), 150)) against \(short(String(decoding: b.body, as: UTF8.self), 150))"
    } else if text || a.body.isEmpty || b.body.isEmpty {
        if a.body != b.body, case let (x, y) = (settled(a.body), settled(b.body)), x != y {
            let la = x.components(separatedBy: "\n"), lb = y.components(separatedBy: "\n")
            let first = zip(la, lb).enumerated().first { $0.element.0 != $0.element.1 }?.offset ?? min(la.count, lb.count)
            why = "text differs at line \(first + 1): \(la.dropFirst(first).prefix(1)) against \(lb.dropFirst(first).prefix(1))"
        }
    } else if let pa, let pb {
        why = differ(pa, pb)
        // How broken JSON is described comes from each language's own reader. Both refuse it with 400.
        let readers = "Unexpected JSON token|Expected start of|is required for type|Failed to convert"
        if why != nil, a.code == 400, [a.body, b.body].contains(where: { String(decoding: $0, as: UTF8.self).range(of: readers, options: .regularExpression) != nil }) { why = nil }
    } else if a.body != b.body { why = "bodies differ and are not JSON" }
    if let why {
        bad += 1
        print("DIFFERENT  \(method) \(path)\n           \(why)")
    }
    return (text ? nil : pa) ?? a.body
}

/// The same numbers every time for one seed, so both boards walk the same way and a difference can be found again.
private struct Dice {
    var state: UInt64
    init(_ seed: Int) { state = UInt64(seed) &* 0x9E3779B97F4A7C15 &+ 1 }
    mutating func next() -> UInt64 {
        state &+= 0x9E3779B97F4A7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58476D1CE4E5B9
        z = (z ^ (z >> 27)) &* 0x94D049BB133111EB
        return z ^ (z >> 31)
    }
    mutating func chance() -> Double { Double(next() >> 11) / Double(1 << 53) }
    mutating func int(_ from: Int, _ to: Int) -> Int { from + Int(next() % UInt64(to - from + 1)) }
    mutating func pick<T>(_ of: [T]) -> T { of[int(0, of.count - 1)] }
    mutating func some<T>(_ of: [T], _ n: Int) -> [T] { var left = of, out: [T] = []; for _ in 0..<min(n, of.count) { out.append(left.remove(at: int(0, left.count - 1))) }; return out }
}

func compare(_ args: [String]) -> Never {
    guard args.count >= 2, portOf(args[0]) > 0, portOf(args[1]) > 0 else {
        FileHandle.standardError.write(Data("usage: board compare http://127.0.0.1:PORT http://127.0.0.1:PORT [STEPS]\n".utf8))
        exit(2)
    }
    ports = [portOf(args[0]), portOf(args[1])]
    let cc = ["claude-code"]
    func task(_ key: String, _ title: String, _ more: J = [:], needs: [String]? = ["claude-code"]) -> J {
        var t: J = ["key": key, "title": title]
        if let needs { t["needs"] = needs }
        return t.merging(more) { _, new in new }
    }

    // ---- what is there already
    let board = same("GET", "/api/board") as? J ?? [:]
    same("GET", "/api", text: true)
    same("GET", "/api/leases")
    same("GET", "/api/agents")
    same("GET", "/api/agents")
    same("GET", "/api/board")
    let views = board["runs"] as? [J] ?? []
    let runs = views.compactMap { $0["run"] as? J }
    for r in runs {
        let id = r["id"] as? String ?? "", code = r["code"] as? String ?? ""
        same("GET", "/api/runs/\(id)")
        same("GET", "/api/runs/\(code.lowercased())/ready")
        same("GET", "/api/runs/\(code)/handoff", text: true)
    }
    var sessions = Set<String>()
    for r in views {
        for t in (r["tasks"] as? [J] ?? []).prefix(40) {
            let inner = t["task"] as? J ?? [:], id = inner["id"] as? String ?? ""
            same("GET", "/api/tasks/\(id)/agents")
            if let s = (t["session"] as? J)?["id"] as? String { sessions.insert(s) }
            for i in (inner["files"] as? [Any] ?? []).prefix(2).indices { same("GET", "/api/tasks/\(id)/files/\(i)") }
        }
    }
    for s in sessions.sorted().prefix(25) {
        same("GET", "/api/sessions/\(s)/tail", text: true)
        same("GET", "/api/sessions/\(s)/notices")
        same("GET", "/api/sessions/\(s)/quiet?after=10")
    }
    same("GET", "/api/sessions/nobody/tail")
    same("GET", "/api/sessions/nobody/screen")
    same("POST", "/api/sessions/nobody/open")
    same("POST", "/api/sessions/nobody/type", ["text": "hello"])
    same("GET", "/api/runs/NOPE")
    same("GET", "/api/runs/NOPE/handoff")
    same("GET", "/api/tasks/nope/agents")
    same("GET", "/api/tasks/nope/files/0")
    same("GET", "/lite.html", text: true)
    same("GET", "/nothing-here.html", text: true)

    // ---- a run from start to end
    same("POST", "/api/runs", ["name": ""])
    same("POST", "/api/runs", ["name": "x", "maxParallel": 0])
    same("POST", "/api/runs", ["name": "x", "budgetUsd": -1])
    same("POST", "/api/runs", ["name": "x", "nmae": 1])
    same("POST", "/api/runs", ["name": "x"], kind: "text/plain")
    same("POST", "/api/runs", raw: Data("{not json".utf8))
    same("POST", "/api/runs", ["name": "x", "code": "1bad"])
    let run = same("POST", "/api/runs", ["name": "Swift Compare run", "goal": " See both boards agree ", "budgetUsd": 3.5, "maxParallel": 2, "notDoing": "nothing"]) as? J ?? [:]
    let rid = run["id"] as? String ?? ""
    var rc = run["code"] as? String ?? ""
    same("POST", "/api/runs", ["name": "Second", "code": rc])
    same("POST", "/api/runs", ["name": "Swift Compare run"])
    let T = "/api/runs/\(rc)/tasks"
    same("POST", T, ["tasks": [Any]()])
    same("POST", T, ["tasks": [task("a b", "t")]])
    same("POST", T, ["tasks": [task("a", " ")]])
    same("POST", T, ["tasks": [task("a", "t", needs: [])]])
    same("POST", T, ["tasks": [task("a", "t", needs: nil)]])
    same("POST", T, ["tasks": [task("a", "t", ["deps": ["zz"]])]])
    same("POST", T, ["tasks": [task("a", "t", ["deps": ["b"]]), task("b", "t", ["deps": ["a"]])]])
    same("POST", T, ["tasks": [task("a", "t", ["area": String(repeating: "x", count: 30)])]])
    same("POST", T, ["tasks": [task("a", "t", ["reviews": "a"])]])
    same("POST", T, ["tasks": [task("a", "t", ["extra": 1])]])
    same("POST", T, ["tasks": [
        task("plan", " Plan it ", ["estimateMin": 5, "area": "Core"], needs: ["claude-code", "claude-code"]),
        task("build", "Build it", ["deps": ["plan"], "estimateMin": 20, "priority": "low", "area": "Core"]),
        task("check", "Check it", ["deps": ["build"], "reviews": "build", "priority": "high"]),
        task("docs", "Write it up", ["deps": ["plan"], "info": "words", "model": "claude-haiku-5-5"]),
        task("radar", "Needs what is not there", needs: ["no-such-api"]),
        task("local", "Needs a key", ["estimateMin": 2.5], needs: ["claude-api"]),
    ]])
    same("POST", T, ["tasks": [task("plan", "again")]])
    same("GET", "/api/runs/\(rid)")
    same("GET", "/api/runs/\(rc)/ready")
    let P = "/api/tasks/\(rc)-"
    same("POST", P + "build/claim", ["agent": "a1"])
    same("POST", P + "radar/claim", J())
    same("POST", P + "plan/claim", ["agent": "planner", "model": "claude-opus-5-6", "x": 1])
    same("POST", P + "plan/claim", ["agent": "planner", "model": "claude-opus-5-6"])
    same("POST", P + "plan/claim", ["agent": "other"])
    same("PATCH", P + "plan", ["progress": 101])
    same("PATCH", P + "plan", ["etaMin": -1])
    same("PATCH", P + "plan", ["progress": 40, "etaMin": 3, "log": "Half way"])
    same("PATCH", P + "plan", ["area": "Elsewhere"])
    same("PATCH", P + "plan", ["title": "  "])
    same("PATCH", P + "plan", ["links": [["label": "x", "url": "file:///etc/passwd"]]])
    same("PATCH", P + "plan", ["files": [["path": "relative.txt"]]])
    same("PATCH", P + "plan", ["status": "review"])
    same("PATCH", P + "plan", ["status": "done"])
    same("PATCH", P + "plan", ["ask": "Is it right?", "options": ["yes", "no"]])
    same("GET", "/api/runs/\(rid)")
    same("PATCH", P + "plan", ["status": "review", "ask": "Is this plan right?", "options": ["yes", "no"], "result": "The plan"])
    same("PATCH", P + "plan", ["status": "running", "log": "You: go on"])
    same("POST", P + "plan/usage", ["inputTokens": 1000, "outputTokens": 500, "cacheReadTokens": 20000, "cacheWriteTokens": 300, "cacheWrite1hTokens": 10])
    same("POST", P + "plan/usage", ["model": "who-knows", "inputTokens": 5])
    same("POST", P + "plan/usage", ["inputTokens": -5])
    same("POST", P + "plan/usage", ["costUsd": 0.5])
    same("PATCH", P + "plan", ["status": "done", "result": "Planned", "files": [["path": "/etc/hosts", "note": "look", "line": 3], ["path": "~/.ssh/id_rsa"], ["path": "/nope/none"], ["path": "/tmp/"]]])
    for i in 0..<5 { same("GET", P + "plan/files/\(i)") }
    same("GET", P + "plan/files/x")
    same("POST", P + "plan/files/2/reveal")
    same("POST", P + "plan/files/9/reveal")
    same("GET", "/api/runs/\(rc)/ready")
    same("POST", P + "docs/claim", ["agent": "writer"])
    same("POST", P + "docs/usage", ["inputTokens": 150000, "outputTokens": 1000])
    same("POST", P + "build/claim", ["agent": "builder", "model": "claude-fable-5-2[1m]"])
    same("PATCH", P + "build", ["status": "failed", "log": "It broke"])
    same("PATCH", P + "build", ["status": "running"])
    same("GET", "/api/runs/\(rid)")
    same("PATCH", P + "build", ["status": "queued"])
    same("POST", P + "build/claim", ["agent": "builder"])
    same("PATCH", P + "build", ["status": "done"])
    same("PATCH", P + "build", ["status": "done", "log": "You: fine"])
    same("POST", P + "check/claim", J())
    same("POST", P + "check/claim", ["agent": "Builder"])
    same("POST", P + "check/claim", ["agent": "fresh-eyes"])
    let hex = "89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c4890000000d49444154789c6360000002000001e221bc330000000049454e44ae426082"
    let png = Data(stride(from: 0, to: hex.count, by: 2).map { UInt8(hex.dropFirst($0).prefix(2), radix: 16)! })
    same("PUT", P + "check/images/shot.png", kind: "image/png", raw: png)
    same("PUT", P + "check/images/bad%20name.png", kind: "image/png", raw: png)
    same("PUT", P + "check/images/empty.png", kind: "image/png", raw: Data())
    same("GET", P + "check/images/shot.png", text: true)
    same("GET", P + "check/images/other.png")
    same("PATCH", P + "check", ["status": "done"])
    same("PATCH", P + "docs", ["status": "cancelled"])
    same("GET", "/api/runs/\(rc)/handoff", text: true)

    // ---- the viewer of listed files and documents
    let folder = NSTemporaryDirectory() + "board-compare-docs"
    try? FileManager.default.createDirectory(atPath: folder + "/sub", withIntermediateDirectories: true)
    for (name, text) in [("page.html", "<h1>Hi</h1><img src=\"sub/a.png\">"), ("notes.md", "# Title\n\nwords"), ("style.css", "h1{}"), ("run.html", "<script src=a.js></script>"), ("a.js", "1"), ("sub/a.png", "not really"), ("secret.txt", "no"), (".env", "K=1")] {
        try? text.write(toFile: folder + "/" + name, atomically: true, encoding: .utf8)
    }
    symlink("/etc/hosts", folder + "/sub/out.png")
    same("PATCH", "/api/runs/\(rc)", ["docs": [["path": "relative.md"]]])
    same("PATCH", "/api/runs/\(rc)", ["docs": [["path": folder + "/notes.md", "label": " Notes "], ["path": folder + "/page.html"], ["path": "~/.ssh/id_rsa"], ["path": folder + "/none.pdf"], ["path": folder], ["path": folder + "/.env"], ["path": folder + "/run.html"]]])
    same("GET", "/api/runs/\(rid)")
    same("GET", "/api/runs/\(rc)/handoff", text: true)
    for i in 0..<8 {
        same("GET", "/api/view/run/\(rc)/\(i)")
        same("GET", "/api/view/run/\(rc)/\(i)/raw")
    }
    for rest in ["page.html", "style.css", "sub/a.png", "secret.txt", ".env", "sub/out.png", "sub/none.png", "sub", "..%2F..%2Fetc%2Fhosts", "sub/%2e%2e/%2e%2e/a.png", "notes.md"] {
        same("GET", "/api/view/run/\(rc)/1/\(rest)")
    }
    // A Markdown page: the pictures in its folder and nothing else, judged by where a link leads.
    for (name, to) in [("sub/in.png", "../secret.txt"), ("sub/page.png", "../page.html"), ("sub/same.png", "a.png"), ("sub/hidden.png", "../.env")] { symlink(to, folder + "/" + name) }
    try? "<svg xmlns=\"http://www.w3.org/2000/svg\"/>".write(toFile: folder + "/sub/b.svg", atomically: true, encoding: .utf8)
    for rest in ["sub/a.png", "sub/same.png", "sub/b.svg", "sub/in.png", "sub/page.png", "sub/hidden.png", "sub/out.png", "sub/none.png", "page.html", "a.js", "secret.txt", ".env", "sub/%2e%2e/sub/a.png"] {
        same("GET", "/api/view/run/\(rc)/0/\(rest)")
    }
    same("GET", "/api/view/run/\(rc)/6/a.js")
    same("GET", "/api/view/run/\(rc)/0/style.css")
    same("GET", "/api/view/run/NOPE/0")
    same("GET", "/api/view/task/nope/0")
    same("GET", "/api/view/task/\(rc)-plan/0")
    same("GET", "/api/view/task/\(rc)-plan/0/raw", text: true)
    same("GET", "/api/view/task/\(rc)-plan/1/raw")
    same("GET", "/api/view/task/\(rc)-plan/x")
    same("GET", "/view.html", text: true)

    // ---- stop the line
    same("POST", "/api/runs/\(rc)/stop", ["reason": " "])
    same("POST", "/api/runs/\(rc)/stop", ["reason": "Tests are red", "by": "checker"])
    same("POST", "/api/runs/\(rc)/stop", ["reason": "again"])
    same("POST", P + "local/claim", ["agent": "x"])
    same("GET", "/api/runs/\(rid)")
    same("POST", "/api/runs/\(rc)/resume")
    // Everything at once. Never with "hard": the boards hold copies of real sessions, and that would interrupt their terminals.
    same("POST", "/api/stop", J())
    same("POST", "/api/stop", ["reason": " "])
    same("POST", "/api/stop", ["reason": "x", "more": 1])
    same("POST", "/api/runs/\(rc)/stop", ["reason": "Stopped by itself", "by": "checker"])
    same("POST", "/api/stop", ["reason": "  The build is broken  ", "by": " owner "])
    same("GET", "/api/board")
    same("POST", "/api/stop", ["reason": "again"])
    same("POST", "/api/resume")
    same("GET", "/api/board")
    same("POST", "/api/resume", J())
    same("POST", "/api/runs/\(rc)/resume")
    same("PATCH", "/api/runs/\(rc)", ["name": " Renamed ", "goal": "g", "code": "zq9", "notDoing": "n"])
    rc = "ZQ9"
    same("PATCH", "/api/runs/\(rc)", ["code": runs.first?["code"] as? String ?? "JOBS"])
    same("PATCH", "/api/runs/\(rc)", ["name": ""])

    // ---- sessions, notes, leases, jobs
    let S = "cmp-session-1"
    same("PUT", "/api/sessions/\(S)", ["id": "x", "project": "-Users-someone-Documents-git-thing",
                                       "uses": [["model": "claude-opus-5-6", "inputTokens": 10, "outputTokens": 20, "cacheReadTokens": 5], ["model": "mystery", "inputTokens": 1]],
                                       "contextTokens": 300000, "baseTokens": 20000, "tasks": ["\(rc)-local": 5, "\(rid)-radar": 7], "mail": "thing/code@main", "repo": "thing", "branch": "main", "cwd": "/tmp/thing/", "calls": 3])
    same("PUT", "/api/sessions/\(S).agent-abc", ["id": "x", "parent": S, "named": ["\(rc)-local", "\(rc)-local"], "brief": "Do the thing"])
    same("PUT", "/api/sessions/bad%20id", ["id": "x"])
    same("PUT", "/api/sessions/\(S)2", ["id": "x", "rex": "nonsense"])
    same("PUT", "/api/sessions/\(S)2", ["id": "x", "contextTokens": -1])
    same("PUT", "/api/sessions/\(S)2", ["id": "x"], kind: "text/plain")
    same("GET", "/api/agents")
    same("GET", "/api/tasks/\(rc)-local/agents")
    same("POST", "/api/sessions/\(S)/notes", ["text": ""])
    same("POST", "/api/sessions/\(S)/notes", ["text": " Please look at this ", "task": "\(rc)-local"])
    same("POST", "/api/sessions/\(S).agent-abc/notes", ["text": "hi"])
    same("POST", "/api/sessions/\(S)/type", ["text": "hi"])
    same("POST", "/api/sessions/\(S).agent-abc/type", ["text": "hi"])
    same("GET", "/api/sessions/\(S)/screen")
    same("POST", "/api/sessions/\(S)/open")
    same("POST", "/api/sessions/\(S).agent-abc/open")
    same("GET", "/api/sessions/\(S)/tail")
    same("GET", "/api/agents")
    same("POST", "/api/sessions/\(S)/notes/take")
    same("POST", "/api/sessions/\(S)/notes/take")
    same("GET", "/api/sessions/\(S)/notices")
    same("PUT", "/api/sessions/\(S).agent-abc", ["id": "x", "parent": S, "named": ["\(rc)-local"], "ended": true])
    same("PUT", "/api/sessions/\(S)", ["id": "x", "ended": true, "tasks": ["\(rc)-local": 5]])
    same("POST", "/api/sessions/\(S)/notes", ["text": "too late"])
    same("GET", "/api/board")

    let L = "/api/leases"
    same("POST", L, ["holder": "one", "paths": [String]()])
    same("POST", L, ["holder": "one", "paths": ["relative"]])
    same("POST", L, ["holder": "one", "paths": ["/a/../b"]])
    same("POST", L, ["holder": "bad holder!", "paths": ["/a"]])
    same("POST", L, ["holder": "one", "paths": ["/a"], "minutes": 0])
    same("POST", L, ["holder": "one", "paths": ["/cmp/a.txt", "/cmp/dir/", "/cmp/a.txt"], "name": "first", "task": "X-1"])
    same("POST", L, ["holder": "two", "paths": ["/cmp/b.txt", "/cmp/a.txt"]])
    same("POST", L, ["holder": "two", "paths": ["/cmp/dir/inner/file"]])
    same("POST", L, ["holder": "two", "paths": ["/cmp/"]])
    same("POST", L, ["holder": "two", "paths": ["/cmp/b.txt"], "minutes": 240])
    same("GET", L)
    same("POST", L + "/release", ["holder": "one", "paths": ["/cmp/a.txt"]])
    same("POST", L, ["holder": "two", "paths": ["/cmp/a.txt"]])
    same("POST", L + "/release", ["holder": "two"])
    same("POST", L + "/release", ["holder": "one"])
    same("GET", L)

    same("POST", "/api/jobs", ["title": ""])
    same("POST", "/api/jobs", ["title": "A small job from the comparison", "info": "details", "priority": "high"])
    same("POST", "/api/jobs", ["title": "Another"])
    same("GET", "/api/runs/JOBS")

    same("POST", "/api/apis", ["id": "bad id", "name": "x", "kind": "manual"])
    same("POST", "/api/apis", ["id": "cmp-url", "name": "x", "kind": "url"])
    same("POST", "/api/apis", ["id": "cmp-manual", "name": "By hand", "kind": "manual", "available": true])
    same("POST", "/api/apis", ["id": "cmp-env", "name": "Env", "kind": "env", "target": "HOME"])
    same("POST", "/api/apis", ["id": "cmp-url", "name": "Nothing there", "kind": "url", "target": "http://127.0.0.1:9/none"])
    same("POST", "/api/apis", ["id": "cmp-cmd", "name": "Missing", "kind": "command", "target": "no-such-program-here"])
    same("GET", "/api/board")
    for a in ["cmp-url", "cmp-manual", "cmp-env", "cmp-cmd", "cmp-none"] { same("DELETE", "/api/apis/\(a)") }

    // ---- example, archive, restore, delete
    let ex = same("POST", "/api/example") as? J ?? [:]
    let exId = ex["id"] as? String ?? "", exCode = ex["code"] as? String ?? ""
    same("GET", "/api/runs/\(exId)")
    same("GET", "/api/runs/\(exCode)/handoff", text: true)
    same("POST", "/api/runs/\(exId)/archive")
    same("DELETE", "/api/runs/\(exId)")
    same("DELETE", "/api/runs/\(exId)")
    same("PATCH", "/api/tasks/\(rc)-local", ["status": "cancelled"])
    same("PATCH", "/api/tasks/\(rc)-radar", ["status": "cancelled"])
    same("POST", "/api/runs/\(rc)/archive")
    same("GET", "/api/runs/\(rc)")
    same("POST", "/api/archive/\(rc.lowercased())/restore")
    same("POST", "/api/archive/\(rc)/restore")
    same("GET", "/api/runs/\(rc)")
    same("DELETE", "/api/runs/JOBS")
    same("DELETE", "/api/runs/\(rc)")
    same("GET", "/api/board")
    same("GET", "/api/board", kind: nil)

    // ---- random steps on a run of its own: whatever order things happen in, both must say the same
    let steps = args.count > 2 ? Int(args[2]) ?? 400 : 400
    for seed in 0..<4 {
        var rnd = Dice(seed)
        let run = same("POST", "/api/runs", ["name": "Random walk \(seed)", "maxParallel": rnd.int(1, 4)]) as? J ?? [:]
        let id = run["id"] as? String ?? "", code = run["code"] as? String ?? ""
        let keys = (0..<8).map { "k\($0)" }
        var tasks: [J] = []
        for (i, k) in keys.enumerated() {
            var t = task(k, "Task \(k)", needs: [rnd.pick(["claude-code", "claude-code", "claude-api", "nope"])])
            t["deps"] = rnd.some(Array(keys[..<i]), min(i, rnd.int(0, 2)))
            t["priority"] = rnd.pick(["high", "normal", "low"])
            if rnd.chance() < 0.6 { t["estimateMin"] = rnd.pick([1, 5, 12.5]) }
            if i > 0, rnd.chance() < 0.2 { t["reviews"] = rnd.pick(Array(keys[..<i])) }
            tasks.append(t)
        }
        same("POST", "/api/runs/\(id)/tasks", ["tasks": tasks])
        for _ in 0..<(steps / 4) {
            let t = "/api/tasks/\(code)-\(rnd.pick(keys))"
            let pick = rnd.chance()
            if pick < 0.2 {
                same("POST", t + "/claim", ["agent": rnd.pick(["ann", "bo", "cy", ""])])
            } else if pick < 0.75 {
                var p: J = [:]
                if rnd.chance() < 0.6 { p["status"] = rnd.pick(["queued", "running", "review", "done", "failed", "cancelled"]) }
                if rnd.chance() < 0.3 { p["progress"] = rnd.int(0, 100) }
                if rnd.chance() < 0.2 { p["etaMin"] = rnd.pick([0, 2, 30]) }
                if rnd.chance() < 0.3 { p["ask"] = rnd.pick(["", "Which one?"]) }
                if rnd.chance() < 0.3 { p["result"] = rnd.pick(["", "Did it"]) }
                if rnd.chance() < 0.2 { p["log"] = rnd.pick(["note", "You: yes"]) }
                if rnd.chance() < 0.1 { p["agent"] = rnd.pick(["ann", "bo"]) }
                if rnd.chance() < 0.1 { p["priority"] = rnd.pick(["high", "low"]) }
                same("PATCH", t, p)
            } else if pick < 0.8 {
                same("POST", t + "/usage", ["inputTokens": rnd.int(0, 5000), "outputTokens": rnd.int(0, 900), "model": rnd.pick(["", "claude-sonnet-5-6", "odd"])])
            } else if pick < 0.85 {
                let which = rnd.pick(["stop", "resume"])
                same("POST", "/api/runs/\(id)/" + which, rnd.chance() < 0.8 ? ["reason": "because"] : nil)
            } else if pick < 0.93 {
                same("GET", "/api/runs/\(id)")
            } else {
                same("GET", "/api/runs/\(id)/ready")
            }
        }
        same("GET", "/api/runs/\(id)/handoff", text: true)
        same("POST", "/api/runs/\(id)/archive")
        same("DELETE", "/api/runs/\(id)")
    }
    same("GET", "/api/board")

    print("\(done) requests, \(bad) answered differently")
    exit(bad == 0 ? 0 : 1)
}

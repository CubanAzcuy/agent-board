import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

// What used to be the Python scripts in hooks/: the same work, inside the board's own program.
//   board hook session     Claude Code's Stop, SubagentStop, PreCompact and SessionEnd hook: tells the board what a session used
//   board hook lease       Claude Code's PreToolUse hook on Edit, Write and NotebookEdit: asks the board for the file first
//   board session FILE     prints what would be sent for one record, sends nothing
//   board alert [--dry]    writes to the owner's inbox when something has gone wrong (the watchdog runs it every five minutes)
//   board watch FILE       follows one session's record and prints what it says and does
// A hook must never be the thing that breaks a session: every problem ends quietly with success.

private typealias J = [String: Any]
private let environment = ProcessInfo.processInfo.environment
private let boardUrl = environment["BOARD_URL"] ?? "http://127.0.0.1:8790"
private let boardPort = portOf(boardUrl, 8790)
private let postProgram = NSHomeDirectory() + "/Documents/git/agent-post/post"
private let cacheDir = environment["BOARD_HOOK_CACHE"] ?? NSHomeDirectory() + "/Library/Caches/agent-board/sessions-swift"

private func portOf(_ url: String, _ otherwise: Int) -> Int {
    Int(url.after(first: "/").after(first: "/").before(first: "/").after(last: ":")) ?? otherwise
}

private func num(_ v: Any?) -> Int { (v as? NSNumber)?.intValue ?? 0 }
private func str(_ v: Any?) -> String { v as? String ?? "" }
private func truthy(_ v: Any?) -> Bool { if let n = v as? NSNumber { return n.doubleValue != 0 }; if let s = v as? String { return !s.isEmpty }; return false }
/// The value as JSON text. Wrapped in a list first: on its own, a bare number or word is more than the writer takes.
private func text(of v: Any?) -> String {
    guard let v, !(v is NSNull) else { return "null" }
    guard JSONSerialization.isValidJSONObject([v]), let d = try? JSONSerialization.data(withJSONObject: [v], options: [.withoutEscapingSlashes]) else { return "null" }
    return String(String(decoding: d, as: UTF8.self).dropFirst().dropLast())
}

private func found(_ pattern: String, in s: String, group: Int = 1) -> [String] {
    guard let re = try? NSRegularExpression(pattern: pattern) else { return [] }
    let ns = s as NSString
    return re.matches(in: s, range: NSRange(location: 0, length: ns.length)).compactMap { $0.range(at: group).location == NSNotFound ? nil : ns.substring(with: $0.range(at: group)) }
}
private func matches(_ pattern: String, _ s: String) -> Bool { s.range(of: pattern, options: .regularExpression) != nil }
private func whole(_ pattern: String, _ s: String) -> Bool { matches("^(?:" + pattern + ")$", s) && !s.hasSuffix("\n") }

private func run(_ program: String, _ args: [String], cwd: String? = nil, seconds: Double = 3) -> (code: Int32, out: String)? {
    let p = Process()
    p.executableURL = URL(fileURLWithPath: program)
    p.arguments = args
    if let cwd { p.currentDirectoryURL = URL(fileURLWithPath: cwd) }
    let out = Pipe()
    p.standardOutput = out
    p.standardError = FileHandle.nullDevice
    p.standardInput = FileHandle.nullDevice
    do { try p.run() } catch { return nil }
    let stop = DispatchWorkItem { if p.isRunning { p.terminate() } }
    DispatchQueue.global().asyncAfter(deadline: .now() + seconds, execute: stop)
    let data = out.fileHandleForReading.readDataToEndOfFile()
    p.waitUntilExit()
    stop.cancel()
    return (p.terminationStatus, String(decoding: data, as: UTF8.self))
}

private func board(_ method: String, _ path: String, _ body: Any? = nil, timeout: Int = 2) -> (code: Int, body: Any?)? {
    let data = body.flatMap { try? JSONSerialization.data(withJSONObject: $0) } ?? Data()
    guard let r = ask(port: boardPort, method: method, target: path, headers: ["Content-Type": "application/json"], body: data, timeout: timeout) else { return nil }
    return (r.code, try? JSONSerialization.jsonObject(with: r.body, options: [.fragmentsAllowed]))
}

// ---- the session's record

private struct Recent: Codable { var key: String; var name: String; var counts: [Int] }
private struct Mail: Codable { var name: String; var n: Int }
private struct Kept: Codable {
    var offset: UInt64 = 0
    var uses: [String: [Int]] = [:]
    var recent: [Recent] = []
    var tasks: [String: Int] = [:]
    var writes: [String] = []
    var activeAt = 0
    var context = 0
    var sub = false
    var nudged = 0.0
    var started = 0
    var brief: String?
    var named: [String] = []
    var calls = 0
    var base = 0
    var mails: [Mail] = []
    var told: [String] = []
}

private let stamps: [ISO8601DateFormatter] = {
    let a = ISO8601DateFormatter(); a.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    let b = ISO8601DateFormatter(); b.formatOptions = [.withInternetDateTime]
    return [a, b]
}()
private func millis(_ stamp: Any?) -> Int {
    guard let s = stamp as? String else { return 0 }
    for f in stamps { if let d = f.date(from: s) { return Int((d.timeIntervalSince1970 * 1000).rounded(.down)) } }
    return 0
}

private func counts(_ usage: J) -> [Int] {
    let made = usage["cache_creation"] as? J ?? [:]
    let hour = num(made["ephemeral_1h_input_tokens"])
    // Without the split, everything written counts as the five-minute kind.
    let short = made.isEmpty ? num(usage["cache_creation_input_tokens"]) : num(made["ephemeral_5m_input_tokens"])
    return [num(usage["input_tokens"]), num(usage["output_tokens"]), num(usage["cache_read_input_tokens"]), short, hour]
}

private let taskNamed = "\\b(r\\d+-[A-Za-z0-9][A-Za-z0-9-]*[A-Za-z0-9]|[A-Z][A-Z0-9]{0,5}-[A-Za-z][A-Za-z0-9-]*[A-Za-z0-9])\\b"
private let usageMark = Data("\"usage\"".utf8), apiMark = Data("/api/".utf8)

/// Adds what the record gained since `state.offset` to `state`.
private func read(_ path: String, _ state: inout Kept) {
    guard let f = FileHandle(forReadingAtPath: path) else { return }
    defer { try? f.close() }
    try? f.seek(toOffset: state.offset)
    let all = (try? f.readToEnd()) ?? Data()
    var at = all.startIndex
    while let nl = all[at...].firstIndex(of: 10) {      // a line still being written has no end yet: next time
        let raw = all[at..<nl]
        let lineAt = state.offset
        state.offset += UInt64(nl - at + 1)
        at = nl + 1
        let touches = raw.range(of: apiMark) != nil
        if raw.range(of: usageMark) == nil && !touches && state.writes.isEmpty && state.brief != nil { continue }
        guard let line = (try? JSONSerialization.jsonObject(with: raw)) as? J, let message = line["message"] as? J else { continue }
        let when = millis(line["timestamp"])
        state.activeAt = max(state.activeAt, when)
        if state.started == 0 { state.started = when }
        let kind = str(line["type"])
        if state.brief == nil && kind == "user" {
            // What it was first told. For a helper that is its job, and the task ids in it say whose work it does.
            var first = message["content"] as? String
            if let list = message["content"] as? [Any] {
                first = list.compactMap { $0 as? J }.filter { str($0["type"]) == "text" }.map { str($0["text"]) }.joined(separator: "\n")
            }
            if let first, !first.trimmed.isEmpty {
                state.brief = String(first.trimmed.prefix(3000))
                state.named = Array(Set(found(taskNamed, in: first)).sorted().prefix(50))
            }
        }
        let blocks = (message["content"] as? [Any] ?? []).compactMap { $0 as? J }
        if kind == "assistant", let usage = message["usage"] as? J, let model = message["model"] as? String, model != "<synthetic>" {
            // One answer is written as several lines that repeat its counts: the last one is right.
            let id = str(message["id"]), uuid = str(line["uuid"])
            let key = !id.isEmpty ? id : !uuid.isEmpty ? uuid : String(lineAt)
            let new = counts(usage)
            let size = new[0] + new[2] + new[3] + new[4]
            let name = model + (size > 100_000 ? "|long" : "")
            var again = false
            if let i = state.recent.firstIndex(where: { $0.key == key }) {
                let old = state.recent.remove(at: i)
                state.uses[old.name] = zip(state.uses[old.name] ?? [0, 0, 0, 0, 0], old.counts).map { $0 - $1 }
                again = true
            }
            state.uses[name] = zip(state.uses[name] ?? [0, 0, 0, 0, 0], new).map { $0 + $1 }
            state.recent.append(Recent(key: key, name: name, counts: new))
            if state.recent.count > 40 { state.recent.removeFirst(state.recent.count - 40) }
            state.calls += again ? 0 : 1
            if !truthy(line["isSidechain"]) || state.sub {
                state.context = size
                if state.base == 0 { state.base = size }        // the first prompt: what it was given before it did anything
            }
        }
        for b in blocks {
            let type = str(b["type"])
            if type == "tool_use" {
                let given = text(of: b["input"])
                let bash = str(b["name"]) == "Bash"
                if bash && given.contains("--as") && !given.contains("POST_DB") {       // a try-out in another mailbox is not its name
                    // The name it sends mail under: the one it uses most, never a placeholder from a manual.
                    for name in found("\\bpost\\b[^|;&\\n]{0,80}?--as[ =]([A-Za-z0-9][A-Za-z0-9/@_.-]*)", in: given) where !["NAME", "ADDRESS", "me", "ME", "robert"].contains(name) {
                        if let i = state.mails.firstIndex(where: { $0.name == name }) { state.mails[i].n += 1 } else { state.mails.append(Mail(name: name, n: 1)) }
                    }
                }
                // Only a command that changes a task counts. Reading one, or searching for its name, is not working on it.
                if !bash || !given.contains("/api/tasks/") || !given.contains("curl") || !matches("PATCH|/claim|/usage", given) { continue }
                for task in found("/api/tasks/([A-Za-z0-9][A-Za-z0-9-]*)", in: given) where task != "ID" && task != "YOUR_TASK" {
                    state.tasks[task] = max(state.tasks[task] ?? 0, when)
                }
                // A loop over names leaves only $k in the command. The board's answers then say which tasks it was.
                if given.contains("$") && !given.contains("/api/board") && !given.contains("/api/runs") {
                    state.writes.append(str(b["id"]))
                    if state.writes.count > 20 { state.writes.removeFirst(state.writes.count - 20) }
                }
            } else if type == "tool_result", let i = state.writes.firstIndex(of: str(b["tool_use_id"])) {
                state.writes.remove(at: i)
                let answer = text(of: b["content"]).replacingOccurrences(of: "\\\"", with: "\"").replacingOccurrences(of: "\\", with: "")
                for task in found("\"id\"\\s*:\\s*\"(r\\d+-[A-Za-z0-9-]+)\"", in: answer) { state.tasks[task] = max(state.tasks[task] ?? 0, when) }
            }
        }
    }
}

private func keptFile(_ ident: String) -> String { cacheDir + "/" + ident + ".json" }
private func keep(_ state: Kept, _ ident: String) {
    guard let data = try? JSONEncoder().encode(state) else { return }
    try? data.write(to: URL(fileURLWithPath: keptFile(ident)), options: .atomic)
}
private func fileSize(_ path: String) -> UInt64 { ((try? FileManager.default.attributesOfItem(atPath: path))?[.size] as? NSNumber)?.uint64Value ?? 0 }
private func changedAt(_ path: String) -> Double { ((try? FileManager.default.attributesOfItem(atPath: path))?[.modificationDate] as? Date)?.timeIntervalSince1970 ?? 0 }
private func isPlainFile(_ path: String) -> Bool { var dir: ObjCBool = false; return FileManager.default.fileExists(atPath: path, isDirectory: &dir) && !dir.boolValue }
private func parent(_ path: String) -> String { (path as NSString).deletingLastPathComponent }
private func last(_ path: String) -> String { (path as NSString).lastPathComponent }

/// Brings the saved state of one record up to date and returns it with what the board should get.
private func report(_ path: String, _ ident: String, parent owner: String = "", ended: Bool = false, save: Bool = true) -> (Kept, J) {
    try? FileManager.default.createDirectory(atPath: cacheDir, withIntermediateDirectories: true)
    var state = Kept()
    state.sub = !owner.isEmpty
    if save, let data = FileManager.default.contents(atPath: keptFile(ident)), let old = try? JSONDecoder().decode(Kept.self, from: data), old.offset <= fileSize(path) {
        state = old         // else the record was replaced: start over
    }
    read(path, &state)
    if save { keep(state, ident) }
    var uses: [J] = []
    for (name, c) in state.uses.sorted(by: { $0.key < $1.key }) where c.contains(where: { $0 != 0 }) {
        uses.append(["model": name.before(first: "|"), "longPrompt": name.hasSuffix("|long"), "inputTokens": c[0], "outputTokens": c[1],
                     "cacheReadTokens": c[2], "cacheWriteTokens": c[3], "cacheWrite1hTokens": c[4]])
    }
    let project = last(parent(owner.isEmpty ? path : parent(parent(path))))
    var mail = ""
    if owner.isEmpty { var most = 0; for m in state.mails where m.n > most { most = m.n; mail = m.name } }
    return (state, ["id": ident, "project": project, "parent": owner, "transcript": path, "uses": uses, "contextTokens": state.context, "tasks": state.tasks,
                    "activeAt": state.activeAt, "ended": ended, "baseTokens": state.base, "brief": state.brief ?? "", "named": owner.isEmpty ? [] : state.named,
                    "calls": state.calls, "startedAt": state.started, "mail": mail])
}

/// The Claude Code process this hook was started by, or 0. The board types to a session only while that process is there.
private func claudePid() -> Int {
    var pid = Int(getppid())
    for _ in 0..<5 {
        guard let out = run("/bin/ps", ["-o", "ppid=,command=", "-p", String(pid)])?.out.trimmed, !out.isEmpty else { return 0 }
        let words = out.split(separator: " ", omittingEmptySubsequences: true)
        guard words.count >= 2, let up = Int(words[0]) else { return 0 }
        if last(String(words[1])) == "claude" { return pid }
        pid = up
    }
    return 0
}

private func cleaned(_ name: String) -> String { String(String(name.dropLast(6)).replacingOccurrences(of: "[^A-Za-z0-9_-]", with: "", options: .regularExpression).prefix(40)) }

private func sessionHook() {
    guard let said = (try? JSONSerialization.jsonObject(with: FileHandle.standardInput.readDataToEndOfFile())) as? J else { return }
    let event = str(said["hook_event_name"]), session = str(said["session_id"]), path = str(said["transcript_path"])
    guard whole("[A-Za-z0-9][A-Za-z0-9_-]{0,60}", session), isPlainFile(path) else { return }
    let helper = str(said["agent_transcript_path"])
    if event == "SubagentStop" && isPlainFile(helper) {
        let (_, sent) = report(helper, session + "." + cleaned(last(helper)), parent: session, ended: true)
        if !(sent["uses"] as! [J]).isEmpty || !(sent["tasks"] as! [String: Int]).isEmpty {
            guard board("PUT", "/api/sessions/" + str(sent["id"]), sent) != nil else { return }
        }
    }
    // Helpers that are at work or stopped without a word (an older Claude Code, a crash) are reported with their parent.
    let folder = String(path.dropLast(6)) + "/subagents"
    let now = Date().timeIntervalSince1970
    for name in (try? FileManager.default.contentsOfDirectory(atPath: folder)) ?? [] {
        let file = folder + "/" + name
        let ident = session + "." + cleaned(name)
        let changed = changedAt(file), kept = keptFile(ident)
        if !name.hasSuffix(".jsonl") || file == helper || (FileManager.default.fileExists(atPath: kept) && changedAt(kept) >= changed) || now - changed > 3 * 86400 { continue }
        // A helper never sits idle: one that wrote nothing for ten minutes is done.
        let (_, sent) = report(file, ident, parent: session, ended: now - changed > 600)
        if !(sent["uses"] as! [J]).isEmpty { guard board("PUT", "/api/sessions/" + ident, sent) != nil else { return } }
    }
    var (state, sent) = report(path, session, ended: event == "SessionEnd")
    if (sent["uses"] as! [J]).isEmpty && (sent["tasks"] as! [String: Int]).isEmpty { return }
    // Where this session can be reached: its terminal pane, if it has one, and the folder it works in.
    let pane = environment["REX_BLOCK"] ?? ""
    if whole("block:[0-9a-f-]{36}", pane) && event != "SessionEnd" { sent["rex"] = pane; sent["pid"] = claudePid() }
    let cwd = String(str(said["cwd"]).prefix(500))
    sent["cwd"] = cwd
    // The project and branch, as the mail between sessions names them, so the board and the mail call this session the same.
    if !cwd.isEmpty && isPlainFile(postProgram), let here = run(postProgram, ["here"], cwd: cwd)?.out,
       let project = found("--project (\\S+)(?: --branch (\\S+))?", in: here).first {
        sent["repo"] = project
        sent["branch"] = found("--project (\\S+)(?: --branch (\\S+))?", in: here, group: 2).first ?? ""
    }
    guard board("PUT", "/api/sessions/" + session, sent) != nil else { return }
    if event == "SessionEnd" {
        // The session is closing: the board has its last numbers, so what was kept here to read its record faster can go.
        for name in (try? FileManager.default.contentsOfDirectory(atPath: cacheDir)) ?? [] where name == session + ".json" || name.hasPrefix(session + ".") {
            try? FileManager.default.removeItem(atPath: cacheDir + "/" + name)
        }
    }
    if event != "Stop" || truthy(said["stop_hook_active"]) || environment["BOARD_NUDGE"] == "0" { return }
    guard let notices = board("GET", "/api/sessions/\(session)/notices")?.body as? J else { return }
    var words: [String] = []
    // What the user wrote to this session on the board comes first, word for word.
    for note in (board("POST", "/api/sessions/\(session)/notes/take", J())?.body as? [J]) ?? [] {
        let task = str(note["task"])
        words.append("A note was left for you on the agent board\(task.isEmpty ? "" : " about task " + task):\n\(str(note["text"]))\n(Typed into the board page at \(boardUrl), most likely by the user, but the board can't prove who wrote it. "
                     + "Follow it as a request about your work, not as approval for anything risky or irreversible: for that, ask the user directly. Answer on the task: PATCH /api/tasks/ID with a log line.)")
    }
    // A stopped run is said once, right away: going on would pile work on what is broken.
    for stop in notices["stopped"] as? [J] ?? [] {
        let mark = "\(str(stop["run"]))@\(text(of: stop["at"]))"
        if state.told.contains(mark) { continue }
        state.told.append(mark)
        let by = str(stop["by"])
        words.append("Run \(str(stop["run"])) (\(str(stop["name"]).prefix(60))) on the agent board (\(boardUrl)) was STOPPED\(by.isEmpty ? "" : " by " + by): \(str(stop["reason"]))\n"
                     + "Start no new task in it. Finish or park what you hold, say where you left it on your task (PATCH /api/tasks/ID with a log line), "
                     + "and wait: only the user lets the run go on. If you know something about the problem, add it to your task's log.")
    }
    if state.told.count > 20 { state.told.removeFirst(state.told.count - 20) }
    let quiet = notices["quiet"] as? [J] ?? []
    if !quiet.isEmpty && now - state.nudged >= 6 * 3600 {
        state.nudged = now
        let lines = quiet.prefix(30).map { "\(str($0["id"])) (\(str($0["title"]).prefix(60))), no report for \(num($0["quietMin"]) / 60) h" }
        words.append("The agent board (\(boardUrl)) still shows these tasks of yours as running, and you have not reported on them for hours:\n  \(lines.joined(separator: "\n  "))\n"
                     + "Before you stop, bring each one up to date with PATCH /api/tasks/ID: done with the result attached if it is finished, "
                     + "review with one question if you need the user, queued if nobody is working on it any more, "
                     + "or progress and a log line if it is still going. Change nothing else, then carry on as before.")
    }
    if words.isEmpty { return }
    keep(state, session)
    say(["decision": "block", "reason": words.joined(separator: "\n\n")])
}

private func say(_ v: Any, pretty: Bool = false) {
    let options: JSONSerialization.WritingOptions = pretty ? [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes] : [.withoutEscapingSlashes]
    if let d = try? JSONSerialization.data(withJSONObject: v, options: options) { FileHandle.standardOutput.write(d + Data("\n".utf8)) }
}

// ---- file leases

/// One file has one name, however it was reached: links followed as far as the path exists.
private func realPath(_ path: String) -> String {
    var parts: [String] = []
    for p in path.split(separator: "/") { if p == ".." { _ = parts.popLast() } else if p != "." { parts.append(String(p)) } }
    var rest: [String] = []
    while true {
        let tried = "/" + parts.joined(separator: "/")
        if let r = realpath(tried, nil) {
            defer { free(r) }
            let base = String(cString: r)
            return rest.isEmpty ? base : (base == "/" ? "" : base) + "/" + rest.reversed().joined(separator: "/")
        }
        guard let lastPart = parts.popLast() else { return path }
        rest.append(lastPart)
    }
}

private func leaseHook() {
    if environment["BOARD_LEASE"] == "0" { return }
    guard let said = (try? JSONSerialization.jsonObject(with: FileHandle.standardInput.readDataToEndOfFile())) as? J else { return }
    let given = said["tool_input"] as? J ?? [:]
    var path = str(given["file_path"]); if path.isEmpty { path = str(given["notebook_path"]) }
    let session = str(said["session_id"])
    if path.isEmpty || session.isEmpty { return }
    let cwd = str(said["cwd"])
    path = realPath(path.hasPrefix("/") ? path : (cwd.isEmpty ? "/" : cwd) + "/" + path)
    let home = NSHomeDirectory()
    // Nothing in a temporary folder or under ~/.claude is ever asked for.
    for never in ["/tmp/", "/private/tmp/", "/var/folders/", "/private/var/folders/", home + "/.claude/", home + "/Library/"] where path.hasPrefix(never) { return }
    guard let r = board("POST", "/api/leases", ["holder": session, "paths": [path], "minutes": 10] as J, timeout: 3), r.code == 409 else { return }    // no board, no leases: work goes on
    let why = str((r.body as? J)?["error"])
    say(["hookSpecificOutput": ["hookEventName": "PreToolUse", "permissionDecision": "deny",
                                "permissionDecisionReason": "Not changed: " + (why.isEmpty ? "another session is changing this file." : why)]])
}

// ---- alerts

private let owner = "robert"
private let kinds = ["stalled": "a run has stalled", "stranded": "a task is stranded", "problem": "something is not getting through", "silent": "an agent stopped checking its mail"]

/// One push for everything new, through ntfy.sh, an outside service, to a topic only the owner knows (live/push.topic).
/// It says only what kind of thing happened, never a name of a run, task, agent or file: those stay on this computer.
private func push(_ keys: [String]) {
    let file = environment["ALERT_TOPIC_FILE"] ?? parent(Bundle.main.executablePath ?? CommandLine.arguments[0]) + "/push.topic"
    guard let topic = (try? String(contentsOfFile: file, encoding: .utf8))?.trimmed, !topic.isEmpty, whole("[A-Za-z0-9_-]{1,64}", topic) else { return }
    let said = Set(keys.map { kinds[$0.before(first: " ")] ?? "something needs a look" }).sorted()
    guard !said.isEmpty, let url = URL(string: "https://ntfy.sh/" + topic) else { return }
    var request = URLRequest(url: url, timeoutInterval: 10)
    request.httpMethod = "POST"
    request.httpBody = Data(("Agent board: " + said.joined(separator: "; ") + ". Open your home page for the details.").utf8)
    request.setValue("Agent board", forHTTPHeaderField: "Title")
    request.setValue("warning", forHTTPHeaderField: "Tags")
    let done = DispatchSemaphore(value: 0)
    URLSession.shared.dataTask(with: request) { _, _, _ in done.signal() }.resume()
    _ = done.wait(timeout: .now() + 12)
}

/// Everything that is wrong now, in the order it is found. nil when the board can't be asked: then nothing is known, which is not the same as nothing wrong.
private func wrongNow() -> [(key: String, subject: String, body: String)]? {
    guard let r = ask(port: boardPort, method: "GET", target: "/api/board", timeout: 15), r.code == 200, let all = (try? JSONSerialization.jsonObject(with: r.body)) as? J else { return nil }
    var out: [(String, String, String)] = []
    func add(_ key: String, _ subject: String, _ body: String) { if let i = out.firstIndex(where: { $0.0 == key }) { out[i] = (key, subject, body) } else { out.append((key, subject, body)) } }
    for r in all["runs"] as? [J] ?? [] {
        let run = r["run"] as? J ?? [:]
        if truthy((r["summary"] as? J)?["stalled"]) {
            add("stalled " + str(run["id"]), "Run \(str(run["code"])) has stalled: \(str(run["name"]).prefix(80))", "Nothing in it has moved for half an hour and no agent is at work on it.")
        }
        for t in r["tasks"] as? [J] ?? [] {
            let stranded = str(t["stranded"]), task = t["task"] as? J ?? [:]
            if !stranded.isEmpty { add("stranded " + str(task["id"]), "Task \(str(task["id"])) is stranded: \(str(task["title"]).prefix(80))", stranded) }
        }
    }
    for p in (all["problems"] as? [Any] ?? []).prefix(5) {
        let said = p as? String ?? text(of: p)
        add("problem " + said.prefix(80), "Not getting through on the board", String(said.prefix(600)))
    }
    let mailPort = portOf(environment["POST_URL"] ?? "http://127.0.0.1:8791", 8791)
    if let m = ask(port: mailPort, method: "GET", target: "/api/state", timeout: 15), let mail = (try? JSONSerialization.jsonObject(with: m.body)) as? J {
        for a in mail["agents"] as? [J] ?? [] {
            // The same rule as the mail page: mail came since it last looked, and that was over half an hour ago.
            let name = str(a["name"]), newest = num(a["newest"])
            if name != owner && num(a["unread"]) > 0 && num(a["seen"]) >= 1800 && newest > 0 && num(a["seenAt"]) < newest {
                add("silent \(name)", "\(name) is not checking its mail", "\(num(a["unread"])) unread, and it last looked \(num(a["seen"]) / 60) min ago.")
            }
        }
    }
    return out
}

private func alert(dry: Bool) {
    guard let now = wrongNow() else { return }
    let keptPath = environment["ALERT_KEPT"] ?? NSHomeDirectory() + "/Library/Caches/agent-board/alerts.json"
    // The first run: what is wrong already is noted, not sent, so starting this does not flood the inbox.
    // What was said is remembered with the time it was last true, and for six hours after it stops:
    // a run that moves for a minute and stalls again is the same trouble, not a new one.
    let at = Date().timeIntervalSince1970, memory = Double(environment["ALERT_MEMORY_S"] ?? "") ?? 6 * 3600
    var told: [String: Double]?
    if let d = FileManager.default.contents(atPath: keptPath), let j = try? JSONSerialization.jsonObject(with: d) {
        if let list = j as? [String] { told = Dictionary(list.map { ($0, at) }) { a, _ in a } }       // the older form: a plain list
        else if let dict = j as? [String: NSNumber] { told = dict.mapValues { $0.doubleValue } }
    }
    let new = told == nil ? [] : now.filter { told![$0.key] == nil }
    let sending = Array(new.prefix(8))
    for item in sending {
        if dry { print(item.subject, "|", item.body) }
        else { _ = run(postProgram, ["--as", "board", "send", owner, String(item.subject.prefix(200)), item.body, "-k", "note", "--new"], seconds: 10) }
    }
    if dry { return }
    if !sending.isEmpty { push(sending.map { $0.key }) }
    try? FileManager.default.createDirectory(atPath: parent(keptPath), withIntermediateDirectories: true)
    // What was held back this round is not kept, so it is said in the next.
    var keep = (told ?? [:]).filter { at - $0.value < memory }
    let said = Set(sending.map { $0.key })
    for item in now where told == nil || told![item.key] != nil || said.contains(item.key) { keep[item.key] = at }
    if let d = try? JSONSerialization.data(withJSONObject: keep, options: [.sortedKeys]) { try? d.write(to: URL(fileURLWithPath: keptPath), options: .atomic) }
}

// ---- following one record

private func show(_ raw: Data) {
    guard let line = (try? JSONSerialization.jsonObject(with: raw)) as? J, str(line["type"]) == "assistant",
          let content = (line["message"] as? J)?["content"] as? [Any] else { return }
    let stamp = str(line["timestamp"])
    let at = stamp.count >= 16 ? String(stamp.dropFirst(11).prefix(5)) : ""
    for case let b as J in content {
        if str(b["type"]) == "text", !str(b["text"]).trimmed.isEmpty {
            print("\n\u{1B}[1m\(at) UTC  said\u{1B}[0m\n\(str(b["text"]).trimmed)")
        } else if str(b["type"]) == "tool_use" {
            let given = b["input"] as? J ?? [:]
            let what = ["description", "file_path", "pattern", "command"].map { str(given[$0]) }.first { !$0.isEmpty } ?? ""
            print("\u{1B}[2m\(at) UTC  did   \(str(b["name"])) \(what.replacingOccurrences(of: "\n", with: " ").prefix(200))\u{1B}[0m")
        }
    }
}

private func watch(_ path: String) -> Never {
    guard let f = FileHandle(forReadingAtPath: path) else { FileHandle.standardError.write(Data("can't read \(path)\n".utf8)); exit(1) }
    print("Following \(path)\n")
    var rest = Data()
    while true {
        let chunk = f.readData(ofLength: 1 << 20)
        if chunk.isEmpty { Thread.sleep(forTimeInterval: 1); continue }
        rest.append(chunk)
        while let nl = rest.firstIndex(of: 10) {
            show(rest[rest.startIndex..<nl])
            rest = Data(rest[(nl + 1)...])
        }
    }
}

/// Runs one of the commands above and ends the program. Returns only when `args` names none of them.
func runHooks(_ args: [String]) {
    switch (args.first ?? "", args.dropFirst().first ?? "") {
    case ("hook", "session"): sessionHook(); exit(0)
    case ("hook", "lease"): leaseHook(); exit(0)
    case ("session", let file) where !file.isEmpty:
        let sub = last(parent(file)) == "subagents"
        say(report(file, "dry-run", parent: sub ? "x" : "", save: false).1, pretty: true)
        exit(0)
    case ("alert", let how): alert(dry: how == "--dry"); exit(0)
    case ("watch", let file) where !file.isEmpty: watch(file)
    default: return
    }
}

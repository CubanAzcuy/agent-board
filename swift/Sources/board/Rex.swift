import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// The terminal the sessions run in. Everything here acts on a pane only after `claudeIn` has seen that Claude Code is still
/// what runs there: typed into a bare shell, words would be commands.
enum Rex {
    private static let program: String? = {
        var places: [String] = []
        if let named = ProcessInfo.processInfo.environment["BOARD_REX"], !named.isBlank { places.append(named) }
        places += (ProcessInfo.processInfo.environment["PATH"] ?? "").split(separator: ":").map { "\($0)/rex" }
        places.append(NSHomeDirectory() + "/Library/Application Support/com.superlogical.rex/RexServer/Versions/Current/Rex Server.app/Contents/MacOS/rex")
        return places.first { FileManager.default.isExecutableFile(atPath: $0) }
    }()

    private static func run(_ args: String...) throws -> (Int32, String) {
        guard let rex = program else { throw Problem(409, "Rex is not installed on the board's computer") }
        guard let out = runProgram(rex, ["--timeout", "5s"] + args) else { throw Problem(504, "Rex did not answer") }
        return out
    }

    /// True while process `pid` is Claude Code.
    static func claudeIn(_ pid: Int64) -> Bool {
        if pid <= 1 { return false }
        guard let out = runProgram("/bin/ps", ["-o", "command=", "-p", String(pid)], seconds: 3) else { return false }
        return out.1.trimmed.before(first: " ").after(last: "/") == "claude"
    }

    private static func pane(_ se: Session) throws -> String {
        if !se.rex.matches("block:[0-9a-f-]{36}") { throw Problem(409, "This session does not run in a Rex pane the board knows") }
        if !claudeIn(se.pid) { throw Problem(409, "Claude Code is no longer running in that pane, so nothing was typed there") }
        return se.rex
    }

    /// Presses Escape in the session's pane, which interrupts what Claude Code is doing, then types `text`.
    static func interrupt(_ se: Session, _ text: String) throws {
        let block = try pane(se)
        if try run("send-key", "-b", block, "escape").0 != 0 { throw Problem(502, "Rex could not press Escape in the pane") }
        Thread.sleep(forTimeInterval: 0.4)
        try say(se, text)
    }

    /// Types `text` into the session's prompt and presses Enter. One line, nothing but text: no key can ride along.
    static func say(_ se: Session, _ text: String) throws {
        let line = String(String.UnicodeScalarView(text.unicodeScalars.map { $0.value < 32 || ($0.value >= 127 && $0.value < 160) ? " " : $0 })).trimmed
        let block = try pane(se)
        let (code, out) = try run("send", "-b", block, "--", line)
        if code != 0 { throw Problem(502, "Rex could not type into the pane: \(out.split(separator: "\n").first.map(String.init) ?? "")") }
        _ = try run("send-key", "-b", block, "enter")
    }

    static func screen(_ se: Session) throws -> String {
        let (code, out) = try run("capture", "-b", try pane(se), "--trim")
        if code != 0 { throw Problem(502, "Rex could not read the pane") }
        return out.components(separatedBy: "\n").suffix(120).joined(separator: "\n")
    }

    static func show(_ se: Session) throws { if try run("focus", try pane(se)).0 != 0 { throw Problem(502, "Rex could not show the pane") } }

    /// Opens a tab that follows one record: this same program, as `board watch FILE`.
    static func follow(_ name: String, _ record: String) throws {
        let me = Bundle.main.executablePath ?? CommandLine.arguments[0]
        if try run("window", "new", name, "--", me, "watch", record).0 != 0 { throw Problem(502, "Rex could not open a tab") }
    }
}

/// Works out which APIs can be used right now. URL results are kept for a few seconds.
final class ApiChecks {
    private var cache: [ApiDef: (Date, ApiStatus)] = [:]
    private let lock = NSLock()

    func all(_ defs: [ApiDef]) -> [ApiStatus] { defs.map(check) }

    func check(_ d: ApiDef) -> ApiStatus {
        lock.lock()
        if let (at, status) = cache[d], Date().timeIntervalSince(at) < 10 { lock.unlock(); return status }
        lock.unlock()
        let status = run(d)
        lock.lock(); cache[d] = (Date(), status); lock.unlock()
        return status
    }

    private func run(_ d: ApiDef) -> ApiStatus {
        switch d.kind {
        case .command:
            let found = (ProcessInfo.processInfo.environment["PATH"] ?? "").split(separator: ":").contains { FileManager.default.isExecutableFile(atPath: "\($0)/\(d.target)") }
            return ApiStatus(def: d, ok: found, detail: found ? "installed" : "'\(d.target)' is not installed")
        case .env:
            let set = !(ProcessInfo.processInfo.environment[d.target] ?? "").isBlank
            return ApiStatus(def: d, ok: set, detail: set ? "\(d.target) is set" : "\(d.target) is not set")
        case .manual:
            return ApiStatus(def: d, ok: d.available, detail: d.available ? "marked available" : "marked unavailable")
        case .url:
            guard let url = URL(string: d.target) else { return ApiStatus(def: d, ok: false, detail: "not answering") }
            var request = URLRequest(url: url); request.timeoutInterval = 3
            let done = DispatchSemaphore(value: 0)
            var result = ApiStatus(def: d, ok: false, detail: "not answering")
            URLSession.shared.dataTask(with: request) { data, response, _ in
                if let http = response as? HTTPURLResponse {
                    if !(200...299).contains(http.statusCode) { result = ApiStatus(def: d, ok: false, detail: "answered with error \(http.statusCode)") }
                    else if !d.contains.isEmpty && !String(decoding: data ?? Data(), as: UTF8.self).contains(d.contains) { result = ApiStatus(def: d, ok: false, detail: "running, but '\(d.contains)' was not found") }
                    else { result = ApiStatus(def: d, ok: true, detail: "answering") }
                }
                done.signal()
            }.resume()
            _ = done.wait(timeout: .now() + 4)
            return result
        }
    }
}

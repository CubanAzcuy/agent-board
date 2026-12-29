import Foundation

// board keepalive: the watchdog. What live/keepalive.sh did as a shell loop, inside the board's own program.
// Every 20 seconds it starts the board (8790), the mail page (8791) and the door (8792, 8793) again if one has stopped.
// It stops nothing, except a program it has just started itself that never answered, to put the older one in its place.
// Every five minutes it runs `board alert`.
// A part counts as stopped when it does not answer and nothing holds its port: a busy or hung program is left alone.
//
// For trying it out: KEEPALIVE_BOARD and KEEPALIVE_POST name the two folders, KEEPALIVE_LOG the log,
// KEEPALIVE_PORTS "board,mail,door" the ports, KEEPALIVE_ROUND the seconds between rounds, KEEPALIVE_ALERT=0 turns the alerts off.

private let environment = ProcessInfo.processInfo.environment
private let home = NSHomeDirectory()
private let B = environment["KEEPALIVE_BOARD"] ?? home + "/Documents/git/agent-board"
private let P = environment["KEEPALIVE_POST"] ?? home + "/Documents/git/agent-post"
private let logFile = environment["KEEPALIVE_LOG"] ?? home + "/Library/Logs/agent-keepalive.log"
private let doorOut = environment["KEEPALIVE_DOOR_OUT"] ?? home + "/Library/Logs/agent-door.out"
private let ports = (environment["KEEPALIVE_PORTS"] ?? "").split(separator: ",").compactMap { Int($0) }
private let boardPort = ports.count == 3 ? ports[0] : 8790, mailPort = ports.count == 3 ? ports[1] : 8791, doorPort = ports.count == 3 ? ports[2] : 8792
private let fm = FileManager.default
/// Kept so that a program started here is collected when it ends, and can be stopped if it never answers.
private var started: [Process] = []

private func note(_ what: String) {
    let f = DateFormatter(); f.locale = Locale(identifier: "en_US_POSIX"); f.dateFormat = "yyyy-MM-dd HH:mm:ss"
    append(Data("\(f.string(from: Date())) \(what)\n".utf8), to: logFile)
}
private func append(_ data: Data, to path: String) {
    let fd = open(path, O_WRONLY | O_APPEND | O_CREAT, 0o644)
    if fd < 0 { return }
    data.withUnsafeBytes { _ = write(fd, $0.baseAddress, $0.count) }
    close(fd)
}
private func firstLine(_ path: String) -> String {
    guard let d = fm.contents(atPath: path) else { return "" }
    return String(decoding: d, as: UTF8.self).before(first: "\n").trimmed
}

/// Any answer at all within five seconds, tried once more after ten.
private func answers(_ host: String, _ port: Int, _ path: String) -> Bool {
    if ask(host: host, port: port, method: "GET", target: path, timeout: 5) != nil { return true }
    Thread.sleep(forTimeInterval: 10)
    return ask(host: host, port: port, method: "GET", target: path, timeout: 5) != nil
}
private func held(_ host: String, _ port: Int) -> Bool {
    guard let fd = connected(host, port, timeout: 5) else { return false }
    close(fd)
    return true
}

/// Starts a program that outlives this one: no terminal's hang-up reaches it, and what it prints is added to `out`.
@discardableResult
private func start(_ program: String, _ args: [String] = [], in folder: String, env more: [String: String] = [:], out: String?) -> Process? {
    let p = Process()
    p.executableURL = URL(fileURLWithPath: "/usr/bin/nohup")
    p.arguments = [program] + args
    p.currentDirectoryURL = URL(fileURLWithPath: folder)
    p.environment = environment.merging(more) { _, new in new }
    p.standardInput = FileHandle.nullDevice
    if let out, case let fd = open(out, O_WRONLY | O_APPEND | O_CREAT, 0o644), fd >= 0 {
        let h = FileHandle(fileDescriptor: fd, closeOnDealloc: true)
        p.standardOutput = h; p.standardError = h
    } else { p.standardOutput = FileHandle.nullDevice; p.standardError = FileHandle.nullDevice }
    do { try p.run() } catch { note("could not start \(program): \(error.localizedDescription)"); return nil }
    started.removeAll { !$0.isRunning }
    started.append(p)
    return p
}
private func stop(_ p: Process?) { if let p, p.isRunning { p.terminate(); p.waitUntilExit() } }

private func board() {
    if answers("127.0.0.1", boardPort, "/api") || held("127.0.0.1", boardPort) { return }
    let env = ["PORT": String(boardPort)], log = B + "/data/server.log"
    let swift = B + "/live/board-swift", kotlin = B + "/live/server/bin/server"
    // live/engine says which board runs: "swift", or anything else for the Kotlin one. Both read the same file.
    guard firstLine(B + "/live/engine") == "swift", fm.isExecutableFile(atPath: swift), fm.fileExists(atPath: B + "/live/res/guide.txt") else {
        note("board was down: starting it")
        start(kotlin, in: B, env: env, out: log)
        return
    }
    note("board was down: starting it (swift)")
    let p = start(swift, in: B, env: env.merging(["BOARD_RES": B + "/live/res"]) { a, _ in a }, out: log)
    Thread.sleep(forTimeInterval: 8)
    if answers("127.0.0.1", boardPort, "/api") { return }
    note("the swift board did not answer: starting the kotlin one instead")
    stop(p)
    start(kotlin, in: B, env: env, out: log)
}

private func mail() {
    if answers("127.0.0.1", mailPort, "/") || held("127.0.0.1", mailPort) { return }
    // `post serve` is the Swift program once agent-post/swift/build.sh has built it, and the Python one when not.
    note("post page was down: starting it")
    let args = ["serve"] + (mailPort == 8791 ? [] : ["--port", String(mailPort)])
    let p = start(P + "/post", args, in: P, out: nil)
    Thread.sleep(forTimeInterval: 3)
    if answers("127.0.0.1", mailPort, "/") { return }
    note("the post page did not answer: starting the python one instead")
    stop(p)
    start(P + "/post", args, in: P, env: ["POST_ENGINE": "python"], out: nil)
}

private var saidDoor = Date.distantPast
private func door() {
    // The door is started only when live/door.address names the address it listens on.
    // That address may not exist yet (off the VPN): it is tried again every round, and said once an hour.
    let a = firstLine(B + "/live/door.address").filter { $0.isHexDigit || $0 == "." || $0 == ":" }
    if a.isEmpty || held(a, doorPort) { return }
    if Date().timeIntervalSince(saidDoor) >= 3600 { note("door was down: starting it on \(a)"); saidDoor = Date() }
    let place = [a] + (doorPort == 8792 ? [] : [String(doorPort), String(doorPort + 1)])
    let swift = B + "/live/board-swift", python = ["live/remote.py"] + place
    // live/door-engine says which door runs: "swift", or anything else for live/remote.py. Both keep the same sign-in record.
    guard firstLine(B + "/live/door-engine") == "swift", fm.isExecutableFile(atPath: swift), runProgram(swift, ["door", "check"], seconds: 30)?.0 == 0 else {
        start("/usr/bin/python3", python, in: B, out: doorOut)
        return
    }
    let p = start(swift, ["door"] + place, in: B, out: doorOut)
    Thread.sleep(forTimeInterval: 3)
    if ask(host: a, port: doorPort, method: "GET", target: "/door", timeout: 5) != nil { return }
    if p?.isRunning != true { return }   // it ended by itself: the address is not there, and the python one would end the same way
    note("the swift door did not answer: starting the python one instead")
    stop(p)
    start("/usr/bin/python3", python, in: B, out: doorOut)
}

func keepalive() -> Never {
    signal(SIGHUP, SIG_IGN)
    var alerted = Date.distantPast
    let round = Double(environment["KEEPALIVE_ROUND"] ?? "") ?? 20
    while true {
        board(); mail(); door()
        if environment["KEEPALIVE_ALERT"] != "0", Date().timeIntervalSince(alerted) >= 300 {
            alerted = Date()
            let swift = B + "/live/board-swift"
            if fm.isExecutableFile(atPath: swift) { _ = runProgram(swift, ["alert"], seconds: 60) } else { _ = runProgram("/usr/bin/python3", [B + "/hooks/alert.py"], seconds: 60) }
        }
        Thread.sleep(forTimeInterval: round)
    }
}

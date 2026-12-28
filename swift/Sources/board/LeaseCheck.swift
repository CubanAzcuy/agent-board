import Foundation

// `board check-leases`: tries every order of events on the real lease code for a small case, and stops at the first one that
// breaks a promise. A random test tries some orders; this one tries all of them, so "no file is ever held by two" is not luck.
//
// The case: two agents, a folder with two files in it and one file outside, leases of 5 and 10 minutes, a clock that moves in
// steps of 5 minutes, sessions that close and open again. Two situations count as the same when the same leases have the same
// time left and the same sessions are closed, which makes the number of situations finite.

private enum Step: CustomStringConvertible {
    case ask(String, [String], Int), giveBack(String, [String]), close(String), open(String), wait
    var description: String {
        switch self {
        case .ask(let h, let p, let m): return "\(h) asks for \(p.joined(separator: " and ")) for \(m) min"
        case .giveBack(let h, let p): return "\(h) gives back \(p.isEmpty ? "everything" : p.joined(separator: " and "))"
        case .close(let h): return "\(h)'s session closes"
        case .open(let h): return "\(h)'s session opens again"
        case .wait: return "5 minutes pass"
        }
    }
}

private func overlaps(_ a: String, _ b: String) -> Bool { a == b || (a.hasSuffix("/") && b.hasPrefix(a)) || (b.hasSuffix("/") && a.hasPrefix(b)) }

func checkLeases() -> Bool {
    let agents = ["one", "two"]
    let asks = [["/p/a"], ["/p/b"], ["/p/"], ["/q"], ["/p/a", "/q"], ["/p/", "/q"]]
    var steps: [Step] = [.wait]
    for h in agents {
        for p in asks { steps.append(.ask(h, p, 5)); steps.append(.ask(h, p, 10)) }
        for p in [["/p/a"], ["/p/b"], ["/p/"], ["/q"], []] { steps.append(.giveBack(h, p)) }
        steps.append(.close(h)); steps.append(.open(h))
    }
    let folder = NSTemporaryDirectory() + "board-lease-check-\(ProcessInfo.processInfo.processIdentifier)"
    defer { try? FileManager.default.removeItem(atPath: folder) }

    /// The board after `path`, built from nothing, with the promises checked at every step. Returns what it looks like, or what broke.
    func play(_ path: [Step]) -> (key: String?, broke: String?) {
        var now: Int64 = 1_000_000_000_000
        try? FileManager.default.removeItem(atPath: folder)
        guard let store = try? Store(file: folder + "/board.json", clock: { now }) else { return (nil, "the board could not start") }
        var closed = Set<String>()
        for step in path {
            let before = store.leases()
            switch step {
            case .wait: now += 5 * 60_000
            case .close(let h): _ = try? store.putSession(h, Session(id: h, ended: true)); closed.insert(h)
            case .open(let h): _ = try? store.putSession(h, Session(id: h)); closed.remove(h)
            case .giveBack(let h, let p):
                _ = store.release(Release(holder: h, paths: p))
                if store.leases().contains(where: { $0.holder == h && (p.isEmpty || p.contains($0.path)) }) { return (nil, "what was given back is still held") }
                if store.leases().filter({ $0.holder != h }) != before.filter({ $0.holder != h }) { return (nil, "giving back changed somebody else's leases") }
            case .ask(let h, let p, let m):
                do {
                    _ = try store.lease(NewLease(holder: h, paths: p, minutes: m))
                    let after = store.leases()
                    if !closed.contains(h), let missing = p.first(where: { want in !after.contains { $0.holder == h && $0.path == want } }) { return (nil, "the board said yes, but \(h) does not hold \(missing)") }
                    if after.filter({ $0.holder != h }) != before.filter({ $0.holder != h }) { return (nil, "a yes to \(h) changed somebody else's leases") }
                } catch {
                    if store.leases() != before { return (nil, "the board said no, and something changed all the same") }
                    // A no must have a reason: somebody else holds something in the way.
                    if !before.contains(where: { l in l.holder != h && p.contains { overlaps(l.path, $0) } }) { return (nil, "the board said no though nothing was in the way") }
                }
            }
            let live = store.leases()
            for (i, a) in live.enumerated() {
                if a.until <= now { return (nil, "\(a.path) is still held after its time ran out") }
                if closed.contains(a.holder) { return (nil, "\(a.holder) is closed and still holds \(a.path)") }
                for b in live[(i + 1)...] {
                    if a.holder != b.holder && overlaps(a.path, b.path) { return (nil, "\(a.path) is held by \(a.holder) while \(b.path) is held by \(b.holder)") }
                    if a.holder == b.holder && a.path == b.path { return (nil, "\(a.holder) holds \(a.path) twice") }
                }
            }
        }
        let key = store.leases().map { "\($0.holder) \($0.path) \(($0.until - now) / 60_000)" }.sorted().joined(separator: ";") + "|" + closed.sorted().joined(separator: ",")
        return (key, nil)
    }

    var seen: Set<String> = ["|"]
    var edge: [[Step]] = [[]]
    var tried = 0, deepest = 0
    while !edge.isEmpty {
        var next: [[Step]] = []
        for path in edge {
            for step in steps {
                tried += 1
                let result = play(path + [step])
                if let broke = result.broke {
                    print("BROKEN: \(broke). The order of events that does it:")
                    for (i, s) in (path + [step]).enumerated() { print("  \(i + 1). \(s)") }
                    return false
                }
                if let key = result.key, seen.insert(key).inserted { next.append(path + [step]); deepest = max(deepest, path.count + 1) }
            }
        }
        edge = next
    }
    // Left alone, everything runs out.
    print("Leases hold: \(seen.count) different situations, every one reached, \(tried) steps tried from them, the longest way to a new one \(deepest) steps. In none of them is a file held by two, held after its time, or held by a closed session; a no never changes anything and always has a reason.")
    return true
}

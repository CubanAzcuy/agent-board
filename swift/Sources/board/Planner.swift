import Foundation

// What can start, how long is left, and in which order: the same sums as shared/.../Planner.kt and Pricing.kt.

private let MIN = 60_000.0

extension Sequence {
    /** Sorting that keeps the order of what compares the same, as the Kotlin lists do. */
    func stableSorted(by less: (Element, Element) -> Bool) -> [Element] {
        enumerated().sorted { a, b in less(a.element, b.element) || (!less(b.element, a.element) && a.offset < b.offset) }.map { $0.element }
    }
}

extension String {
    func matches(_ pattern: String) -> Bool { range(of: "^(?:" + pattern + ")$", options: .regularExpression) != nil }
    var isBlank: Bool { allSatisfy { $0.isWhitespace } }
    var trimmed: String { trimmingCharacters(in: .whitespacesAndNewlines) }
    func take(_ n: Int) -> String { String(prefix(n)) }
    func after(last: Character) -> String { lastIndex(of: last).map { String(self[index(after: $0)...]) } ?? self }
    func before(first: Character) -> String { firstIndex(of: first).map { String(self[..<$0]) } ?? self }
    func after(first: Character) -> String { firstIndex(of: first).map { String(self[index(after: $0)...]) } ?? self }
}

func readiness(_ t: Task, _ tasks: [String: Task], _ apis: [String: ApiStatus]) -> Readiness {
    if t.status != .queued { return Readiness(state: .started) }
    let dead = t.deps.filter { d in guard let s = tasks[d]?.status else { return true }; return s == .failed || s == .cancelled }
    if !dead.isEmpty { return Readiness(state: .blocked, reason: "Did not finish: " + dead.joined(separator: ", ")) }
    let missing = t.needs.filter { apis[$0]?.ok != true }
    if !missing.isEmpty {
        return Readiness(state: .blocked, reason: missing.map { id in apis[id].map { "\($0.def.name): \($0.detail)" } ?? "\(id) is not a registered API" }.joined(separator: "; "))
    }
    let waiting = t.deps.filter { tasks[$0]?.status != .done }
    if !waiting.isEmpty { return Readiness(state: .waiting, reason: "Waiting on " + waiting.joined(separator: ", ")) }
    return Readiness(state: .ready, reason: "Can run with " + t.needs.map { apis[$0]?.def.name ?? $0 }.joined(separator: ", "))
}

func timeLeft(_ t: Task, _ now: Int64) -> TimeLeft? {
    func result(_ min: Double, _ basis: String) -> TimeLeft { TimeLeft(minutes: max(0.0, min), basis: basis, overdue: min < 0) }
    if t.status == .queued { return t.estimateMin.map { result($0, "planned") } }
    guard t.status == .running, let started = t.startedAt else { return nil }
    let elapsed = Double(now - started) / MIN
    if let eta = t.etaMin, let etaAt = t.etaAt { return result(eta - Double(now - etaAt) / MIN, "from the agent") }
    if t.progress >= 5, let progressAt = t.progressAt { return result(Double(progressAt - started) / MIN * 100 / Double(t.progress) - elapsed, "from its pace") }
    if let estimate = t.estimateMin { return result(estimate - elapsed, "planned") }
    return nil
}

private func importance(_ list: [Task], _ ready: [String: Readiness]) -> [String: (Priority, String?)] {
    let open = list.filter { $0.status == .queued && ready[$0.key]!.state != .blocked }
    var known: [String: (Priority, String?)] = [:]
    func of(_ t: Task) -> (Priority, String?) {
        if let k = known[t.key] { return k }
        var top: (String, (Priority, String?))?
        for other in open where other.deps.contains(t.key) {
            let v = of(other)
            if top == nil || v.0 < top!.1.0 { top = (other.key, v) }
        }
        let mine: (Priority, String?) = (top != nil && top!.1.0 < t.priority) ? (top!.1.0, top!.1.1 ?? top!.0) : (t.priority, nil)
        known[t.key] = mine
        return mine
    }
    var out: [String: (Priority, String?)] = [:]
    for t in open { out[t.key] = of(t) }
    return out
}

func viewRun(_ run: Run, _ list: [Task], _ apis: [String: ApiStatus], _ now: Int64) -> RunView {
    var byKey: [String: Task] = [:]
    for t in list { byKey[t.key] = t }
    var ready: [String: Readiness] = [:]
    var left: [String: TimeLeft] = [:]
    for t in list {
        ready[t.key] = !run.stopped.isEmpty && t.status == .queued ? Readiness(state: .blocked, reason: "The run is stopped: \(run.stopped)") : readiness(t, byKey, apis)
        left[t.key] = timeLeft(t, now)
    }
    // Play the plan forward with maxParallel agents to see when each task starts and ends.
    var endsAt: [String: Double] = [:]
    var startsAt: [String: Double] = [:]
    for t in list where t.status == .done { endsAt[t.key] = 0 }
    let active = list.filter { $0.status == .running || $0.status == .review }
    for t in active { endsAt[t.key] = left[t.key]?.minutes ?? 0 }
    var slots = active.filter { $0.status == .running }.map { endsAt[$0.key]! }
    while slots.count < max(1, run.maxParallel) { slots.append(0) }
    let importance = importance(list, ready)
    var picks: [String] = []
    var pending = list.filter { $0.status == .queued && ready[$0.key]!.state != .blocked }
    while true {
        slots.sort()
        var best: (Int, Double, Priority)?
        for (i, t) in pending.enumerated() where t.deps.allSatisfy({ endsAt[$0] != nil }) {
            let at = max(slots[0], t.deps.map { endsAt[$0]! }.max() ?? 0)
            let p = importance[t.key]!.0
            if best == nil || at < best!.1 || (at == best!.1 && p < best!.2) { best = (i, at, p) }
        }
        guard let pick = best else { break }
        let next = pending.remove(at: pick.0)
        picks.append(next.key)
        let start = max(slots.removeFirst(), next.deps.map { endsAt[$0]! }.max() ?? 0)
        startsAt[next.key] = start
        endsAt[next.key] = start + (left[next.key]?.minutes ?? 0)
        slots.append(endsAt[next.key]!)
    }
    // What can start now comes first, whatever the estimates say about the rest.
    var order: [String: Int] = [:]
    for (i, key) in picks.stableSorted(by: { ready[$0]!.state == .ready && ready[$1]!.state != .ready }).enumerated() { order[key] = i + 1 }

    let open = list.filter { $0.status != .done && $0.status != .failed && $0.status != .cancelled }
    let counted = list.filter { $0.status != .cancelled }
    let estimates = counted.compactMap { $0.estimateMin }.filter { $0 > 0 }
    let typical = estimates.isEmpty ? 1.0 : estimates.reduce(0, +) / Double(estimates.count)
    func weight(_ t: Task) -> Double { if let e = t.estimateMin, e > 0 { return e }; return typical }
    let total = counted.reduce(0.0) { $0 + weight($1) }
    let pct = total == 0 ? 0 : Int((counted.reduce(0.0) { $0 + weight($1) * Double($1.progress) } / total).rounded(.toNearestOrAwayFromZero))
    let views = list.map { t -> TaskView in
        let quiet = Int(Double(now - t.updatedAt) / MIN)
        return TaskView(task: t, ready: ready[t.key]!, left: left[t.key], startsInMin: startsAt[t.key], quietMin: t.status == .running && quiet >= QUIET_AFTER_MIN ? quiet : nil,
                        order: order[t.key], liftedBy: importance[t.key]?.1)
    }
    return RunView(run: run, tasks: views, summary: Summary(
        progress: counted.contains { $0.status != .done } ? min(pct, 99) : pct,
        leftMin: open.compactMap { endsAt[$0.key] }.max() ?? 0,
        unknownTime: open.filter { endsAt[$0.key] != nil && left[$0.key] == nil }.count,
        stuck: open.filter { endsAt[$0.key] == nil }.count,
        costUsd: list.reduce(0.0) { $0 + ($1.costUsd ?? 0) },
        costIncomplete: list.contains { $0.costIncomplete || ($0.costUsd == nil && $0.startedAt != nil) },
        costReported: list.contains { $0.costUsd != nil },
        ready: ready.values.filter { $0.state == .ready }.count,
        running: list.filter { $0.status == .running }.count,
        open: open.count))
}

/** A problem with the dependency graph, or nil when it is fine. */
func graphProblem(_ tasks: [Task]) -> String? {
    let keys = Set(tasks.map { $0.key })
    for t in tasks { if let d = t.deps.first(where: { !keys.contains($0) }) { return "Task '\(t.key)' depends on '\(d)', which is not in this run" } }
    var done = Set<String>()
    while true {
        let next = tasks.filter { !done.contains($0.key) && $0.deps.allSatisfy(done.contains) }
        if next.isEmpty { break }
        for t in next { done.insert(t.key) }
    }
    let loop = tasks.map { $0.key }.filter { !done.contains($0) }
    return loop.isEmpty ? nil : "These tasks wait on each other in a loop: " + loop.joined(separator: ", ")
}

/** A short id made from a run's name: "MetalCompose ..." is MC, "Native look round 3" is NLR. Adds a number if it is taken. */
func runCode(_ name: String, _ taken: [String]) -> String {
    var words: [String] = []
    var rest = Substring(name)
    while let r = rest.range(of: "[A-Za-z][A-Za-z0-9]*", options: .regularExpression) { words.append(String(rest[r])); rest = rest[r.upperBound...] }
    let capitals = (words.first ?? "").filter { $0.isUppercase }
    let base: String
    if (2...4).contains(capitals.count) { base = capitals.uppercased() }
    else if words.count > 1 { base = words.prefix(3).map { $0.take(1) }.joined().uppercased() }
    else { base = (words.first?.take(3) ?? "RUN").uppercased() }
    let used = Set(taken.map { $0.uppercased() })
    if !used.contains(base) { return base }
    var n = 2
    while used.contains("\(base)\(n)") { n += 1 }
    return "\(base)\(n)"
}

extension RunView {
    var finished: Bool { !tasks.isEmpty && tasks.allSatisfy { $0.task.status == .done || $0.task.status == .cancelled } }
}

// USD per million tokens. Claude first-party API list prices, checked December 2026.
private struct Price { var input: Double; var output: Double; var cacheRead: Double; var cacheWrite: Double { input * 1.25 }; var cacheWrite1h: Double { input * 2 } }
private let prices: [String: Price] = [
    "claude-fable-5-2": Price(input: 8, output: 40, cacheRead: 0.20), "claude-fable-5-1": Price(input: 10, output: 50, cacheRead: 0.25),
    "claude-opus-5-6": Price(input: 4, output: 20, cacheRead: 0.20), "claude-opus-5-5": Price(input: 4, output: 20, cacheRead: 0.20),
    "claude-opus-5": Price(input: 5, output: 25, cacheRead: 0.50), "claude-sonnet-5-6": Price(input: 2, output: 10, cacheRead: 0.10),
    "claude-sonnet-5-5": Price(input: 2, output: 10, cacheRead: 0.10), "claude-sonnet-5": Price(input: 2, output: 10, cacheRead: 0.20),
    "claude-haiku-5-5": Price(input: 0.10, output: 0.50, cacheRead: 0.01), "claude-haiku-4-5": Price(input: 1, output: 5, cacheRead: 0.10),
    "gpt-oss:20b": Price(input: 0, output: 0, cacheRead: 0),
]
private let haikuLongPrompt = Price(input: 0.50, output: 2.50, cacheRead: 0.05)

/** Nil when the model's price isn't known. */
func costOf(_ u: Usage) -> Double? {
    if let c = u.costUsd { return c }
    let model = u.model.before(first: "[").replacingOccurrences(of: "-20\\d{6}$", with: "", options: .regularExpression)
    guard var p = prices[model] else { return nil }
    let prompt = u.inputTokens + u.cacheReadTokens + u.cacheWriteTokens + u.cacheWrite1hTokens
    if model == "claude-haiku-5-5" && (u.longPrompt || prompt > 100_000) { p = haikuLongPrompt }
    return (Double(u.inputTokens) * p.input + Double(u.outputTokens) * p.output + Double(u.cacheReadTokens) * p.cacheRead
        + Double(u.cacheWriteTokens) * p.cacheWrite + Double(u.cacheWrite1hTokens) * p.cacheWrite1h) / 1_000_000
}

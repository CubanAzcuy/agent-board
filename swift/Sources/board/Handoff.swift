import Foundation

// One run written up for the person who takes it over. Everything in it comes from the board, so it can be checked against it.

private let day: DateFormatter = { let f = DateFormatter(); f.dateFormat = "yyyy-MM-dd HH:mm"; f.locale = Locale(identifier: "en_US_POSIX"); return f }()
private func at(_ ms: Int64?) -> String { guard let ms, ms > 0 else { return "-" }; return day.string(from: Date(timeIntervalSince1970: Double(ms) / 1000)) }
private func money(_ v: Double) -> String { "$" + String(format: "%.2f", v) }
private func count(_ n: Int64) -> String { n < 1_000_000 ? "\((n + 500) / 1_000)k" : String(format: "%.1fM", Double(n) / 1_000_000) }
private func firstLines(_ text: String, _ lines: Int, _ chars: Int = 600) -> String {
    let t = text.trimmed.components(separatedBy: "\n").filter { !$0.isBlank }.prefix(lines).joined(separator: "\n")
    return t.count > chars ? t.take(chars) + "…" : t
}
private func oneLine(_ s: String) -> String { s.replacingOccurrences(of: "\n", with: " ") }
private let allStatuses: [Status] = [.queued, .running, .review, .done, .failed, .cancelled]

func handoff(_ v: RunView, _ sessions: [SessionView], _ now: Int64) -> String {
    var out = ""
    func line(_ s: String = "") { out += s + "\n" }
    let run = v.run, tasks = v.tasks
    func of(_ s: Status) -> [TaskView] { tasks.filter { $0.task.status == s } }
    func name(_ t: Task) -> String { "\(run.code)-\(t.key)" }
    line("# Handoff: \(run.name) (\(run.code))"); line()
    line("Written by the agent board on \(at(now)) from run `\(run.id)`. Nothing here is from memory: each line is a task, a log line or a count on the board."); line()
    if !run.goal.isBlank { line("## What was wanted"); line(); line(run.goal.trimmed); line() }
    if !run.notDoing.isBlank { line("## Decided against"); line(); line(run.notDoing.trimmed); line() }
    if !run.docs.isEmpty {
        line("## Documents"); line()
        for d in run.docs { line("- \(d.label.isEmpty ? (d.path as NSString).lastPathComponent : d.label): `\(d.path)`") }
        line()
    }
    line("## Where it stands"); line()
    if !run.stopped.isEmpty { line("**Stopped** on \(at(run.stoppedAt))\(run.stoppedBy.isEmpty ? "" : " by \(run.stoppedBy)"): \(run.stopped) Nothing new starts until you let it go on."); line() }
    if v.summary.stalled { line("**Nobody is working on it**, though work is left that does not wait for you."); line() }
    line("\(v.summary.progress)% done. " + allStatuses.map { "\(of($0).count) \($0 == .review ? "waiting for you" : $0.rawValue)" }.filter { !$0.hasPrefix("0 ") }.joined(separator: ", ") + ".")
    var areaNames: [String] = []
    for t in tasks where !t.task.area.isBlank && !areaNames.contains(t.task.area) { areaNames.append(t.task.area) }
    if !areaNames.isEmpty {
        line(); line("| Part | Done | Open | Waiting for you |"); line("|---|---|---|---|")
        for a in areaNames {
            let l = tasks.filter { $0.task.area == a }
            line("| \(a) | \(l.filter { $0.task.status == .done }.count) | \(l.filter { $0.task.status == .queued || $0.task.status == .running }.count) | \(l.filter { $0.task.status == .review }.count) |")
        }
    }
    line()
    if !of(.review).isEmpty {
        line("## Waiting for your answer"); line()
        for t in of(.review) {
            line("- **\(name(t.task))** \(t.task.title)")
            line("  - Asks: \(oneLine(t.task.ask.trimmed))")
            if !t.task.options.isEmpty { line("  - Ready answers: \(t.task.options.joined(separator: " / "))") }
            for f in t.task.files.prefix(3) { line("  - Look at `\(f.path)\(f.line.map { ":\($0)" } ?? "")` \(f.note)") }
        }
        line()
    }
    if !of(.running).isEmpty {
        line("## Being worked on"); line()
        for t in of(.running) {
            let who = t.task.agent.isBlank ? "nobody named" : t.task.agent
            let life: String
            if !t.stranded.isEmpty { life = "**stranded**: \(t.stranded)" }
            else if t.session?.state == .ended { life = "its session has closed: nobody is working on it" }
            else if let q = t.quietMin, t.session?.state == .working { life = "its session is busy but has not reported for \(q / 60) h" }
            else if let q = t.quietMin { life = "quiet for \(q / 60) h \(q % 60) min" }
            else { life = "reporting" }
            line("- **\(name(t.task))** \(t.task.title) (\(t.task.progress)%, \(who), \(life))")
            if let last = t.task.log.last { line("  - Last said, \(at(last.at)): \(oneLine(firstLines(last.text, 2, 300)))") }
        }
        line()
    }
    if !of(.failed).isEmpty {
        line("## Failed"); line()
        for t in of(.failed) { line("- **\(name(t.task))** \(t.task.title): \(oneLine(firstLines(t.task.log.last?.text ?? (t.task.result.isBlank ? "no reason given" : t.task.result), 2, 300)))") }
        line()
    }
    if !of(.queued).isEmpty {
        line("## Not started"); line()
        for t in of(.queued).stableSorted(by: { ($0.order ?? Int.max) < ($1.order ?? Int.max) }) {
            let why = t.ready.state == .ready ? "can start, number \(t.order.map(String.init) ?? "null") in line" : (t.ready.reason.isBlank ? t.ready.state.rawValue : t.ready.reason)
            line("- **\(name(t.task))** \(t.task.title) (\(why))")
        }
        line()
    }
    let done = of(.done)
    if !done.isEmpty {
        line("## Done"); line()
        let bare = done.filter { $0.task.result.isBlank && $0.task.files.isEmpty && $0.task.links.isEmpty && $0.task.images.isEmpty }.count
        if bare > 0 { line("\(bare) of \(done.count) finished tasks have no work attached, so they can only be checked in the project itself. They are marked below."); line() }
        for t in done.stableSorted(by: { ($0.task.finishedAt ?? Int64.min) < ($1.task.finishedAt ?? Int64.min) }) {
            var parts: [String] = []
            if !t.task.files.isEmpty { parts.append("\(t.task.files.count) files") }
            if !t.task.links.isEmpty { parts.append("\(t.task.links.count) links") }
            if !t.task.images.isEmpty { parts.append("\(t.task.images.count) pictures") }
            let proof = parts.joined(separator: ", ")
            line("- **\(name(t.task))** \(t.task.title) (\(at(t.task.finishedAt))\(proof.isEmpty ? "" : ", \(proof)")\(t.task.result.isBlank && proof.isEmpty ? ", **nothing attached**" : ""))")
            if !t.task.result.isBlank { line("  - \(oneLine(firstLines(t.task.result, 2, 300)))") }
            if t.ownReview { line("  - **Reviewed by the session that did the work**, so it was not a second pair of eyes.") }
        }
        line()
    }
    var files: [String: [String]] = [:]
    for t in tasks { for f in t.task.files { if !(files[f.path] ?? []).contains(name(t.task)) { files[f.path, default: []].append(name(t.task)) } } }
    if !files.isEmpty {
        line("## Files the work points at"); line()
        for path in files.keys.sorted().prefix(200) { line("- `\(path)` (\(files[path]!.joined(separator: ", ")))") }
        if files.count > 200 { line("- and \(files.count - 200) more") }
        line()
    }
    line("## What it cost"); line()
    let s = v.summary
    line(s.costReported ? "Reported on tasks: \(money(s.costUsd))\(s.costIncomplete ? " or more, because some tasks reported nothing" : "")." : "No task reported a cost.")
    var seen: [String] = []
    for t in tasks { if let id = t.session?.id, !seen.contains(id) { seen.append(id) } }
    let mine = seen.compactMap { id in sessions.first { $0.id == id } }
    if !mine.isEmpty {
        line()
        line("Sessions that worked on it, measured from their own records at list price. A session may have done other work too, so this is an upper bound for the run:")
        line(); line("| Session | State | Tokens in | Tokens out | Context now | List price |"); line("|---|---|---|---|---|---|")
        for m in mine {
            line("| `\(m.id.take(8))` | \(m.state.rawValue) | \(count(m.inputTokens)) | \(count(m.outputTokens)) | \(count(m.contextTokens))\(m.contextTokens >= LARGE_CONTEXT ? " (large)" : "") | \(m.costUsd.map(money) ?? "unknown")\(m.costIncomplete ? " or more" : "") |")
        }
    }
    if let b = run.budgetUsd { line(); line("Budget: \(money(b)).") }
    line()
    line("## How to check this"); line()
    line("- The run itself: `GET /api/runs/\(run.code)` on the board, or the board page filtered to \(run.code).")
    line("- The rules a task follows, and what is always true of one: `docs/task-states.md` in the board's code, drawn by its tests.")
    line("- A session's record: `~/.claude/projects/PROJECT/SESSION.jsonl` on the computer it ran on.")
    return out
}

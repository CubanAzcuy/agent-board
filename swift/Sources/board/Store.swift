import Foundation

// All state, kept in memory and saved to one JSON file after each change: the same rules as server/.../Store.kt.

func mtime(_ path: String) -> Int64 {
    guard let d = (try? FileManager.default.attributesOfItem(atPath: path))?[.modificationDate] as? Date else { return 0 }
    return Int64(d.timeIntervalSince1970 * 1000)
}
private func isFile(_ path: String) -> Bool { var dir: ObjCBool = false; return FileManager.default.fileExists(atPath: path, isDirectory: &dir) && !dir.boolValue }
private func isDir(_ path: String) -> Bool { var dir: ObjCBool = false; return FileManager.default.fileExists(atPath: path, isDirectory: &dir) && dir.boolValue }
private func writeAtomically(_ data: Data, to path: String) throws {
    let tmp = path + ".tmp"
    try data.write(to: URL(fileURLWithPath: tmp))
    if rename(tmp, path) != 0 { throw Problem(500, "The board could not save its file") }
}

final class Store {
    private let file: String
    private let clock: () -> Int64
    private var state: State
    private let lock = NSRecursiveLock()
    private var changes: Int64 = 0
    private let born: Int64
    private var leaseList: [Lease] = []
    private var dataDir: String { (file as NSString).deletingLastPathComponent }

    init(file: String, clock: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }) throws {
        self.file = file.hasPrefix("/") ? file : FileManager.default.currentDirectoryPath + "/" + file
        self.clock = clock
        born = clock()
        // A damaged file stops startup here, so it is never overwritten with an empty board.
        var s = State()
        if FileManager.default.fileExists(atPath: self.file) { s = try JSONDecoder().decode(State.self, from: Data(contentsOf: URL(fileURLWithPath: self.file))) }
        if s.apis == nil { s.apis = defaultApis }
        // Boards saved before runs had codes get them here.
        var out: [Run] = []
        for r in s.runs {
            var run = r
            if run.code.isEmpty { run.code = runCode(run.name, (out + s.runs).map { $0.code }.filter { !$0.isEmpty }) }
            out.append(run)
        }
        s.runs = out
        state = s
    }

    func read() -> State { lock.lock(); defer { lock.unlock() }; return state }
    var apiDefs: [ApiDef] { read().apis ?? [] }

    private func change<T>(_ block: (inout State) throws -> T) throws -> T {
        lock.lock(); defer { lock.unlock() }
        var next = state
        let result = try block(&next)
        try FileManager.default.createDirectory(atPath: dataDir, withIntermediateDirectories: true)
        try writeAtomically(encode(next), to: file)
        state = next
        changes += 1
        return result
    }

    private func run(_ s: State, _ id: String) throws -> Run { guard let r = s.runs.first(where: { $0.id == id }) else { throw Problem(404, "No run '\(id)'") }; return r }
    private func task(_ s: State, _ id: String) throws -> Task { guard let t = s.tasks.first(where: { $0.id == id }) else { throw Problem(404, "No task '\(id)'") }; return t }
    private func replace(_ s: inout State, _ t: Task) -> Task { s.tasks = s.tasks.map { $0.id == t.id ? t : $0 }; return t }
    private func checkArea(_ a: String) throws -> String { let t = a.trimmed; if t.count > 24 { throw Problem(400, "An area is a short name like Android, at most 24 characters") }; return t }
    private func amount(_ v: Double?, _ name: String) throws { if let v, v < 0 || !v.isFinite { throw Problem(400, "\(name) can't be negative") } }
    private func same(_ a: String, _ b: String) -> Bool { a.lowercased() == b.lowercased() }

    /** Agents and people can say MC or MC-T19 instead of r1 and r1-t19. */
    func runId(_ id: String) -> String { let l = read().runs; return (l.first { $0.id == id } ?? l.first { same($0.code, id) })?.id ?? id }
    func taskId(_ id: String) -> String {
        let s = read()
        if s.tasks.contains(where: { $0.id == id }) { return id }
        for r in s.runs { if let t = s.tasks.first(where: { $0.runId == r.id && same("\(r.code)-\($0.key)", id) }) { return t.id } }
        return id
    }

    private func checkCode(_ code: String, _ others: [Run]) throws -> String {
        let c = code.trimmed.uppercased()
        if !c.matches("[A-Z][A-Z0-9]{0,5}") { throw Problem(400, "A code is 1 to 6 letters or numbers and starts with a letter") }
        if others.contains(where: { $0.code == c }) { throw Problem(409, "Code '\(c)' is already used by another run") }
        return c
    }

    func patchRun(_ id: String, _ p: RunPatch) throws -> Run {
        try change { s in
            var r = try run(s, id)
            if let n = p.name, n.isBlank { throw Problem(400, "A run needs a name") }
            if let n = p.name { r.name = n.trimmed }
            if let g = p.goal { r.goal = g.trimmed }
            if let c = p.code { r.code = try checkCode(c, s.runs.filter { $0.id != id }) }
            if let n = p.notDoing { r.notDoing = n.trimmed }
            if let docs = p.docs {
                if docs.count > 20 { throw Problem(400, "At most 20 documents on a run") }
                if let d = docs.first(where: { !$0.path.hasPrefix("/") && !$0.path.hasPrefix("~/") }) { throw Problem(400, "Use the full file path, not '\(d.path)'") }
                r.docs = docs.map { RunDoc(path: $0.path, label: $0.label.trimmed.take(80)) }
            }
            s.runs = s.runs.map { $0.id == id ? r : $0 }
            return r
        }
    }

    // ---- the board as it is shown

    private let transcripts = NSHomeDirectory() + "/.claude/projects/"

    /** Only a session's own record under Claude Code's folder is ever looked at, whatever a report claims. */
    private func record(_ se: Session) -> String? {
        se.transcript.hasPrefix(transcripts) && se.transcript.hasSuffix(".jsonl") && !se.transcript.contains("..") ? se.transcript : nil
    }

    private func viewSession(_ se: Session, _ now: Int64, _ open: Set<String>) -> SessionView {
        // The session's own record on this computer shows work between two reports.
        let file = record(se)
        // An orchestrator's own record stands still while its helpers work. Theirs lie in a folder beside it.
        var helpers: [Int64] = []
        if let file {
            let folder = String(file.dropLast(6)) + "/subagents"
            helpers = ((try? FileManager.default.contentsOfDirectory(atPath: folder)) ?? []).filter { $0.hasSuffix(".jsonl") }.map { mtime(folder + "/" + $0) }
        }
        let active = max(se.activeAt, file.map(mtime) ?? 0, helpers.max() ?? 0)
        let idle = max(0, Int((now - active) / 60_000))
        let costs = se.uses.map(costOf)
        let known = costs.compactMap { $0 }
        return SessionView(
            id: se.id, state: se.ended ? .ended : idle < QUIET_AFTER_MIN ? .working : .idle, idleMin: idle, contextTokens: se.contextTokens, baseTokens: se.baseTokens,
            inputTokens: se.uses.reduce(0) { $0 + $1.inputTokens + $1.cacheReadTokens + $1.cacheWriteTokens + $1.cacheWrite1hTokens }, outputTokens: se.uses.reduce(0) { $0 + $1.outputTokens },
            costUsd: known.isEmpty ? nil : known.reduce(0, +), costIncomplete: costs.contains { $0 == nil }, openTasks: se.tasks.keys.filter(open.contains).count,
            helpersWorking: helpers.filter { now - $0 < Int64(QUIET_AFTER_MIN) * 60_000 }.count, pane: !se.rex.isEmpty && se.parent.isEmpty && !se.ended, mail: se.mail, repo: se.repo, branch: se.branch)
    }

    /** A task belongs to the session that sent it to the board last. */
    private func owners(_ s: State) -> [String: String] {
        var best: [String: (Int64, String)] = [:]
        for se in s.sessions { for (task, at) in se.tasks { if best[task] == nil || at > best[task]!.0 { best[task] = (at, se.id) } } }
        return best.mapValues { $0.1 }
    }

    private func stranded(_ v: TaskView, _ s: State, _ views: [String: SessionView]) -> String {
        guard let quiet = v.quietMin, v.task.status == .running, quiet >= CHECK_AFTER_MIN else { return "" }
        if let main = v.session { return main.state == .ended ? "Its session closed while the task was still running" : "" }
        let helpers = s.sessions.filter { !$0.parent.isEmpty && $0.named.contains(v.task.id) }
        if helpers.isEmpty { return "No agent is known for it, and nothing was reported for \(quiet / 60) h \(quiet % 60) min" }
        if helpers.contains(where: { views[$0.id]?.state != .ended }) { return "" }
        let parents = helpers.compactMap { h in s.sessions.first { $0.id == h.parent } }
        return parents.contains { !$0.ended } ? "" : "Its helper stopped without finishing it, and the session that started the helper is gone too"
    }

    private func problems(_ s: State, _ now: Int64) -> [String] {
        var out: [String] = []
        let late = s.notes.filter { $0.deliveredAt == nil && now - $0.at > Int64(NOTE_LATE_MIN) * 60_000 }
        var ids: [String] = []
        for n in late where !ids.contains(n.session) { ids.append(n.session) }
        for id in ids {
            let notes = late.filter { $0.session == id }
            let se = s.sessions.first { $0.id == id }
            let idle = se.map { Int((now - max($0.activeAt, record($0).map(mtime) ?? 0)) / 60_000) }
            let them = notes.count == 1 ? "it" : "them"
            let why: String
            if se == nil || se!.ended { why = "that session has closed, so it will never read \(them)" }
            else if let idle, idle >= QUIET_AFTER_MIN { why = "it has been idle for \(idle / 60) h \(idle % 60) min and only reads notes when it works" }
            else { why = "it is working but has not picked \(them) up: its hook may be off (restart that session)" }
            out.append("\(notes.count) note\(notes.count == 1 ? "" : "s") to session \(id.take(8)) not delivered for \((now - notes.map { $0.at }.min()!) / 60_000) min: \(why)")
        }
        // A session whose record keeps growing long after its last report is working with no hook: the board is blind to it.
        let open = Set(s.tasks.filter { $0.status == .running || $0.status == .review }.map { $0.id })
        let blind = s.sessions.filter { se in
            !se.ended && se.parent.isEmpty && se.reportedAt > 0 && se.tasks.keys.contains(where: open.contains) && (record(se).map(mtime) ?? 0) - se.reportedAt > 2 * 3_600_000
        }
        if !blind.isEmpty {
            out.append("\(blind.count) session\(blind.count == 1 ? " is" : "s are") working without reporting for over 2 hours (\(blind.map { $0.id.take(8) }.joined(separator: ", "))): the hook is not running there, so cost, context and notes are out of date")
        }
        return out
    }

    /** Times on the board are shown to the minute, so a new minute is a change too. */
    private func version(_ now: Int64, _ apis: [ApiStatus]) -> String {
        var h: Int32 = 1
        for a in apis { h = h &* 31 &+ (a.ok ? 1231 : 1237) }
        lock.lock(); defer { lock.unlock() }
        return "\(born).\(changes).\(now / 60_000).\(h)"
    }

    func board(_ apis: [ApiStatus]) -> Board {
        let s = read()
        let now = clock()
        var byId: [String: ApiStatus] = [:]
        for a in apis { byId[a.def.id] = a }
        let open = Set(s.tasks.filter { $0.status == .queued || $0.status == .running || $0.status == .review }.map { $0.id })
        var views: [String: SessionView] = [:]
        var sessions: [String: Session] = [:]
        for se in s.sessions { views[se.id] = viewSession(se, now, open); sessions[se.id] = se }
        let owner = owners(s)
        let runs = s.runs.stableSorted { $0.createdAt > $1.createdAt }.map { r -> RunView in
            var v = viewRun(r, s.tasks.filter { $0.runId == r.id }, byId, now)
            v.tasks = v.tasks.map { t in
                // When the helper that reported on a task has finished, the session that started it is the one that has the task now.
                var mine = owner[t.task.id]
                if let id = mine, let se = sessions[id], se.ended, !se.parent.isEmpty, let parent = sessions[se.parent], !parent.ended { mine = se.parent }
                let checked = t.task.reviews.isEmpty ? nil : owner["\(r.id)-\(t.task.reviews)"]
                var seen = t
                if let mine { seen.session = views[mine]; seen.ownReview = mine == checked }
                seen.stranded = stranded(seen, s, views)
                return seen
            }
            // Stalled: it was begun, work is left that waits for no person, and no task or session shows any life.
            let left = v.tasks.filter { $0.task.status == .running || ($0.task.status == .queued && $0.ready.state == .ready) }
            let alive = v.tasks.contains { t in
                (t.task.status == .running && t.quietMin == nil) || (open.contains(t.task.id) && t.session.map { $0.state != .ended && $0.idleMin < STALLED_AFTER_MIN } == true)
            }
            let begun = v.tasks.contains { $0.task.startedAt != nil }
            v.summary.stranded = v.tasks.filter { !$0.stranded.isEmpty }.count
            v.summary.stalled = !r.example && r.stopped.isEmpty && begun && !left.isEmpty && !alive
            return v
        }
        return Board(now: now, runs: runs, apis: apis, version: version(now, apis), archived: s.archived, problems: problems(s, now))
    }

    /** The whole board, or nil when `since` is still what it looks like. */
    func boardSince(_ since: String?, _ apis: [ApiStatus]) -> Board? { since != nil && since == version(clock(), apis) ? nil : board(apis) }

    func quietTasks(_ sessionId: String, _ afterMin: Int) -> [QuietTask] {
        let s = read(), now = clock(), owner = owners(s)
        return s.tasks.filter { $0.status == .running && owner[$0.id] == sessionId && now - $0.updatedAt >= Int64(afterMin) * 60_000 }
            .map { QuietTask(id: $0.id, title: $0.title, quietMin: Int((now - $0.updatedAt) / 60_000)) }
    }

    func notices(_ sessionId: String, _ afterMin: Int) -> Notices {
        let s = read()
        let mine = Set(s.sessions.first { $0.id == sessionId }?.tasks.keys.map { $0 } ?? [])
        let runs = Set(s.tasks.filter { mine.contains($0.id) && ($0.status == .running || $0.status == .queued || $0.status == .review) }.map { $0.runId })
        return Notices(quiet: quietTasks(sessionId, afterMin),
                       stopped: s.runs.filter { runs.contains($0.id) && !$0.stopped.isEmpty }.map { StoppedRun(run: $0.code, name: $0.name, reason: $0.stopped, by: $0.stoppedBy, at: $0.stoppedAt ?? 0) })
    }

    // ---- runs

    private var archiveDir: String { dataDir + "/archive" }

    func archiveRun(_ id: String, _ handoff: String) throws -> ArchivedRun {
        try change { s in
            let r = try run(s, id)
            let tasks = s.tasks.filter { $0.runId == id }
            if tasks.isEmpty || tasks.contains(where: { $0.status != .done && $0.status != .cancelled }) { throw Problem(409, "Only a run whose tasks are all done or cancelled can be put away") }
            try FileManager.default.createDirectory(atPath: archiveDir, withIntermediateDirectories: true)
            let kept = archiveDir + "/\(id).json", tmp = kept + ".tmp"
            let whole = RunFile(run: r, tasks: tasks)
            try encode(whole).write(to: URL(fileURLWithPath: tmp))
            // Read it back before anything is removed: the board never lets go of what it could not keep.
            guard let back = try? JSONDecoder().decode(RunFile.self, from: Data(contentsOf: URL(fileURLWithPath: tmp))), back == whole else { throw Problem(500, "The run could not be written to its file, so it stays on the board") }
            if rename(tmp, kept) != 0 { throw Problem(500, "The run could not be written to its file, so it stays on the board") }
            try? handoff.write(toFile: archiveDir + "/\(id)-\(r.code)-handoff.md", atomically: true, encoding: .utf8)
            let entry = ArchivedRun(id: id, code: r.code, name: r.name, tasks: tasks.count, at: clock())
            s.runs.removeAll { $0.id == id }
            s.tasks.removeAll { $0.runId == id }
            s.archived = s.archived.filter { $0.id != id } + [entry]
            return entry
        }
    }

    func restoreRun(_ id: String) throws -> Run {
        try change { s in
            guard let entry = s.archived.first(where: { $0.id == id || same($0.code, id) }) else { throw Problem(404, "No run '\(id)' was put away") }
            let kept = archiveDir + "/\(entry.id).json"
            guard isFile(kept) else { throw Problem(500, "The file of \(entry.code) is missing: \(kept)") }
            let back = try JSONDecoder().decode(RunFile.self, from: Data(contentsOf: URL(fileURLWithPath: kept)))
            if s.runs.contains(where: { $0.id == back.run.id }) { throw Problem(409, "Run \(back.run.id) is on the board already") }
            if s.runs.contains(where: { $0.code == back.run.code }) { throw Problem(409, "Another run uses the code \(back.run.code) now. Give that one a different code first") }
            s.runs.append(back.run)
            s.tasks += back.tasks
            s.archived.removeAll { $0 == entry }
            rename(kept, kept + ".restored")
            return back.run
        }
    }

    func stopRun(_ id: String, _ stop: StopRun) throws -> Run {
        try change { s in
            var r = try run(s, id)
            if stop.reason.isBlank { throw Problem(400, "Say why in 'reason': what is wrong and what you saw") }
            if !r.stopped.isEmpty { throw Problem(409, "The run is already stopped: \(r.stopped)") }
            r.stopped = stop.reason.trimmed.take(1000); r.stoppedBy = stop.by.trimmed.take(80); r.stoppedAt = clock()
            s.runs = s.runs.map { $0.id == id ? r : $0 }
            return r
        }
    }

    /// Pulls the cord on everything: every run with work still open is stopped, with the same reason.
    /// With hard, every agent's terminal is also interrupted (Escape) and told to stop there. Work is interrupted, never undone.
    func stopAll(_ stop: StopAll) throws -> StoppedAll {
        if stop.reason.isBlank { throw Problem(400, "Say why in 'reason': what is wrong and what you saw") }
        let reason = everything + stop.reason.trimmed.take(1000)
        let by = stop.by.trimmed.take(80)
        let runs: [String] = try change { s in
            let open = Set(s.tasks.filter { $0.status == .running || $0.status == .queued || $0.status == .review }.map { $0.runId })
            let hit = Set(s.runs.filter { $0.stopped.isEmpty && !$0.example && open.contains($0.id) }.map { $0.id })
            let at = clock()
            s.runs = s.runs.map { r in var r = r; if hit.contains(r.id) { r.stopped = reason; r.stoppedBy = by; r.stoppedAt = at }; return r }
            return s.runs.filter { hit.contains($0.id) }.map { $0.code }.sorted()
        }
        if !stop.hard { return StoppedAll(runs: runs) }
        let line = "From the board: \(reason)\(by.isEmpty ? "" : " (stopped by \(by))"). Stop here: start nothing new, leave things as they are, and wait until the user says to go on."
        var done: [String] = [], missed: [String] = []
        for se in read().sessions.filter({ !$0.ended && $0.parent.isEmpty && !$0.rex.isEmpty }).sorted(by: { $0.id < $1.id }) {
            do { try Rex.interrupt(se, line); done.append(se.id) } catch { missed.append(se.id) }
        }
        return StoppedAll(runs: runs, interrupted: done, missed: missed)
    }

    /// Lets go on what stopAll stopped. A run somebody stopped by itself stays stopped.
    func resumeAll() throws -> StoppedAll {
        try change { s in
            let hit = Set(s.runs.filter { $0.stopped.hasPrefix(everything) }.map { $0.id })
            s.runs = s.runs.map { r in var r = r; if hit.contains(r.id) { r.stopped = ""; r.stoppedBy = ""; r.stoppedAt = nil }; return r }
            return StoppedAll(runs: s.runs.filter { hit.contains($0.id) }.map { $0.code }.sorted())
        }
    }

    func resumeRun(_ id: String) throws -> Run {
        try change { s in
            var r = try run(s, id)
            r.stopped = ""; r.stoppedBy = ""; r.stoppedAt = nil
            s.runs = s.runs.map { $0.id == id ? r : $0 }
            return r
        }
    }

    func addRun(_ r: NewRun, example: Bool = false) throws -> Run {
        try change { s in
            if r.name.isBlank { throw Problem(400, "A run needs a name") }
            if !(1...100).contains(r.maxParallel) { throw Problem(400, "maxParallel must be 1 to 100") }
            try amount(r.budgetUsd, "budgetUsd")
            let code = try r.code.map { try checkCode($0, s.runs) } ?? runCode(r.name, s.runs.map { $0.code })
            let new = Run(id: "r\(s.nextRun)", name: r.name.trimmed, goal: r.goal.trimmed, budgetUsd: r.budgetUsd, maxParallel: r.maxParallel, createdAt: clock(), example: example, code: code, notDoing: r.notDoing.trimmed)
            s.nextRun += 1
            s.runs.append(new)
            return new
        }
    }

    func deleteRun(_ id: String) throws {
        try change { s in
            _ = try run(s, id)
            for t in s.tasks where t.runId == id { try? FileManager.default.removeItem(atPath: imageDir(t.id)) }
            s.runs.removeAll { $0.id == id }
            s.tasks.removeAll { $0.runId == id }
        }
    }

    // ---- tasks

    func addTasks(_ runId: String, _ new: [NewTask]) throws -> [Task] {
        try change { s in
            _ = try run(s, runId)
            if new.isEmpty { throw Problem(400, "No tasks given") }
            let existing = s.tasks.filter { $0.runId == runId }
            let added = try new.map { n -> Task in
                if !n.key.matches("[A-Za-z0-9][A-Za-z0-9-]{0,40}") { throw Problem(400, "Bad key '\(n.key)': use letters, numbers and dashes") }
                if n.title.isBlank { throw Problem(400, "Task '\(n.key)' needs a title") }
                if n.needs.isEmpty { throw Problem(400, "Task '\(n.key)' needs at least one API in 'needs'") }
                try amount(n.estimateMin, "estimateMin")
                return Task(id: "\(runId)-\(n.key)", runId: runId, key: n.key, title: n.title.trimmed, info: n.info, agent: n.agent, model: n.model, needs: distinct(n.needs), deps: distinct(n.deps),
                            estimateMin: n.estimateMin, updatedAt: clock(), priority: n.priority, area: try checkArea(n.area), reviews: n.reviews.trimmed)
            }
            let all = existing + added
            if let r = added.first(where: { r in !r.reviews.isEmpty && (r.reviews == r.key || !all.contains { $0.key == r.reviews }) }) {
                throw Problem(400, "Task '\(r.key)' reviews '\(r.reviews)', which is not another task in this run")
            }
            var seen = Set<String>()
            for t in all { if !seen.insert(t.key).inserted { throw Problem(409, "Task key '\(t.key)' is used twice") } }
            if let p = graphProblem(all) { throw Problem(400, p) }
            s.tasks += added
            return added
        }
    }

    private func distinct(_ l: [String]) -> [String] { var seen = Set<String>(); return l.filter { seen.insert($0).inserted } }

    /** A small job goes into a run of its own that is always there, so it needs no planning: a title is enough. */
    func addJob(_ j: NewJob) throws -> Task {
        lock.lock(); defer { lock.unlock() }
        if j.title.isBlank || j.title.count > 200 { throw Problem(400, "A job needs a title of at most 200 characters") }
        let s = read()
        let r = try s.runs.first { $0.code == JOBS } ?? addRun(NewRun(name: "Small jobs", goal: "One-line jobs that need no plan. Any agent with nothing else to do may take one.", maxParallel: 5, code: JOBS))
        let taken = Set(read().tasks.filter { $0.runId == r.id }.map { $0.key })
        var n = taken.count + 1
        while taken.contains("j\(n)") { n += 1 }
        let apis = s.apis ?? []
        guard let api = apis.first(where: { $0.id == "claude-code" }) ?? apis.first else { throw Problem(409, "Register an API first") }
        return try addTasks(r.id, [NewTask(key: "j\(n)", title: j.title.trimmed, info: j.info.take(4000), needs: [api.id], priority: j.priority)])[0]
    }

    /** Checking and starting happen under one lock, so two agents can't take the same task. */
    func claim(_ id: String, _ c: Claim, _ apis: [ApiStatus]) throws -> Task {
        try patch(id, TaskPatch(status: .running, agent: c.agent.isBlank ? nil : c.agent, model: c.model.isBlank ? nil : c.model), apis, claiming: true)
    }

    func patch(_ id: String, _ p: TaskPatch, _ apis: [ApiStatus], claiming: Bool = false) throws -> Task {
        try change { s in
            let now = clock()
            let old = try task(s, id)
            if let pr = p.progress, !(0...100).contains(pr) { throw Problem(400, "progress must be 0 to 100") }
            try amount(p.etaMin, "etaMin"); try amount(p.estimateMin, "estimateMin")
            var t = old
            if let v = p.info { t.info = v }
            if let v = p.agent { t.agent = v }
            if let v = p.model { t.model = v }
            if let v = p.estimateMin { t.estimateMin = v }
            if let v = p.priority { t.priority = v }
            if let v = p.area { t.area = try checkArea(v) }
            if let v = p.title { let title = v.trimmed; if title.isEmpty { throw Problem(400, "A task needs a title") }; t.title = title }
            // Changing only where it belongs isn't a sign of life from the agent.
            if !p.onlyPlacing { t.updatedAt = now }
            if let v = p.ask { t.ask = v }
            if let v = p.result { t.result = v }
            if let v = p.links { t.links = v }
            if let v = p.files { t.files = v }
            if let v = p.options { t.options = v }
            if t.result.utf16.count > 200_000 { throw Problem(400, "result can be at most 200,000 characters") }
            if t.links.contains(where: { !$0.url.hasPrefix("https://") && !$0.url.hasPrefix("http://") }) { throw Problem(400, "Links must start with http:// or https://. Put file contents in 'result' instead") }
            if t.files.count > 50 || t.options.count > 6 { throw Problem(400, "At most 50 files and 6 options") }
            if let f = t.files.first(where: { !$0.path.hasPrefix("/") && !$0.path.hasPrefix("~/") }) { throw Problem(400, "Use the full file path, not '\(f.path)'") }
            if p.status == .review && t.ask.isBlank { throw Problem(400, "Say what you need from the person in 'ask', and put the work they should check in 'files', 'result', 'links' or images") }
            if claiming && old.status != .queued { throw Problem(409, "Task is already \(old.status.rawValue)") }
            if let status = p.status, status != old.status {
                switch status {
                case .running:
                    if let stopped = s.runs.first(where: { $0.id == old.runId })?.stopped, !stopped.isEmpty { throw Problem(409, "The run is stopped, so nothing starts: \(stopped). The user lets it go on") }
                    // A check by whoever did the work finds what they already saw. The board knows agents by the name they claim with.
                    if old.status == .queued, !old.reviews.isEmpty, let work = s.tasks.first(where: { $0.runId == old.runId && $0.key == old.reviews }) {
                        if t.agent.isBlank { throw Problem(400, "Claim a review with the reviewing agent's own name in \"agent\"") }
                        if same(t.agent, work.agent) { throw Problem(409, "'\(t.agent)' did the work in \(work.key), so somebody else has to review it: start a fresh agent with another name") }
                    }
                    if old.status == .queued {
                        var byKey: [String: Task] = [:], byId: [String: ApiStatus] = [:]
                        for x in s.tasks where x.runId == old.runId { byKey[x.key] = x }
                        for a in apis { byId[a.def.id] = a }
                        let r = readiness(old, byKey, byId)
                        if r.state != .ready { throw Problem(409, "Not buildable yet. \(r.reason)") }
                    } else if old.status != .review { throw Problem(409, "Set the task back to queued first") }
                    t.startedAt = old.startedAt ?? now; t.finishedAt = nil
                case .queued:
                    t.progress = 0; t.progressAt = nil; t.startedAt = nil; t.finishedAt = nil; t.etaMin = nil; t.etaAt = nil
                case .done:
                    // Done is a claim until the work is there to look at. A person may say so without it, and so may their yes to a review.
                    let shown = !t.result.isBlank || !t.files.isEmpty || !t.links.isEmpty || !t.images.isEmpty
                    if !shown && old.status != .review && p.log?.hasPrefix("You:") != true {
                        throw Problem(400, "Attach the work before done: send \"result\" (what changed and how it was tested), \"files\" or \"links\" in the same request, or upload a picture first")
                    }
                    t.progress = 100; t.finishedAt = now; t.startedAt = old.startedAt ?? now
                case .failed, .cancelled: t.finishedAt = now
                case .review: break
                }
                t.status = status
            }
            // A question belongs to review. Sent with any other status it would sit on the task where nobody is asked it.
            if t.status != .review { t.ask = ""; t.options = [] }
            if let pr = p.progress, t.status != .done { t.progress = pr; t.progressAt = now }
            if let eta = p.etaMin { t.etaMin = eta; t.etaAt = now }
            if let line = p.log, !line.isBlank { t.log = Array((t.log + [LogLine(at: now, text: line.take(2000))]).suffix(100)) }
            return replace(&s, t)
        }
    }

    func usage(_ id: String, _ u: Usage) throws -> Task {
        try change { s in
            var t = try task(s, id)
            if [u.inputTokens, u.outputTokens, u.cacheReadTokens, u.cacheWriteTokens, u.cacheWrite1hTokens].contains(where: { $0 < 0 }) { throw Problem(400, "Token counts can't be negative") }
            try amount(u.costUsd, "costUsd")
            var priced = u
            if priced.model.isBlank { priced.model = t.model }
            let cost = costOf(priced)
            t.inputTokens += u.inputTokens; t.outputTokens += u.outputTokens; t.cacheReadTokens += u.cacheReadTokens
            t.cacheWriteTokens += u.cacheWriteTokens; t.cacheWrite1hTokens += u.cacheWrite1hTokens
            if let cost { t.costUsd = (t.costUsd ?? 0) + cost }
            t.costIncomplete = t.costIncomplete || cost == nil
            t.updatedAt = clock()
            return replace(&s, t)
        }
    }

    func putApi(_ a: ApiDef) throws {
        try change { s in
            if !a.id.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,60}") { throw Problem(400, "Bad API id '\(a.id)'") }
            if a.kind != .manual && a.target.isBlank { throw Problem(400, "This kind of API needs a target") }
            s.apis = (s.apis ?? []).filter { $0.id != a.id } + [a]
        }
    }

    func deleteApi(_ id: String) throws {
        try change { s in
            if !(s.apis ?? []).contains(where: { $0.id == id }) { throw Problem(404, "No API '\(id)'") }
            s.apis = (s.apis ?? []).filter { $0.id != id }
        }
    }

    // ---- pictures and files

    private func imageDir(_ taskId: String) -> String { dataDir + "/images/" + taskId }

    func addImage(_ id: String, _ name: String, _ bytes: Data) throws -> Task {
        if !name.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,60}\\.(png|jpg|jpeg|webp)") { throw Problem(400, "Name images like home.png (png, jpg or webp)") }
        if bytes.isEmpty || bytes.count > 10_000_000 { throw Problem(400, "Images must be under 10 MB") }
        return try change { s in
            var t = try task(s, id)
            if !t.images.contains(name) && t.images.count >= 20 { throw Problem(400, "A task can have at most 20 images") }
            try FileManager.default.createDirectory(atPath: imageDir(id), withIntermediateDirectories: true)
            try bytes.write(to: URL(fileURLWithPath: imageDir(id) + "/" + name))
            t.images = t.images.filter { $0 != name } + [name]
            t.updatedAt = clock()
            return replace(&s, t)
        }
    }

    /** Only names recorded on the task are served, so a request can't reach any other file. */
    func image(_ id: String, _ name: String) throws -> String {
        if !(try task(read(), id)).images.contains(name) { throw Problem(404, "No image '\(name)'") }
        return imageDir(id) + "/" + name
    }

    /** Only files an agent listed on the task can be reached, by position. */
    func listedFile(_ id: String, _ index: Int?) throws -> (TaskFile, String) {
        let files = try task(read(), id).files
        guard let index, files.indices.contains(index) else { throw Problem(404, "No such file on this task") }
        let f = files[index]
        return (f, fullPath(f.path))
    }

    /** A run's documents can be reached the same way, by position. */
    func listedDoc(_ runId: String, _ index: Int?) throws -> (RunDoc, String) {
        let docs = try run(read(), runId).docs
        guard let index, docs.indices.contains(index) else { throw Problem(404, "No such document on this run") }
        return (docs[index], fullPath(docs[index].path))
    }

    private func fullPath(_ path: String) -> String { path.hasPrefix("~/") ? NSHomeDirectory() + String(path.dropFirst(1)) : path }

    func viewFile(_ id: String, _ index: Int?) throws -> FileView { textOf(try listedFile(id, index).1) }

    func textOf(_ path: String) -> FileView {
        if holdsSecrets(path) { return FileView(problem: "The board doesn't show keys, passwords or sign-in records") }
        if isDir(path) { return FileView(problem: "This is a folder") }
        if !isFile(path) { return FileView(problem: "This file doesn't exist") }
        if ((try? FileManager.default.attributesOfItem(atPath: path))?[.size] as? Int ?? 0) > 5_000_000 { return FileView(problem: "Too big to show here") }
        guard let data = FileManager.default.contents(atPath: path) else { return FileView(problem: "The board can't read this file") }
        if data.contains(0) { return FileView(problem: "Not a text file") }
        let lines = String(decoding: data, as: UTF8.self).components(separatedBy: "\n")
        let (diff, note) = gitChanges(path)
        return FileView(text: lines.prefix(8000).map { $0.take(4000) }.joined(separator: "\n"), more: lines.count > 8000, diff: diff, diffNote: note)
    }

    // ---- sessions

    func session(_ id: String) throws -> Session { guard let se = read().sessions.first(where: { $0.id == id }) else { throw Problem(404, "No session '\(id)'") }; return se }

    /** Replaces what is known about one session. Sessions nobody heard from in a month are forgotten. */
    func putSession(_ id: String, _ se: Session) throws -> Session {
        try change { s in
            if !id.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,80}") { throw Problem(400, "Bad session id '\(id)'") }
            if se.uses.count > 20 || se.tasks.count > 2000 { throw Problem(400, "At most 20 models and 2000 tasks in one session") }
            if se.uses.contains(where: { u in [u.inputTokens, u.outputTokens, u.cacheReadTokens, u.cacheWriteTokens, u.cacheWrite1hTokens].contains { $0 < 0 } }) || se.contextTokens < 0 { throw Problem(400, "Token counts can't be negative") }
            let known = Set(s.tasks.map { $0.id })
            var codes: [String: String] = [:]
            for r in s.runs { codes[r.code.uppercased()] = r.id }
            // Agents may have said MC-T19 for r1-t19.
            func real(_ task: String) -> String { known.contains(task) ? task : codes[task.before(first: "-").uppercased()].map { "\($0)-\(task.after(first: "-"))" } ?? task }
            if se.named.count > 50 { throw Problem(400, "At most 50 named tasks") }
            if !se.rex.isEmpty && !se.rex.matches("block:[0-9a-f-]{36}") { throw Problem(400, "rex is a block id") }
            var new = se
            new.id = id; new.reportedAt = clock(); new.cwd = se.cwd.take(500); new.mail = se.mail.take(120); new.repo = se.repo.take(80); new.branch = se.branch.take(120)
            new.brief = se.brief.take(4000); new.named = distinct(se.named.map(real)); new.activeAt = se.activeAt > 0 ? se.activeAt : clock()
            var tasks: [String: Int64] = [:]
            for (k, v) in se.tasks { let r = real(k); tasks[r] = max(tasks[r] ?? v, v) }
            new.tasks = tasks
            let keep = clock() - 30 * 24 * 3_600_000
            // A helper that stops with its task still running is the first thing to try to mend: its parent is told, once.
            let before = s.sessions.first { $0.id == id }
            let parent = s.sessions.first { $0.id == new.parent && !$0.ended }
            // Only for a helper that stopped just now: old ones would bury the session in news about the past.
            let left = new.ended && before?.ended != true && parent != nil && new.activeAt > clock() - 3_600_000 ? s.tasks.filter { new.named.contains($0.id) && $0.status == .running } : []
            let notes = left.enumerated().map { i, t in
                Note(id: s.nextNote + i, session: parent!.id, text: "From the board, not from the user: your helper \(id.after(last: ".")) has stopped, and task \(t.id) (\(t.title.take(80))) is still marked running. " +
                     "Take it over, start another helper for it, or set it to done, review or queued.", at: clock(), task: t.id)
            }
            s.sessions = s.sessions.filter { $0.id != id && $0.activeAt > keep } + [new]
            s.notes += notes
            s.nextNote += notes.count
            return new
        }
    }

    /** Every session that is still there, the busiest first, each followed by its helpers that are at work. */
    func allAgents() throws -> [AgentView] {
        // A session that was killed or crashed never says goodbye. Its process is gone, so it is closed here, and its helpers with it.
        let gone = Set(read().sessions.filter { $0.parent.isEmpty && !$0.ended && $0.pid > 0 && !Rex.claudeIn($0.pid) }.map { $0.id })
        if !gone.isEmpty {
            try change { st in
                st.sessions = st.sessions.map { se in var se = se; if gone.contains(se.id) || gone.contains(se.parent) { se.ended = true }; return se }
                st.notes.removeAll { gone.contains($0.session) && $0.deliveredAt == nil }
            }
        }
        let s = read(), now = clock()
        let open = Set(s.tasks.filter { $0.status == .running || $0.status == .review || $0.status == .queued }.map { $0.id })
        var held: [String: [String]] = [:]
        for l in leases() { held[l.holder, default: []].append(l.path) }
        func view(_ se: Session) -> AgentView {
            // Without a folder there is only the name of its record's folder, which is the path with dashes for slashes.
            var cwd = se.cwd
            while cwd.hasSuffix("/") { cwd.removeLast() }
            var folder = cwd.after(last: "/")
            if folder.isEmpty {
                var p = se.project
                if let r = p.range(of: "-git-", options: .backwards) { p = String(p[r.upperBound...]) }
                if let r = p.range(of: "-Users-", options: .backwards) { p = String(p[r.upperBound...]) }
                folder = String(p.suffix(40))
            }
            return AgentView(session: viewSession(se, now, open), helper: !se.parent.isEmpty, parent: se.parent, brief: se.brief, transcript: se.transcript, calls: se.calls, startedAt: se.startedAt, activeAt: se.activeAt,
                             notes: Array(s.notes.filter { $0.session == se.id }.suffix(5)), where: folder, tasks: Array(se.tasks.keys.filter(open.contains).sorted().prefix(12)), files: Array((held[se.id] ?? []).prefix(20)))
        }
        let mains = s.sessions.filter { $0.parent.isEmpty && !$0.ended }.map(view).filter { $0.session.idleMin < 48 * 60 }.stableSorted { $0.session.idleMin < $1.session.idleMin }
        var out: [AgentView] = []
        for m in mains {
            out.append(m)
            out += s.sessions.filter { $0.parent == m.session.id && !$0.ended }.map(view).filter { $0.session.state == .working }.stableSorted { $0.session.idleMin < $1.session.idleMin }.prefix(8)
        }
        return Array(out.prefix(80))
    }

    /** Who worked on a task: the session that reports on it, then the helpers whose job names it, the latest first. */
    func agents(_ taskId: String) throws -> [AgentView] {
        let s = read()
        _ = try task(s, taskId)
        let now = clock(), main = owners(s)[taskId]
        return s.sessions.filter { $0.id == main || (!$0.parent.isEmpty && ($0.named.contains(taskId) || $0.tasks[taskId] != nil)) }
            .stableSorted { a, b in (a.id == main) != (b.id == main) ? a.id == main : a.activeAt > b.activeAt }.prefix(30)
            .map { se in AgentView(session: viewSession(se, now, []), helper: !se.parent.isEmpty, parent: se.parent, brief: se.brief, transcript: se.transcript, calls: se.calls, startedAt: se.startedAt, activeAt: se.activeAt,
                                   notes: Array(s.notes.filter { $0.session == se.id }.suffix(10))) }
    }

    // ---- notes to a session

    func addNote(_ sessionId: String, _ n: NewNote) throws -> Note {
        try change { s in
            guard let se = s.sessions.first(where: { $0.id == sessionId }) else { throw Problem(404, "No session '\(sessionId)'") }
            if !se.parent.isEmpty { throw Problem(409, "A helper can't be written to. Write to the session that started it") }
            if se.ended { throw Problem(409, "This session has closed, so nobody would read it") }
            if n.text.isBlank || n.text.utf16.count > 4000 { throw Problem(400, "Write 1 to 4000 characters") }
            let note = Note(id: s.nextNote, session: sessionId, text: n.text.trimmed, at: clock(), task: n.task)
            // Delivered ones are kept for a while so the person sees they arrived.
            s.nextNote += 1
            s.notes = Array((s.notes.filter { ($0.deliveredAt ?? Int64.max) > clock() - 7 * 24 * 3_600_000 } + [note]).suffix(500))
            return note
        }
    }

    /** Types the person's words into the session's own terminal, now. Kept as a note so the page shows what was said and when. */
    func typeTo(_ sessionId: String, _ n: NewNote) throws -> Note {
        let se = try session(sessionId)
        if !se.parent.isEmpty { throw Problem(409, "A helper has no terminal. Write to the session that started it") }
        if n.text.isBlank || n.text.utf16.count > 4000 { throw Problem(400, "Write 1 to 4000 characters") }
        try Rex.say(se, n.text)
        return try change { s in
            let note = Note(id: s.nextNote, session: sessionId, text: n.text.trimmed, at: clock(), task: n.task, deliveredAt: clock(), typed: true)
            s.nextNote += 1
            s.notes = Array((s.notes + [note]).suffix(500))
            return note
        }
    }

    func screen(_ sessionId: String) throws -> String { try Rex.screen(try session(sessionId)) }

    /** Shows a session in the terminal app: its own pane, or for a helper a new tab that follows its record. */
    func openInRex(_ sessionId: String) throws {
        let se = try session(sessionId)
        if se.parent.isEmpty { return try Rex.show(se) }
        guard let file = record(se), isFile(file) else { throw Problem(404, "The record of this helper is not on this computer") }
        var short = sessionId.after(last: ".")
        if short.hasPrefix("agent-") { short.removeFirst(6) }
        try Rex.follow("helper " + short.take(8), file)
    }

    /** Hands a session what is waiting for it, once. */
    func takeNotes(_ sessionId: String) throws -> [Note] {
        if !read().notes.contains(where: { $0.session == sessionId && $0.deliveredAt == nil }) { return [] }
        return try change { s in
            let mine = s.notes.filter { $0.session == sessionId && $0.deliveredAt == nil }
            let ids = Set(mine.map { $0.id })
            let now = clock()
            s.notes = s.notes.map { n in var n = n; if ids.contains(n.id) && n.session == sessionId { n.deliveredAt = now }; return n }
            return mine
        }
    }

    /** The last things a session said and did, read from the end of its record. Never what its tools answered, which can be anything. */
    func tail(_ sessionId: String) throws -> String {
        let se = try session(sessionId)
        guard let file = record(se), isFile(file), let handle = FileHandle(forReadingAtPath: file) else { throw Problem(404, "The record of this session is not on this computer") }
        defer { try? handle.close() }
        let size = (try? handle.seekToEnd()) ?? 0
        let from = size > 400_000 ? size - 400_000 : 0
        try? handle.seek(toOffset: from)
        var text = String(decoding: (try? handle.readToEnd()) ?? Data(), as: UTF8.self)
        if from > 0 { text = text.after(first: "\n") }
        var said: [String] = []
        for line in text.split(separator: "\n") {
            guard let o = (try? JSONSerialization.jsonObject(with: Data(line.utf8))) as? [String: Any], o["type"] as? String == "assistant",
                  let blocks = (o["message"] as? [String: Any])?["content"] as? [Any] else { continue }
            let at = ((o["timestamp"] as? String) ?? "").after(first: "T").take(5)
            for b in blocks {
                guard let block = b as? [String: Any] else { continue }
                if block["type"] as? String == "text", let t = (block["text"] as? String)?.trimmed, !t.isEmpty {
                    said.append("\(at) UTC  said: \(t.take(700))\(t.count > 700 ? "…" : "")")
                } else if block["type"] as? String == "tool_use" {
                    let input = block["input"] as? [String: Any]
                    let what = (input?["description"] as? String) ?? (input?["file_path"] as? String) ?? (input?["pattern"] as? String) ?? (input?["command"] as? String) ?? ""
                    said.append("\(at) UTC  did: \(block["name"] as? String ?? "null") \(what.replacingOccurrences(of: "\n", with: " ").take(160))")
                }
            }
        }
        return said.isEmpty ? "Nothing said or done yet." : said.suffix(25).joined(separator: "\n\n")
    }

    // ---- files being changed. Kept in memory only: a lease lasts minutes.

    private func overlap(_ a: String, _ b: String) -> Bool { a == b || (a.hasSuffix("/") && b.hasPrefix(a)) || (b.hasSuffix("/") && a.hasPrefix(b)) }

    /** The leases that still count: not run out, and not held by a session that has closed. */
    func leases() -> [Lease] {
        lock.lock(); defer { lock.unlock() }
        let now = clock()
        let closed = Set(state.sessions.filter { $0.ended }.map { $0.id })
        leaseList.removeAll { $0.until <= now || closed.contains($0.holder) }
        return leaseList
    }

    /** Gives the holder every path asked for, or none of them. */
    func lease(_ n: NewLease) throws -> [Lease] {
        lock.lock(); defer { lock.unlock() }
        if !n.holder.matches("[A-Za-z0-9][A-Za-z0-9_.@/-]{0,120}") { throw Problem(400, "Bad holder '\(n.holder)'") }
        if n.paths.isEmpty || n.paths.count > 50 { throw Problem(400, "Give 1 to 50 paths") }
        if !(1...240).contains(n.minutes) { throw Problem(400, "minutes must be 1 to 240") }
        let paths = distinct(n.paths.map { $0.trimmed })
        if let bad = paths.first(where: { p in !p.hasPrefix("/") || p.count > 500 || p == "/" || (p + "/").contains("/../") || p.unicodeScalars.contains { $0.value < 32 || ($0.value >= 127 && $0.value < 160) } }) {
            throw Problem(400, "Bad path '\(bad)': give the full path of a file, or of a folder with / at its end")
        }
        let live = leases(), now = clock()
        for p in paths {
            if let other = live.first(where: { $0.holder != n.holder && overlap($0.path, p) }) {
                let left = max(1, (other.until - now) / 60_000 + 1)
                throw Problem(409, "\(other.path) is being changed by \(other.name.isEmpty ? other.holder.take(8) : other.name)" + (other.task.isEmpty ? "" : " for task \(other.task)") +
                    ". Its lease runs out in \(left) min unless it changes the file again. Work on something else, or agree with it by mail (post)")
            }
        }
        if live.filter({ $0.holder == n.holder && !paths.contains($0.path) }).count + paths.count > 200 { throw Problem(409, "One session holds at most 200 files. Release some") }
        let given = n.name.take(80)
        let name = given.isEmpty ? (state.sessions.first { $0.id == n.holder }?.mail ?? "") : given
        let mine = paths.map { p in Lease(path: p, holder: n.holder, name: name, task: n.task.take(80), since: live.first { $0.holder == n.holder && $0.path == p }?.since ?? now, until: now + Int64(n.minutes) * 60_000) }
        leaseList.removeAll { $0.holder == n.holder && paths.contains($0.path) }
        leaseList += mine
        return mine
    }

    /** Gives files back before their time: the paths named, or all of the holder's when none is named. */
    func release(_ r: Release) -> Int {
        lock.lock(); defer { lock.unlock() }
        let before = leaseList.count
        leaseList.removeAll { $0.holder == r.holder && (r.paths.isEmpty || r.paths.contains($0.path)) }
        return before - leaseList.count
    }

    /** A made-up run, so the board can be seen working before an orchestrator uses it. */
    func addExample() throws -> Run {
        let run = try addRun(NewRun(name: "Example: weather app", goal: "Build a small weather app with a forecast screen and tests. Sample data, no agents are running.", budgetUsd: 5.0, maxParallel: 3), example: true)
        let m: Int64 = 60_000, now = clock()
        func t(_ key: String, _ title: String, _ info: String, _ need: String, _ model: String, _ est: Double, _ deps: String...) -> Task {
            Task(id: "\(run.id)-\(key)", runId: run.id, key: key, title: title, info: info, model: model, needs: [need], deps: deps, estimateMin: est, updatedAt: now)
        }
        var research = t("research", "Compare weather data sources", "Need free hourly forecasts. Compare limits, coverage and licence terms.", "claude-code", "claude-sonnet-5-6", 8.0)
        research.status = .done; research.progress = 100; research.agent = "researcher"; research.startedAt = now - 31 * m; research.finishedAt = now - 24 * m
        research.inputTokens = 84_000; research.outputTokens = 9_200; research.costUsd = 0.26
        research.log = [LogLine(at: now - 31 * m, text: "Started"), LogLine(at: now - 24 * m, text: "Picked Open-Meteo")]
        var models = t("models", "Data models and client", "Kotlin client for the forecast endpoint, with caching.", "claude-code", "claude-opus-5-6", 15.0, "research")
        models.status = .running; models.progress = 70; models.agent = "backend"; models.startedAt = now - 14 * m; models.progressAt = now
        models.inputTokens = 210_000; models.outputTokens = 31_000; models.costUsd = 1.46
        models.log = [LogLine(at: now - 14 * m, text: "Started"), LogLine(at: now - 2 * m, text: "Client works, adding the cache")]
        var design = t("design", "Forecast screen design", "One screen: now, next 24 hours, next 7 days.", "claude-code", "claude-opus-5-6", 12.0, "research")
        design.status = .review; design.progress = 90; design.agent = "designer"; design.startedAt = now - 22 * m
        design.inputTokens = 96_000; design.outputTokens = 18_000; design.costUsd = 0.74
        design.log = [LogLine(at: now - 3 * m, text: "Two layouts ready")]; design.options = ["A", "B"]
        design.ask = "Which layout do you want, A or B? I'd pick A because it shows rain sooner."
        design.result = "Layout A: big temperature on top, hourly strip under it, then the week.\nLayout B: the week first, tap a day for its hours."
        let list = [research, models, design,
            t("copy", "Write the store listing", "Short and long description from the README.", "ollama", "gpt-oss:20b", 6.0, "research"),
            t("screen", "Build the forecast screen", "Use the approved layout and the client from the models task.", "claude-code", "claude-opus-5-6", 25.0, "models", "design"),
            t("tests", "UI and client tests", "Cover offline, slow network and bad data.", "claude-code", "claude-sonnet-5-6", 14.0, "screen"),
            t("maps", "Rain radar layer", "Animated radar tiles over the map.", "maps-api", "claude-opus-5-6", 20.0, "models")]
        try change { s in s.tasks += list }
        return run
    }
}

private let SECRET_FOLDERS = [".ssh", ".gnupg", ".aws", ".azure", ".kube", ".docker", ".password-store", ".config/gh", ".config/gcloud", ".config/op",
                              "Library/Keychains", "Library/Cookies", "Library/Application Support/com.apple.TCC"]
private let SECRET_NAMES: Set<String> = [".netrc", ".npmrc", ".pypirc", ".git-credentials", ".claude.json", "credentials", "credentials.json", ".credentials.json",
                                         "remote.auth.json", "remote.token", "push.topic", "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519", "id_ed25519_sk", "id_ecdsa_sk"]
private let SECRET_ENDINGS = [".pem", ".key", ".p12", ".pfx", ".keychain", ".keychain-db", ".kdbx", ".jks", ".keystore"]

/** True for a file that is a key, a password store or a sign-in record. The real place is judged, so a link to such a file is no way round. */
func holdsSecrets(_ file: String) -> Bool {
    let real = URL(fileURLWithPath: file).resolvingSymlinksInPath().path.lowercased()
    let home = URL(fileURLWithPath: NSHomeDirectory()).resolvingSymlinksInPath().path
    let name = (real as NSString).lastPathComponent
    return SECRET_FOLDERS.contains { let folder = (home + "/" + $0).lowercased(); return real == folder || real.hasPrefix(folder + "/") }
        || SECRET_NAMES.contains(name) || name == ".env" || name.hasPrefix(".env.") || SECRET_ENDINGS.contains { name.hasSuffix($0) }
}

/** Runs a program and gives back its exit code and what it printed. Nil when it could not be started. */
func runProgram(_ path: String, _ args: [String], seconds: Double = 8) -> (Int32, String)? {
    let p = Process()
    p.executableURL = URL(fileURLWithPath: path)
    p.arguments = args
    let out = Pipe()
    p.standardOutput = out; p.standardError = FileHandle.nullDevice; p.standardInput = FileHandle.nullDevice
    do { try p.run() } catch { return nil }
    let deadline = DispatchTime.now() + seconds
    DispatchQueue.global().asyncAfter(deadline: deadline) { if p.isRunning { p.terminate() } }
    let data = out.fileHandleForReading.readDataToEndOfFile()
    p.waitUntilExit()
    return (p.terminationStatus, String(decoding: data, as: UTF8.self))
}

/** What changed in a file since the last commit, or a note saying why there is nothing to show. */
private func gitChanges(_ file: String) -> (String?, String) {
    let folder = (file as NSString).deletingLastPathComponent, name = (file as NSString).lastPathComponent
    // These switches stop a repository's own settings from running other programs.
    func git(_ args: String...) -> (Int32, String)? { runProgram("/usr/bin/env", ["git", "-c", "core.fsmonitor=false", "-C", folder] + args) }
    guard let inside = git("rev-parse", "--is-inside-work-tree") else { return (nil, "Git isn't available.") }
    if inside.0 != 0 { return (nil, "This file isn't in a Git repository, so there are no changes to compare.") }
    if git("ls-files", "--error-unmatch", "--", name)?.0 != 0 { return (nil, "This is a new file that Git isn't tracking yet.") }
    guard let diff = git("diff", "--no-ext-diff", "--no-textconv", "--no-color", "HEAD", "--", name), diff.0 == 0 else { return (nil, "Git couldn't compare this file.") }
    return diff.1.isBlank ? (nil, "No changes since the last commit.") : (diff.1.take(1_000_000), "")
}

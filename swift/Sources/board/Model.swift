import Foundation

// What the board keeps and sends, field for field as the Kotlin server writes it (shared/.../Model.kt).
// A field that is missing when read takes its default, and one that is nil is left out when written.

protocol DefaultSource { associatedtype Value: Codable & Equatable; static var value: Value { get } }

@propertyWrapper
struct Default<S: DefaultSource>: Codable, Equatable {
    var wrappedValue: S.Value
    init(wrappedValue: S.Value) { self.wrappedValue = wrappedValue }
    init() { wrappedValue = S.value }
    init(from decoder: Decoder) throws { wrappedValue = try decoder.singleValueContainer().decode(S.Value.self) }
    func encode(to encoder: Encoder) throws { var c = encoder.singleValueContainer(); try c.encode(wrappedValue) }
}

extension KeyedDecodingContainer {
    func decode<S>(_ type: Default<S>.Type, forKey key: Key) throws -> Default<S> { try decodeIfPresent(type, forKey: key) ?? Default() }
}

enum Str: DefaultSource { static let value = "" }
enum No: DefaultSource { static let value = false }
enum Zero: DefaultSource { static let value = 0 }
enum ZeroL: DefaultSource { static let value: Int64 = 0 }
enum Three: DefaultSource { static let value = 3 }
enum Ten: DefaultSource { static let value = 10 }
enum Strs: DefaultSource { static let value: [String] = [] }
enum List<T: Codable & Equatable>: DefaultSource { static var value: [T] { [] } }
enum Times: DefaultSource { static let value: [String: Int64] = [:] }
enum Queued: DefaultSource { static let value = Status.queued }
enum Normal: DefaultSource { static let value = Priority.normal }

enum Status: String, Codable { case queued, running, review, done, failed, cancelled }
enum Priority: String, Codable, Comparable {
    case high, normal, low
    var rank: Int { self == .high ? 0 : self == .normal ? 1 : 2 }
    static func < (a: Priority, b: Priority) -> Bool { a.rank < b.rank }
}

struct WorkLink: Codable, Equatable { var label: String; var url: String }
/// A document of a run, shown at its top: a file on the board's computer.
struct RunDoc: Codable, Equatable { var path: String; @Default<Str> var label: String = "" }
/// A listed file or document as the viewer asks for it. Text comes with it; anything else is fetched from .../raw.
struct DocView: Codable { var name = ""; var path = ""; var kind = ""; var size: Int64 = 0; var line: Int?; var text = ""; var more = false; var problem = ""; var diff: String?; var diffNote = ""; var scripts = false }
struct TaskFile: Codable, Equatable { var path: String; @Default<Str> var note: String = ""; var line: Int? }
struct FileView: Codable { var text = ""; var more = false; var problem = ""; var diff: String?; var diffNote = "" }
struct LogLine: Codable, Equatable { var at: Int64; var text: String }

struct Task: Codable, Equatable {
    var id: String
    var runId: String
    var key: String
    var title: String
    @Default<Str> var info: String = ""
    @Default<Str> var agent: String = ""
    @Default<Str> var model: String = ""
    @Default<Strs> var needs: [String] = []
    @Default<Strs> var deps: [String] = []
    @Default<Queued> var status: Status = .queued
    @Default<Zero> var progress: Int = 0
    var estimateMin: Double?
    var etaMin: Double?
    var etaAt: Int64?
    var progressAt: Int64?
    var startedAt: Int64?
    var finishedAt: Int64?
    @Default<ZeroL> var updatedAt: Int64 = 0
    @Default<ZeroL> var inputTokens: Int64 = 0
    @Default<ZeroL> var outputTokens: Int64 = 0
    @Default<ZeroL> var cacheReadTokens: Int64 = 0
    @Default<ZeroL> var cacheWriteTokens: Int64 = 0
    @Default<ZeroL> var cacheWrite1hTokens: Int64 = 0
    var costUsd: Double?
    @Default<No> var costIncomplete: Bool = false
    @Default<List<LogLine>> var log: [LogLine] = []
    @Default<Str> var ask: String = ""
    @Default<Str> var result: String = ""
    @Default<List<WorkLink>> var links: [WorkLink] = []
    @Default<List<TaskFile>> var files: [TaskFile] = []
    @Default<Strs> var options: [String] = []
    @Default<Strs> var images: [String] = []
    @Default<Normal> var priority: Priority = .normal
    @Default<Str> var area: String = ""
    @Default<Str> var reviews: String = ""
}

struct Run: Codable, Equatable {
    var id: String
    var name: String
    @Default<Str> var goal: String = ""
    var budgetUsd: Double?
    @Default<Three> var maxParallel: Int = 3
    @Default<ZeroL> var createdAt: Int64 = 0
    @Default<No> var example: Bool = false
    @Default<Str> var code: String = ""
    @Default<Str> var stopped: String = ""
    @Default<Str> var stoppedBy: String = ""
    var stoppedAt: Int64?
    @Default<Str> var notDoing: String = ""
    @Default<List<RunDoc>> var docs: [RunDoc] = []
}

struct StopRun: Codable { var reason: String; @Default<Str> var by: String = "" }
/// Stops every run with open work. With `hard`, every agent's terminal is also interrupted and told.
struct StopAll: Codable { var reason: String; @Default<Str> var by: String = ""; @Default<No> var hard: Bool = false }
struct StoppedAll: Codable { var runs: [String]; var interrupted: [String] = []; var missed: [String] = [] }
/// How the reason of a run begins when everything was stopped at once: that is how letting everything go on finds them.
let everything = "Everything stopped: "
struct StoppedRun: Codable { var run: String; var name: String; var reason: String; var by: String; var at: Int64 }
struct Notices: Codable { var quiet: [QuietTask] = []; var stopped: [StoppedRun] = [] }

enum ApiKind: String, Codable { case command, url, env, manual }
struct ApiDef: Codable, Equatable, Hashable {
    var id: String
    var name: String
    var kind: ApiKind
    @Default<Str> var target: String = ""
    @Default<Str> var contains: String = ""
    @Default<No> var available: Bool = false
    @Default<Str> var note: String = ""
    func hash(into h: inout Hasher) { h.combine(id); h.combine(target); h.combine(contains); h.combine(available) }
}
struct ApiStatus: Codable { var def: ApiDef; var ok: Bool; var detail: String }

enum Ready: String, Codable { case ready, waiting, blocked, started }
struct Readiness: Codable { var state: Ready; var reason = "" }
struct TimeLeft: Codable { var minutes: Double; var basis: String; var overdue = false }

struct TaskView: Codable {
    var task: Task
    var ready: Readiness
    var left: TimeLeft?
    var startsInMin: Double?
    var quietMin: Int?
    var order: Int?
    var liftedBy: String?
    var session: SessionView?
    var ownReview = false
    var stranded = ""
}

struct Summary: Codable {
    var progress: Int
    var leftMin: Double
    var unknownTime: Int
    var stuck: Int
    var costUsd: Double
    var costIncomplete: Bool
    var costReported: Bool
    var ready: Int
    var running: Int
    var open: Int
    var stalled = false
    var stranded = 0
}

struct RunView: Codable { var run: Run; var tasks: [TaskView]; var summary: Summary }
struct Board: Codable { var now: Int64; var runs: [RunView]; var apis: [ApiStatus]; var version = ""; var archived: [ArchivedRun] = []; var problems: [String] = [] }

let NOTE_LATE_MIN = 15
let LARGE_CONTEXT: Int64 = 250_000
let CHECK_AFTER_MIN = 30
let QUIET_AFTER_MIN = 10
let STALLED_AFTER_MIN = 30
let JOBS = "JOBS"

struct ArchivedRun: Codable, Equatable { var id: String; var code: String; var name: String; var tasks: Int; var at: Int64 }
struct RunFile: Codable, Equatable { var run: Run; var tasks: [Task] }

struct Usage: Codable, Equatable {
    @Default<Str> var model: String = ""
    @Default<ZeroL> var inputTokens: Int64 = 0
    @Default<ZeroL> var outputTokens: Int64 = 0
    @Default<ZeroL> var cacheReadTokens: Int64 = 0
    @Default<ZeroL> var cacheWriteTokens: Int64 = 0
    @Default<ZeroL> var cacheWrite1hTokens: Int64 = 0
    var costUsd: Double?
    @Default<No> var longPrompt: Bool = false
}

struct Session: Codable, Equatable {
    var id: String
    @Default<Str> var project: String = ""
    @Default<Str> var parent: String = ""
    @Default<Str> var transcript: String = ""
    @Default<List<Usage>> var uses: [Usage] = []
    @Default<ZeroL> var contextTokens: Int64 = 0
    @Default<Times> var tasks: [String: Int64] = [:]
    @Default<ZeroL> var activeAt: Int64 = 0
    @Default<No> var ended: Bool = false
    @Default<ZeroL> var baseTokens: Int64 = 0
    @Default<Str> var brief: String = ""
    @Default<Strs> var named: [String] = []
    @Default<Zero> var calls: Int = 0
    @Default<ZeroL> var startedAt: Int64 = 0
    @Default<ZeroL> var reportedAt: Int64 = 0
    @Default<Str> var rex: String = ""
    @Default<ZeroL> var pid: Int64 = 0
    @Default<Str> var cwd: String = ""
    @Default<Str> var mail: String = ""
    @Default<Str> var repo: String = ""
    @Default<Str> var branch: String = ""
}

struct Note: Codable, Equatable {
    var id: Int
    var session: String
    var text: String
    var at: Int64
    @Default<Str> var task: String = ""
    var deliveredAt: Int64?
    @Default<No> var typed: Bool = false
}
struct NewNote: Codable { var text: String; @Default<Str> var task: String = "" }

struct AgentView: Codable {
    var session: SessionView
    var helper: Bool
    var parent: String
    var brief: String
    var transcript: String
    var calls: Int
    var startedAt: Int64
    var activeAt: Int64
    var notes: [Note] = []
    var `where` = ""
    var tasks: [String] = []
    var files: [String] = []
}

struct QuietTask: Codable { var id: String; var title: String; var quietMin: Int }
enum SessionState: String, Codable { case working, idle, ended }

struct SessionView: Codable {
    var id: String
    var state: SessionState
    var idleMin: Int
    var contextTokens: Int64
    var baseTokens: Int64 = 0
    var inputTokens: Int64
    var outputTokens: Int64
    var costUsd: Double?
    var costIncomplete: Bool
    var openTasks: Int
    var helpersWorking = 0
    var pane = false
    var mail = ""
    var repo = ""
    var branch = ""
}

// Request bodies. `keys` are the only fields a request may carry: a misspelled one is an error, not silently dropped.

protocol Body: Decodable { static var keys: Set<String> { get } }

struct NewRun: Body {
    static let keys: Set<String> = ["name", "goal", "budgetUsd", "maxParallel", "code", "notDoing"]
    var name: String
    @Default<Str> var goal: String = ""
    var budgetUsd: Double?
    @Default<Three> var maxParallel: Int = 3
    var code: String?
    @Default<Str> var notDoing: String = ""
}
struct RunPatch: Body {
    static let keys: Set<String> = ["name", "goal", "code", "notDoing", "docs"]
    var name: String?; var goal: String?; var code: String?; var notDoing: String?; var docs: [RunDoc]?
}
struct NewTask: Body {
    static let keys: Set<String> = ["key", "title", "info", "needs", "deps", "agent", "model", "estimateMin", "priority", "area", "reviews"]
    var key: String
    var title: String
    @Default<Str> var info: String = ""
    var needs: [String]
    @Default<Strs> var deps: [String] = []
    @Default<Str> var agent: String = ""
    @Default<Str> var model: String = ""
    var estimateMin: Double?
    @Default<Normal> var priority: Priority = .normal
    @Default<Str> var area: String = ""
    @Default<Str> var reviews: String = ""
}
struct NewTasks: Body { static let keys: Set<String> = ["tasks"]; var tasks: [NewTask] }
struct NewJob: Body {
    static let keys: Set<String> = ["title", "info", "priority"]
    var title: String; @Default<Str> var info: String = ""; @Default<Normal> var priority: Priority = .normal
}
struct Lease: Codable, Equatable { var path: String; var holder: String; var name = ""; var task = ""; var since: Int64 = 0; var until: Int64 = 0 }
struct NewLease: Body {
    static let keys: Set<String> = ["holder", "paths", "name", "task", "minutes"]
    var holder: String; var paths: [String]; @Default<Str> var name: String = ""; @Default<Str> var task: String = ""; @Default<Ten> var minutes: Int = 10
}
struct Release: Body { static let keys: Set<String> = ["holder", "paths"]; var holder: String; @Default<Strs> var paths: [String] = [] }
struct Claim: Body { static let keys: Set<String> = ["agent", "model"]; @Default<Str> var agent: String = ""; @Default<Str> var model: String = "" }
struct TaskPatch: Body {
    static let keys: Set<String> = ["status", "progress", "etaMin", "estimateMin", "info", "agent", "model", "log", "ask", "result", "links", "files", "options", "priority", "area", "title"]
    var status: Status?
    var progress: Int?
    var etaMin: Double?
    var estimateMin: Double?
    var info: String?
    var agent: String?
    var model: String?
    var log: String?
    var ask: String?
    var result: String?
    var links: [WorkLink]?
    var files: [TaskFile]?
    var options: [String]?
    var priority: Priority?
    var area: String?
    var title: String?
    /** True when nothing but where the task belongs is changed: that is no sign of life from the agent. */
    var onlyPlacing: Bool {
        status == nil && progress == nil && etaMin == nil && estimateMin == nil && info == nil && agent == nil && model == nil && log == nil && ask == nil && result == nil && links == nil && files == nil && options == nil
    }
}
extension Usage: Body { static let keys: Set<String> = ["model", "inputTokens", "outputTokens", "cacheReadTokens", "cacheWriteTokens", "cacheWrite1hTokens", "costUsd", "longPrompt"] }
extension Session: Body {
    static let keys: Set<String> = ["id", "project", "parent", "transcript", "uses", "contextTokens", "tasks", "activeAt", "ended", "baseTokens", "brief", "named", "calls", "startedAt", "reportedAt", "rex", "pid", "cwd", "mail", "repo", "branch"]
}
extension NewNote: Body { static let keys: Set<String> = ["text", "task"] }
extension StopAll: Body { static let keys: Set<String> = ["reason", "by", "hard"] }
extension StopRun: Body { static let keys: Set<String> = ["reason", "by"] }
extension ApiDef: Body { static let keys: Set<String> = ["id", "name", "kind", "target", "contains", "available", "note"] }

struct ApiError: Codable { var error: String }
struct Problem: Error { var code: Int; var message: String; init(_ code: Int, _ message: String) { self.code = code; self.message = message } }

struct State: Codable {
    @Default<One> var nextRun: Int = 1
    @Default<List<Run>> var runs: [Run] = []
    @Default<List<Task>> var tasks: [Task] = []
    var apis: [ApiDef]?
    @Default<List<Session>> var sessions: [Session] = []
    @Default<List<ArchivedRun>> var archived: [ArchivedRun] = []
    @Default<List<Note>> var notes: [Note] = []
    @Default<One> var nextNote: Int = 1
}
enum One: DefaultSource { static let value = 1 }

let defaultApis = [
    ApiDef(id: "claude-code", name: "Claude Code", kind: .command, target: "claude", note: "Run agents with claude -p, or as subagents"),
    ApiDef(id: "claude-api", name: "Claude API", kind: .env, target: "ANTHROPIC_API_KEY", note: "Direct API calls, billed per token"),
    ApiDef(id: "ollama", name: "Ollama gpt-oss:20b", kind: .url, target: "http://127.0.0.1:11434/api/tags", contains: "gpt-oss:20b", note: "Local model, free"),
]

func encode<T: Encodable>(_ value: T) -> Data { let e = JSONEncoder(); e.outputFormatting = [.withoutEscapingSlashes]; return try! e.encode(value) }

/** Reads a request body. An unknown field, a wrong type or broken JSON is the caller's mistake: 400. */
func decodeBody<T: Body>(_ type: T.Type, _ data: Data) throws -> T {
    guard let any = try? JSONSerialization.jsonObject(with: data), let object = any as? [String: Any] else { throw Problem(400, "Bad JSON") }
    if let extra = object.keys.sorted().first(where: { !T.keys.contains($0) }) { throw Problem(400, "Encountered an unknown key '\(extra)'") }
    if T.self == NewTasks.self, let tasks = object["tasks"] as? [[String: Any]] {
        for t in tasks { if let extra = t.keys.sorted().first(where: { !NewTask.keys.contains($0) }) { throw Problem(400, "Encountered an unknown key '\(extra)'") } }
    }
    do { return try JSONDecoder().decode(T.self, from: data) } catch { throw Problem(400, "Bad request: a field is missing or has the wrong kind of value") }
}

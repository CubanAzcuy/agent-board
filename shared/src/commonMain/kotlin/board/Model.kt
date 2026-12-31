package board

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

val boardJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

/** For request bodies: a misspelled field is an error instead of being silently dropped. */
val requestJson = Json { ignoreUnknownKeys = false; explicitNulls = false }

@Serializable
enum class Status {
    @SerialName("queued") Queued,
    @SerialName("running") Running,
    @SerialName("review") Review,
    @SerialName("done") Done,
    @SerialName("failed") Failed,
    @SerialName("cancelled") Cancelled,
}

/** What to pick up first among tasks that could start. */
@Serializable
enum class Priority {
    @SerialName("high") High,
    @SerialName("normal") Normal,
    @SerialName("low") Low,
}

@Serializable data class WorkLink(val label: String, val url: String)
/** A file on the board's computer worth looking at. [line] is where to start, counted from 1. */
@Serializable data class TaskFile(val path: String, val note: String = "", val line: Int? = null)
@Serializable data class FileView(val text: String = "", val more: Boolean = false, val problem: String = "", val diff: String? = null, val diffNote: String = "")
@Serializable data class LogLine(val at: Long, val text: String)
/** A document of a run, shown at its top: a file on the board's computer. */
@Serializable data class RunDoc(val path: String, val label: String = "")
/** A listed file or document as the viewer asks for it. Text comes with it; anything else is fetched from .../raw. */
@Serializable data class DocView(val name: String = "", val path: String = "", val kind: String = "", val size: Long = 0, val line: Int? = null, val text: String = "", val more: Boolean = false, val problem: String = "", val diff: String? = null, val diffNote: String = "", val scripts: Boolean = false)

fun docKind(path: String): String = when (path.substringAfterLast('/').substringAfterLast('.', "").lowercase()) {
    "md", "markdown" -> "markdown"
    "html", "htm" -> "html"
    "png", "jpg", "jpeg", "gif", "webp", "svg" -> "image"
    "pdf" -> "pdf"
    "mp4", "m4v", "mov", "webm" -> "video"
    "mp3", "m4a", "wav", "ogg", "aac", "flac" -> "audio"
    else -> "text"
}

@Serializable
data class Task(
    val id: String,
    val runId: String,
    val key: String,
    val title: String,
    val info: String = "",
    val agent: String = "",
    val model: String = "",
    /** Ids of the APIs this task has to be able to use. */
    val needs: List<String> = emptyList(),
    /** Keys of tasks in the same run that must be done first. */
    val deps: List<String> = emptyList(),
    val status: Status = Status.Queued,
    val progress: Int = 0,
    val estimateMin: Double? = null,
    val etaMin: Double? = null,
    val etaAt: Long? = null,
    val progressAt: Long? = null,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val updatedAt: Long = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    /** Written to the one-hour cache, which costs more than the five-minute one in [cacheWriteTokens]. */
    val cacheWrite1hTokens: Long = 0,
    /** Null until something reports usage. Null is not the same as free. */
    val costUsd: Double? = null,
    /** True when some reported tokens used a model with no known price. */
    val costIncomplete: Boolean = false,
    val log: List<LogLine> = emptyList(),
    /** What the agent needs from the person. Set while the status is review. */
    val ask: String = "",
    /** The work itself, or a summary of it, as plain text. */
    val result: String = "",
    val links: List<WorkLink> = emptyList(),
    val files: List<TaskFile> = emptyList(),
    /** Ready-made answers to [ask]. */
    val options: List<String> = emptyList(),
    /** Names of uploaded pictures. */
    val images: List<String> = emptyList(),
    val priority: Priority = Priority.Normal,
    /** The part of the project it belongs to, like Android or Docs. The board shows how far each one is. */
    val area: String = "",
    /** Key of the task in the same run whose work this one checks. Whoever did that work can't take this one. */
    val reviews: String = "",
)

@Serializable
data class Run(
    val id: String,
    val name: String,
    val goal: String = "",
    val budgetUsd: Double? = null,
    val maxParallel: Int = 3,
    val createdAt: Long = 0,
    val example: Boolean = false,
    /** Short id people see, like MC. Tasks are MC-T19. */
    val code: String = "",
    /** Why nothing new may start in this run. Empty when it is going. Anybody may stop a run; a person lets it go on. */
    val stopped: String = "",
    val stoppedBy: String = "",
    val stoppedAt: Long? = null,
    /** What was decided against, so no agent builds it anyway. */
    val notDoing: String = "",
    val docs: List<RunDoc> = emptyList(),
)

@Serializable data class StopRun(val reason: String, val by: String = "")
/** Stops every run with open work. With [hard], every agent's terminal is also interrupted and told. */
@Serializable data class StopAll(val reason: String, val by: String = "", val hard: Boolean = false)
/** [runs]: the codes of the runs it changed. [interrupted] and [missed]: sessions whose terminal was, or could not be, interrupted. */
@Serializable data class StoppedAll(val runs: List<String>, val interrupted: List<String> = emptyList(), val missed: List<String> = emptyList())
@Serializable data class StoppedRun(val run: String, val name: String, val reason: String, val by: String, val at: Long)
/** What a session should be told when it next pauses. */
@Serializable data class Notices(val quiet: List<QuietTask> = emptyList(), val stopped: List<StoppedRun> = emptyList())

@Serializable
enum class ApiKind {
    @SerialName("command") Command,
    @SerialName("url") Url,
    @SerialName("env") Env,
    @SerialName("manual") Manual,
}

/** Something an agent can be run with. [target] is a command name, URL or env var name. */
@Serializable
data class ApiDef(
    val id: String,
    val name: String,
    val kind: ApiKind,
    val target: String = "",
    /** For URLs: text the response has to contain. */
    val contains: String = "",
    /** For manual entries: whether it can be used. */
    val available: Boolean = false,
    val note: String = "",
)

@Serializable data class ApiStatus(val def: ApiDef, val ok: Boolean, val detail: String)

@Serializable
enum class Ready {
    @SerialName("ready") Ready,
    @SerialName("waiting") Waiting,
    @SerialName("blocked") Blocked,
    /** Already started or finished, so the question no longer applies. */
    @SerialName("started") Started,
}

@Serializable data class Readiness(val state: Ready, val reason: String = "")

@Serializable data class TimeLeft(val minutes: Double, val basis: String, val overdue: Boolean = false)

@Serializable
data class TaskView(
    val task: Task,
    val ready: Readiness,
    val left: TimeLeft? = null,
    val startsInMin: Double? = null,
    val quietMin: Int? = null,
    /** Place in the run's queue, 1 is picked up next. Null when it has started or is blocked. */
    val order: Int? = null,
    /** Key of the more important task that is waiting for this one, which moves this one up. */
    val liftedBy: String? = null,
    /** The session that last worked on it, when its computer reports sessions. */
    val session: SessionView? = null,
    /** True when the session that checks this work is the one that did it, so the check is not a second pair of eyes. */
    val ownReview: Boolean = false,
    /** Why nobody can be got to carry on with this running task. Empty while somebody is on it or can still be reached. */
    val stranded: String = "",
)

@Serializable
data class Summary(
    val progress: Int,
    val leftMin: Double,
    /** Tasks with no time estimate. When above 0, [leftMin] is a minimum. */
    val unknownTime: Int,
    val stuck: Int,
    val costUsd: Double,
    val costIncomplete: Boolean,
    val costReported: Boolean,
    val ready: Int,
    val running: Int,
    val open: Int,
    /** Work is left that no person is holding up, and nobody is doing any of it. */
    val stalled: Boolean = false,
    /** Running tasks whose agent is gone and can't be reached: a person has to put them back or hand them on. */
    val stranded: Int = 0,
)

@Serializable data class RunView(val run: Run, val tasks: List<TaskView>, val summary: Summary)
/** [version] changes when anything on the board does. Send it back as ?since= to be told "nothing new" instead of getting it all again. */
@Serializable data class Board(val now: Long, val runs: List<RunView>, val apis: List<ApiStatus>, val version: String = "", val archived: List<ArchivedRun> = emptyList(),
    /** What is not getting through: notes no agent picked up, sessions at work whose hook is silent. Empty when all is well. */
    val problems: List<String> = emptyList())

/** A note should reach a working agent within one step. After this long something is in the way. */
const val NOTE_LATE_MIN = 15

/** A finished run that was put away: off the board and out of its memory, kept whole in a file of its own. */
@Serializable data class ArchivedRun(val id: String, val code: String, val name: String, val tasks: Int, val at: Long)
@Serializable data class RunFile(val run: Run, val tasks: List<Task>)

/** From here on every turn of a session rereads so much that a fresh one, started from the board, is cheaper. */
const val LARGE_CONTEXT = 250_000L

/**
 * One agent session, as its own computer saw it: what it used, how full its context is and which tasks it touched.
 * A hook sends the whole thing again each time, so nothing is ever counted twice.
 */
@Serializable
data class Session(
    val id: String,
    val project: String = "",
    /** The session that started this one, for a subagent. */
    val parent: String = "",
    /** Where its record is kept on the board's computer. The board looks at when it last changed, never at what is in it. */
    val transcript: String = "",
    /** Totals since the session began, one entry per model. */
    val uses: List<Usage> = emptyList(),
    /** Size of the last prompt: what the session carries along now. */
    val contextTokens: Long = 0,
    /** Task ids it sent to the board, each with the time it last did. */
    val tasks: Map<String, Long> = emptyMap(),
    /** When it last did anything. */
    val activeAt: Long = 0,
    val ended: Boolean = false,
    /** Size of its first prompt: what it was given to begin with, before it read or did anything. */
    val baseTokens: Long = 0,
    /** The start of what it was first told, which for a subagent is its whole job. */
    val brief: String = "",
    /** Task ids its brief names. That is how a subagent that never writes to the board is still found on its task. */
    val named: List<String> = emptyList(),
    /** How many times it called the model. */
    val calls: Int = 0,
    val startedAt: Long = 0,
    /** When the board last heard from its hook. The board sets this itself. */
    val reportedAt: Long = 0,
    /** The Rex pane it runs in, and the process it runs as: where the board can type to it, and how it knows somebody is still there. */
    val rex: String = "",
    val pid: Long = 0,
    /** The folder it works in. */
    val cwd: String = "",
    /** The name it uses for mail between sessions, if it sends any. */
    val mail: String = "",
    /** The project and branch it works in, named as the mail names them, so both tools call it the same. */
    val repo: String = "",
    val branch: String = "",
)

/** Something the person wrote to one session on the board. It waits here until that session next pauses and its hook fetches it. */
@Serializable data class Note(val id: Int, val session: String, val text: String, val at: Long, val task: String = "", val deliveredAt: Long? = null, /** Typed straight into its terminal instead of waiting for it to pause. */ val typed: Boolean = false)
@Serializable data class NewNote(val text: String, val task: String = "")

/** One agent that worked on a task, with enough to look into it. */
@Serializable
data class AgentView(val session: SessionView, val helper: Boolean, val parent: String, val brief: String, val transcript: String, val calls: Int, val startedAt: Long, val activeAt: Long, val notes: List<Note> = emptyList(),
    /** The folder it works in, and the open tasks it holds: so a session can be told from the others. */
    val where: String = "", val tasks: List<String> = emptyList(),
    /** The files it is changing now: nobody else is given these. */
    val files: List<String> = emptyList())

/** After this long without a report the board looks at the agent itself and says whether it is at work. */
const val CHECK_AFTER_MIN = 30

@Serializable data class QuietTask(val id: String, val title: String, val quietMin: Int)

@Serializable
enum class SessionState {
    /** Did something in the last few minutes. */
    @SerialName("working") Working,
    @SerialName("idle") Idle,
    /** Closed. Nobody is working on its tasks any more. */
    @SerialName("ended") Ended,
}

@Serializable
data class SessionView(
    val id: String,
    val state: SessionState,
    val idleMin: Int,
    val contextTokens: Long,
    /** What it began with. The difference to [contextTokens] is what it has picked up since. */
    val baseTokens: Long = 0,
    val inputTokens: Long,
    val outputTokens: Long,
    /** For the whole session, which may cover more than this task. Null when no price is known. */
    val costUsd: Double?,
    val costIncomplete: Boolean,
    /** How many tasks that are still open it touched. */
    val openTasks: Int,
    /** Helpers of its own that are at work right now. An orchestrator that waits for them is working, though it says nothing itself. */
    val helpersWorking: Int = 0,
    /** True when it runs in a terminal pane the board can type into, read and bring to the front. */
    val pane: Boolean = false,
    val mail: String = "",
    val repo: String = "",
    val branch: String = "",
) {
    /** What both the board and the mail call it: its mail name when it has one, else the start of its id. */
    val name: String get() = mail.ifEmpty { id.substringAfterLast('.').removePrefix("agent-").take(8) }
    /** Where it works, like "MetalCompose @ work", or "". */
    val place: String get() = if (repo.isEmpty()) "" else if (branch.isEmpty()) repo else "$repo @ $branch"
}

// Request bodies

@Serializable
data class NewRun(val name: String, val goal: String = "", val budgetUsd: Double? = null, val maxParallel: Int = 3, val code: String? = null, val notDoing: String = "")

@Serializable data class RunPatch(val name: String? = null, val goal: String? = null, val code: String? = null, val notDoing: String? = null, val docs: List<RunDoc>? = null)

@Serializable
data class NewTask(
    val key: String,
    val title: String,
    val info: String = "",
    val needs: List<String>,
    val deps: List<String> = emptyList(),
    val agent: String = "",
    val model: String = "",
    val estimateMin: Double? = null,
    val priority: Priority = Priority.Normal,
    val area: String = "",
    val reviews: String = "",
)

@Serializable data class NewTasks(val tasks: List<NewTask>)

/** A small job: one line somebody wants done, with no run to plan around it. */
@Serializable data class NewJob(val title: String, val info: String = "", val priority: Priority = Priority.Normal)

/**
 * A file somebody is changing. While it lasts nobody else is given the same file, or a folder it lies in.
 * It ends by itself: a lease is a few minutes long and is renewed by every change, so a session that goes away frees its files without a word.
 */
@Serializable data class Lease(val path: String, val holder: String, val name: String = "", val task: String = "", val since: Long = 0, val until: Long = 0)

/** [holder] is the session (helpers use the id of the session that started them). A path that ends in / is a whole folder. */
@Serializable data class NewLease(val holder: String, val paths: List<String>, val name: String = "", val task: String = "", val minutes: Int = 10)
@Serializable data class Release(val holder: String, val paths: List<String> = emptyList())
@Serializable data class Claim(val agent: String = "", val model: String = "")

@Serializable
data class TaskPatch(
    val status: Status? = null,
    val progress: Int? = null,
    val etaMin: Double? = null,
    val estimateMin: Double? = null,
    val info: String? = null,
    val agent: String? = null,
    val model: String? = null,
    val log: String? = null,
    val ask: String? = null,
    val result: String? = null,
    val links: List<WorkLink>? = null,
    val files: List<TaskFile>? = null,
    val options: List<String>? = null,
    val priority: Priority? = null,
    val area: String? = null,
    val title: String? = null,
)

/** Added to the task's totals. Send one per model call, or send [costUsd] if you know the real cost. */
@Serializable
data class Usage(
    val model: String = "",
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    val cacheWrite1hTokens: Long = 0,
    val costUsd: Double? = null,
    /** A call whose prompt was over 100,000 tokens. Only [Session] reports set it, since they add many calls up. */
    val longPrompt: Boolean = false,
)

@Serializable data class ApiError(val error: String)

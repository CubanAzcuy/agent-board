package board

import kotlinx.serialization.Serializable
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

class Problem(val code: Int, message: String) : Exception(message)

/** A session can be silent this long in the middle of a long build without having given up. */
/** The code of the run that small jobs go into. */
const val JOBS = "JOBS"
private const val STALLED_AFTER_MIN = 30

@Serializable
data class State(
    val nextRun: Int = 1,
    val runs: List<Run> = emptyList(),
    val tasks: List<Task> = emptyList(),
    val apis: List<ApiDef> = defaultApis,
    val sessions: List<Session> = emptyList(),
    val archived: List<ArchivedRun> = emptyList(),
    val notes: List<Note> = emptyList(),
    val nextNote: Int = 1,
)

val defaultApis = listOf(
    ApiDef("claude-code", "Claude Code", ApiKind.Command, "claude", note = "Run agents with claude -p, or as subagents"),
    ApiDef("claude-api", "Claude API", ApiKind.Env, "ANTHROPIC_API_KEY", note = "Direct API calls, billed per token"),
    ApiDef("ollama", "Ollama gpt-oss:20b", ApiKind.Url, "http://127.0.0.1:11434/api/tags", contains = "gpt-oss:20b", note = "Local model, free"),
)

/** All state, kept in memory and saved to one JSON file after each change. */
/** How the reason of a run begins when everything was stopped at once: that is how letting everything go on finds them. */
const val EVERYTHING = "Everything stopped: "

class Store(private val file: File, private val clock: () -> Long = System::currentTimeMillis) {
    // A damaged file stops startup here, so it is never overwritten with an empty board.
    private var state: State = if (file.exists()) withCodes(boardJson.decodeFromString(file.readText())) else State()

    /** Boards saved before runs had codes get them here. */
    private fun withCodes(s: State) = s.runs.fold(s.copy(runs = emptyList())) { out, r ->
        val taken = (out.runs + s.runs).map { it.code }.filter { it.isNotEmpty() }
        out.copy(runs = out.runs + if (r.code.isEmpty()) r.copy(code = runCode(r.name, taken)) else r)
    }

    @Synchronized fun read() = state

    /** Goes up with every change. With the start time it names one state of the board, also after a restart. */
    @Volatile private var changes = 0L
    private val born = clock()

    /** Agents and people can say MC or MC-T19 instead of r1 and r1-t19. */
    fun runId(id: String) = read().runs.let { l -> l.find { it.id == id } ?: l.find { it.code.equals(id, true) } }?.id ?: id
    fun taskId(id: String): String {
        val s = read()
        if (s.tasks.any { it.id == id }) return id
        return s.runs.firstNotNullOfOrNull { r -> s.tasks.find { it.runId == r.id && "${r.code}-${it.key}".equals(id, true) } }?.id ?: id
    }

    private fun checkCode(code: String, others: List<Run>) = code.trim().uppercase().also { c ->
        if (!c.matches(Regex("[A-Z][A-Z0-9]{0,5}"))) throw Problem(400, "A code is 1 to 6 letters or numbers and starts with a letter")
        if (others.any { it.code == c }) throw Problem(409, "Code '$c' is already used by another run")
    }

    fun patchRun(id: String, p: RunPatch): Run = change { s ->
        val old = run(s, id)
        if (p.name?.isBlank() == true) throw Problem(400, "A run needs a name")
        val docs = p.docs?.let { docs ->
            if (docs.size > 20) throw Problem(400, "At most 20 documents on a run")
            docs.firstOrNull { !it.path.startsWith("/") && !it.path.startsWith("~/") }?.let { throw Problem(400, "Use the full file path, not '${it.path}'") }
            docs.map { RunDoc(it.path, it.label.trim().take(80)) }
        }
        val new = old.copy(docs = docs ?: old.docs, name = p.name?.trim() ?: old.name, goal = p.goal?.trim() ?: old.goal, code = p.code?.let { checkCode(it, s.runs - old) } ?: old.code, notDoing = p.notDoing?.trim() ?: old.notDoing)
        s.copy(runs = s.runs.map { if (it.id == id) new else it }) to new
    }

    @Synchronized private fun <T> change(block: (State) -> Pair<State, T>): T {
        val (next, result) = block(state)
        file.absoluteFile.parentFile.mkdirs()
        val tmp = File(file.absolutePath + ".tmp")
        tmp.writeText(boardJson.encodeToString(State.serializer(), next))
        Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        state = next
        changes++
        return result
    }

    fun board(apis: List<ApiStatus>): Board {
        val s = read()
        val now = clock()
        val byId = apis.associateBy { it.def.id }
        val open = s.tasks.filter { it.status == Status.Queued || it.status == Status.Running || it.status == Status.Review }.map { it.id }.toSet()
        val views = s.sessions.associate { it.id to viewSession(it, now, open) }
        val owner = owners(s)
        val runs = s.runs.sortedByDescending { it.createdAt }.map { r ->
            val v = viewRun(r, s.tasks.filter { it.runId == r.id }, byId, now)
            val tasks = v.tasks.map { t ->
                // When the helper that reported on a task has finished, the session that started it is the one that has the task now.
                val mine = owner[t.task.id]?.let { id ->
                    val se = s.sessions.find { it.id == id }
                    if (se != null && se.ended && se.parent.isNotEmpty() && s.sessions.any { it.id == se.parent && !it.ended }) se.parent else id
                }
                val checked = t.task.reviews.takeIf { it.isNotEmpty() }?.let { owner["${r.id}-$it"] }
                val seen = if (mine == null) t else t.copy(session = views[mine], ownReview = mine == checked)
                seen.copy(stranded = stranded(seen, s, views))
            }
            // Stalled: it was begun, work is left that waits for no person, and no task or session shows any life.
            val left = tasks.filter { it.task.status == Status.Running || (it.task.status == Status.Queued && it.ready.state == Ready.Ready) }
            val alive = tasks.any { (it.task.status == Status.Running && it.quietMin == null) || (it.task.id in open && it.session?.let { se -> se.state != SessionState.Ended && se.idleMin < STALLED_AFTER_MIN } == true) }
            val begun = tasks.any { it.task.startedAt != null }
            v.copy(tasks = tasks, summary = v.summary.copy(stranded = tasks.count { it.stranded.isNotEmpty() }, stalled = !r.example && r.stopped.isEmpty() && begun && left.isNotEmpty() && !alive))
        }
        return Board(now, runs, apis, version(now, apis), s.archived, problems(s, now))
    }

    /** What is in the way between the board and the agents, in words a person can act on. */
    private fun problems(s: State, now: Long): List<String> {
        val out = mutableListOf<String>()
        val late = s.notes.filter { it.deliveredAt == null && now - it.at > NOTE_LATE_MIN * 60_000L }
        late.groupBy { it.session }.forEach { (id, notes) ->
            val se = s.sessions.find { it.id == id }
            val idle = se?.let { ((now - maxOf(it.activeAt, record(it)?.lastModified() ?: 0)) / 60_000).toInt() }
            val why = when {
                se == null || se.ended -> "that session has closed, so it will never read ${if (notes.size == 1) "it" else "them"}"
                idle != null && idle >= QUIET_AFTER_MIN -> "it has been idle for ${idle / 60} h ${idle % 60} min and only reads notes when it works"
                else -> "it is working but has not picked ${if (notes.size == 1) "it" else "them"} up: its hook may be off (restart that session)"
            }
            out += "${notes.size} note${if (notes.size == 1) "" else "s"} to session ${id.take(8)} not delivered for ${(now - notes.minOf { it.at }) / 60_000} min: $why"
        }
        // A session whose record keeps growing long after its last report is working with no hook: the board is blind to it.
        val open = s.tasks.filter { it.status == Status.Running || it.status == Status.Review }.map { it.id }.toSet()
        val blind = s.sessions.filter { se ->
            !se.ended && se.parent.isEmpty() && se.reportedAt > 0 && se.tasks.keys.any { it in open } &&
                (record(se)?.lastModified() ?: 0) - se.reportedAt > 2 * 3_600_000L
        }
        if (blind.isNotEmpty()) out += "${blind.size} session${if (blind.size == 1) " is" else "s are"} working without reporting for over 2 hours (${blind.joinToString { it.id.take(8) }}): the hook is not running there, so cost, context and notes are out of date"
        return out
    }

    /** A task belongs to the session that sent it to the board last. */
    private fun owners(s: State) = s.sessions.flatMap { se -> se.tasks.map { (task, at) -> Triple(task, at, se.id) } }
        .groupBy { it.first }.mapValues { (_, l) -> l.maxBy { it.second }.third }

    /** Running tasks of one session that it has not reported on for [afterMin] minutes: what it should be reminded of. */
    fun quietTasks(sessionId: String, afterMin: Int): List<QuietTask> {
        val s = read()
        val now = clock()
        val owner = owners(s)
        return s.tasks.filter { it.status == Status.Running && owner[it.id] == sessionId && now - it.updatedAt >= afterMin * 60_000L }
            .map { QuietTask(it.id, it.title, ((now - it.updatedAt) / 60_000).toInt()) }
    }

    /** What [sessionId] should hear: its forgotten tasks, and runs it works in that were stopped. */
    fun notices(sessionId: String, afterMin: Int): Notices {
        val s = read()
        val mine = s.sessions.find { it.id == sessionId }?.tasks?.keys.orEmpty()
        val runs = s.tasks.filter { it.id in mine && (it.status == Status.Running || it.status == Status.Queued || it.status == Status.Review) }.map { it.runId }.toSet()
        return Notices(quietTasks(sessionId, afterMin), s.runs.filter { it.id in runs && it.stopped.isNotEmpty() }.map { StoppedRun(it.code, it.name, it.stopped, it.stoppedBy, it.stoppedAt ?: 0) })
    }

    private fun archiveDir() = File(file.absoluteFile.parentFile, "archive")

    /** Takes a finished run off the board. It is written whole to a file first, with [handoff] beside it, and can be brought back. */
    fun archiveRun(id: String, handoff: String): ArchivedRun = change { s ->
        val run = run(s, id)
        val tasks = s.tasks.filter { it.runId == id }
        if (tasks.isEmpty() || tasks.any { it.status != Status.Done && it.status != Status.Cancelled }) throw Problem(409, "Only a run whose tasks are all done or cancelled can be put away")
        archiveDir().mkdirs()
        val kept = File(archiveDir(), "$id.json")
        val tmp = File(kept.path + ".tmp")
        tmp.writeText(boardJson.encodeToString(RunFile.serializer(), RunFile(run, tasks)))
        // Read it back before anything is removed: the board never lets go of what it could not keep.
        if (boardJson.decodeFromString(RunFile.serializer(), tmp.readText()) != RunFile(run, tasks)) throw Problem(500, "The run could not be written to its file, so it stays on the board")
        Files.move(tmp.toPath(), kept.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        File(archiveDir(), "$id-${run.code}-handoff.md").writeText(handoff)
        val entry = ArchivedRun(id, run.code, run.name, tasks.size, clock())
        s.copy(runs = s.runs - run, tasks = s.tasks - tasks.toSet(), archived = s.archived.filter { it.id != id } + entry) to entry
    }

    fun restoreRun(id: String): Run = change { s ->
        val entry = s.archived.find { it.id == id || it.code.equals(id, true) } ?: throw Problem(404, "No run '$id' was put away")
        val kept = File(archiveDir(), "${entry.id}.json")
        if (!kept.isFile) throw Problem(500, "The file of ${entry.code} is missing: ${kept.path}")
        val back = boardJson.decodeFromString(RunFile.serializer(), kept.readText())
        if (s.runs.any { it.id == back.run.id }) throw Problem(409, "Run ${back.run.id} is on the board already")
        if (s.runs.any { it.code == back.run.code }) throw Problem(409, "Another run uses the code ${back.run.code} now. Give that one a different code first")
        s.copy(runs = s.runs + back.run, tasks = s.tasks + back.tasks, archived = s.archived - entry).also { kept.renameTo(File(kept.path + ".restored")) } to back.run
    }

    /** Pulls the cord: nothing new starts in this run until a person lets it go on. Running tasks are told, not killed. */
    fun stopRun(id: String, stop: StopRun): Run = change { s ->
        val old = run(s, id)
        if (stop.reason.isBlank()) throw Problem(400, "Say why in 'reason': what is wrong and what you saw")
        if (old.stopped.isNotEmpty()) throw Problem(409, "The run is already stopped: ${old.stopped}")
        val new = old.copy(stopped = stop.reason.trim().take(1000), stoppedBy = stop.by.trim().take(80), stoppedAt = clock())
        s.copy(runs = s.runs.map { if (it.id == id) new else it }) to new
    }

    /**
     * Pulls the cord on everything: every run with work still open is stopped, with the same reason.
     * With hard, every agent's terminal is also interrupted (Escape) and told to stop there. Work is interrupted, never undone.
     */
    fun stopAll(stop: StopAll): StoppedAll {
        if (stop.reason.isBlank()) throw Problem(400, "Say why in 'reason': what is wrong and what you saw")
        val reason = EVERYTHING + stop.reason.trim().take(1000)
        val by = stop.by.trim().take(80)
        val runs = change { s ->
            val open = s.tasks.filter { it.status == Status.Running || it.status == Status.Queued || it.status == Status.Review }.map { it.runId }.toSet()
            val hit = s.runs.filter { it.stopped.isEmpty() && !it.example && it.id in open }.map { it.id }.toSet()
            val at = clock()
            s.copy(runs = s.runs.map { if (it.id in hit) it.copy(stopped = reason, stoppedBy = by, stoppedAt = at) else it }) to s.runs.filter { it.id in hit }.map { it.code }.sorted()
        }
        if (!stop.hard) return StoppedAll(runs)
        val line = "From the board: $reason${if (by.isEmpty()) "" else " (stopped by $by)"}. Stop here: start nothing new, leave things as they are, and wait until the user says to go on."
        val done = mutableListOf<String>()
        val missed = mutableListOf<String>()
        for (se in read().sessions.filter { !it.ended && it.parent.isEmpty() && it.rex.isNotEmpty() }.sortedBy { it.id }) {
            try { Rex.interrupt(se, line); done += se.id } catch (e: Problem) { missed += se.id }
        }
        return StoppedAll(runs, done, missed)
    }

    /** Lets go on what [stopAll] stopped. A run somebody stopped by itself stays stopped. */
    fun resumeAll(): StoppedAll = change { s ->
        val hit = s.runs.filter { it.stopped.startsWith(EVERYTHING) }.map { it.id }.toSet()
        s.copy(runs = s.runs.map { if (it.id in hit) it.copy(stopped = "", stoppedBy = "", stoppedAt = null) else it }) to StoppedAll(s.runs.filter { it.id in hit }.map { it.code }.sorted())
    }

    fun resumeRun(id: String): Run = change { s ->
        val new = run(s, id).copy(stopped = "", stoppedBy = "", stoppedAt = null)
        s.copy(runs = s.runs.map { if (it.id == id) new else it }) to new
    }

    /** Times on the board are shown to the minute, so a new minute is a change too. */
    private fun version(now: Long, apis: List<ApiStatus>) = "$born.$changes.${now / 60_000}.${apis.map { it.ok }.hashCode()}"

    /** The whole board, or null when [since] is still what it looks like. */
    fun boardSince(since: String?, apis: List<ApiStatus>): Board? = if (since != null && since == version(clock(), apis)) null else board(apis)

    private val transcripts = File(System.getProperty("user.home"), ".claude/projects").absolutePath + File.separator

    /** Only a session's own record under Claude Code's folder is ever looked at, whatever a report claims. */
    private fun record(se: Session) = se.transcript.takeIf { it.startsWith(transcripts) && it.endsWith(".jsonl") && ".." !in it }?.let(::File)

    /** Every session that is still there, the busiest first, each followed by its helpers that are at work. This is the list to reach an agent from. */
    fun allAgents(): List<AgentView> {
        // A session that was killed or crashed never says goodbye. Its process is gone, so it is closed here, and its helpers with it.
        val gone = read().sessions.filter { it.parent.isEmpty() && !it.ended && it.pid > 0 && !Rex.claudeIn(it.pid) }.map { it.id }.toSet()
        if (gone.isNotEmpty()) change { st -> st.copy(sessions = st.sessions.map { if (it.id in gone || it.parent in gone) it.copy(ended = true) else it }, notes = st.notes.filterNot { it.session in gone && it.deliveredAt == null }) to Unit }
        val s = read()
        val now = clock()
        val open = s.tasks.filter { it.status == Status.Running || it.status == Status.Review || it.status == Status.Queued }.map { it.id }.toSet()
        val held = leases().groupBy({ it.holder }, { it.path })
        fun view(se: Session): AgentView {
            // Without a folder there is only the name of its record's folder, which is the path with dashes for slashes.
            val folder = se.cwd.trimEnd('/').substringAfterLast('/').ifEmpty { se.project.substringAfterLast("-git-").substringAfterLast("-Users-").takeLast(40) }
            return AgentView(viewSession(se, now, open), se.parent.isNotEmpty(), se.parent, se.brief, se.transcript, se.calls, se.startedAt, se.activeAt,
                s.notes.filter { it.session == se.id }.takeLast(5), folder, se.tasks.keys.filter { it in open }.sorted().take(12), held[se.id].orEmpty().take(20))
        }
        val mains = s.sessions.filter { it.parent.isEmpty() && !it.ended }.map(::view).filter { it.session.idleMin < 48 * 60 }.sortedBy { it.session.idleMin }
        return mains.flatMap { m ->
            listOf(m) + s.sessions.filter { it.parent == m.session.id && !it.ended }.map(::view).filter { it.session.state == SessionState.Working }.sortedBy { it.session.idleMin }.take(8)
        }.take(80)
    }

    /** Who worked on a task: the session that reports on it, then the helpers whose job names it, the latest first. */
    fun agents(taskId: String): List<AgentView> {
        val s = read()
        task(s, taskId)
        val now = clock()
        val main = owners(s)[taskId]
        return s.sessions.filter { it.id == main || (it.parent.isNotEmpty() && (taskId in it.named || taskId in it.tasks)) }
            .sortedWith(compareBy<Session> { it.id != main }.thenByDescending { it.activeAt }).take(30)
            .map { se -> AgentView(viewSession(se, now, emptySet()), se.parent.isNotEmpty(), se.parent, se.brief, se.transcript, se.calls, se.startedAt, se.activeAt, s.notes.filter { it.session == se.id }.takeLast(10)) }
    }

    /**
     * After half an hour of silence on a running task the board looks for somebody who can still carry on with it.
     * A live main session can: it is reminded, and written to when its helper stops. When there is nobody, this says why.
     */
    private fun stranded(v: TaskView, s: State, views: Map<String, SessionView>): String {
        val quiet = v.quietMin ?: return ""
        if (v.task.status != Status.Running || quiet < CHECK_AFTER_MIN) return ""
        val main = v.session
        if (main != null) return if (main.state == SessionState.Ended) "Its session closed while the task was still running" else ""
        val helpers = s.sessions.filter { it.parent.isNotEmpty() && v.task.id in it.named }
        if (helpers.isEmpty()) return "No agent is known for it, and nothing was reported for ${quiet / 60} h ${quiet % 60} min"
        if (helpers.any { views[it.id]?.state != SessionState.Ended }) return ""
        val parents = helpers.mapNotNull { h -> s.sessions.find { it.id == h.parent } }
        return if (parents.any { !it.ended }) "" else "Its helper stopped without finishing it, and the session that started the helper is gone too"
    }

    /** Leaves a message for a session. Only a main session can get one: a helper never pauses to listen. */
    fun addNote(sessionId: String, n: NewNote): Note = change { s ->
        val se = s.sessions.find { it.id == sessionId } ?: throw Problem(404, "No session '$sessionId'")
        if (se.parent.isNotEmpty()) throw Problem(409, "A helper can't be written to. Write to the session that started it")
        if (se.ended) throw Problem(409, "This session has closed, so nobody would read it")
        if (n.text.isBlank() || n.text.length > 4000) throw Problem(400, "Write 1 to 4000 characters")
        val note = Note(s.nextNote, sessionId, n.text.trim(), clock(), n.task)
        // Delivered ones are kept for a while so the person sees they arrived.
        s.copy(nextNote = s.nextNote + 1, notes = (s.notes.filter { (it.deliveredAt ?: Long.MAX_VALUE) > clock() - 7L * 24 * 3_600_000 } + note).takeLast(500)) to note
    }

    fun session(id: String) = read().sessions.find { it.id == id } ?: throw Problem(404, "No session '$id'")

    /** Types the person's words into the session's own terminal, now. Kept as a note so the page shows what was said and when. */
    fun typeTo(sessionId: String, n: NewNote): Note {
        val se = session(sessionId)
        if (se.parent.isNotEmpty()) throw Problem(409, "A helper has no terminal. Write to the session that started it")
        if (n.text.isBlank() || n.text.length > 4000) throw Problem(400, "Write 1 to 4000 characters")
        Rex.say(se, n.text)
        return change { s ->
            val note = Note(s.nextNote, sessionId, n.text.trim(), clock(), n.task, clock(), typed = true)
            s.copy(nextNote = s.nextNote + 1, notes = (s.notes + note).takeLast(500)) to note
        }
    }

    /** Shows a session in the terminal app: its own pane, or for a helper a new tab that follows its record. */
    fun openInRex(sessionId: String) {
        val se = session(sessionId)
        if (se.parent.isEmpty()) return Rex.show(se)
        val file = record(se)?.takeIf { it.isFile } ?: throw Problem(404, "The record of this helper is not on this computer")
        val watcher = File(file().absoluteFile.parentFile.parentFile, "hooks/watch.py")
        if (!watcher.isFile) throw Problem(500, "hooks/watch.py is missing beside the board's data")
        Rex.follow("helper " + sessionId.substringAfterLast('.').removePrefix("agent-").take(8), watcher, file)
    }

    private fun file() = file

    /** Hands a session what is waiting for it, once. */
    fun takeNotes(sessionId: String): List<Note> {
        if (read().notes.none { it.session == sessionId && it.deliveredAt == null }) return emptyList()
        return change { s ->
            val mine = s.notes.filter { it.session == sessionId && it.deliveredAt == null }
            s.copy(notes = s.notes.map { if (it in mine) it.copy(deliveredAt = clock()) else it }) to mine
        }
    }

    /** The last things a session said and did, read from the end of its record. Never what its tools answered, which can be anything. */
    fun tail(sessionId: String): String {
        val se = read().sessions.find { it.id == sessionId } ?: throw Problem(404, "No session '$sessionId'")
        val file = record(se)?.takeIf { it.isFile } ?: throw Problem(404, "The record of this session is not on this computer")
        val text = java.io.RandomAccessFile(file, "r").use { f ->
            val from = maxOf(0L, f.length() - 400_000)
            f.seek(from)
            ByteArray((f.length() - from).toInt()).also { f.readFully(it) }.decodeToString().let { if (from > 0) it.substringAfter('\n') else it }
        }
        val said = mutableListOf<String>()
        for (line in text.lineSequence()) {
            val o = try { boardJson.parseToJsonElement(line) as? kotlinx.serialization.json.JsonObject } catch (e: Exception) { null } ?: continue
            if ((o["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content != "assistant") continue
            val at = (o["timestamp"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.substringAfter('T')?.take(5) ?: ""
            val blocks = ((o["message"] as? kotlinx.serialization.json.JsonObject)?.get("content") as? kotlinx.serialization.json.JsonArray) ?: continue
            for (b in blocks) {
                val block = b as? kotlinx.serialization.json.JsonObject ?: continue
                fun str(o: kotlinx.serialization.json.JsonObject?, key: String) = (o?.get(key) as? kotlinx.serialization.json.JsonPrimitive)?.content
                when (str(block, "type")) {
                    "text" -> str(block, "text")?.trim()?.takeIf { it.isNotEmpty() }?.let { said += "$at UTC  said: ${it.take(700)}${if (it.length > 700) "…" else ""}" }
                    "tool_use" -> {
                        val input = block["input"] as? kotlinx.serialization.json.JsonObject
                        val what = str(input, "description") ?: str(input, "file_path") ?: str(input, "pattern") ?: str(input, "command") ?: ""
                        said += "$at UTC  did: ${str(block, "name")} ${what.replace('\n', ' ').take(160)}"
                    }
                }
            }
        }
        return said.takeLast(25).joinToString("\n\n").ifEmpty { "Nothing said or done yet." }
    }

    private fun viewSession(se: Session, now: Long, open: Set<String>): SessionView {
        // The session's own record on this computer shows work between two reports.
        val file = record(se)
        // An orchestrator's own record stands still while its helpers work. Theirs lie in a folder beside it.
        val helpers = file?.let { File(it.path.removeSuffix(".jsonl"), "subagents").listFiles { f -> f.name.endsWith(".jsonl") } }?.map { it.lastModified() }.orEmpty()
        val active = maxOf(se.activeAt, file?.lastModified() ?: 0, helpers.maxOrNull() ?: 0)
        val idle = ((now - active) / 60_000).toInt().coerceAtLeast(0)
        val costs = se.uses.map(::costOf)
        return SessionView(
            se.id, if (se.ended) SessionState.Ended else if (idle < QUIET_AFTER_MIN) SessionState.Working else SessionState.Idle, idle, se.contextTokens, se.baseTokens,
            se.uses.sumOf { it.inputTokens + it.cacheReadTokens + it.cacheWriteTokens + it.cacheWrite1hTokens }, se.uses.sumOf { it.outputTokens },
            costs.filterNotNull().takeIf { it.isNotEmpty() }?.sum(), null in costs, se.tasks.keys.count { it in open },
            helpers.count { now - it < QUIET_AFTER_MIN * 60_000L }, se.rex.isNotEmpty() && se.parent.isEmpty() && !se.ended, se.mail, se.repo, se.branch,
        )
    }

    /** Replaces what is known about one session. Sessions nobody heard from in a month are forgotten. */
    fun putSession(id: String, se: Session): Session = change { s ->
        if (!id.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,80}"))) throw Problem(400, "Bad session id '$id'")
        if (se.uses.size > 20 || se.tasks.size > 2000) throw Problem(400, "At most 20 models and 2000 tasks in one session")
        if (se.uses.any { u -> listOf(u.inputTokens, u.outputTokens, u.cacheReadTokens, u.cacheWriteTokens, u.cacheWrite1hTokens).any { it < 0 } } || se.contextTokens < 0)
            throw Problem(400, "Token counts can't be negative")
        val known = s.tasks.map { it.id }.toSet()
        val codes = s.runs.associate { it.code.uppercase() to it.id }
        // Agents may have said MC-T19 for r1-t19.
        fun real(task: String) = if (task in known) task else codes[task.substringBefore('-').uppercase()]?.let { "$it-${task.substringAfter('-')}" } ?: task
        if (se.named.size > 50) throw Problem(400, "At most 50 named tasks")
        if (se.rex.isNotEmpty() && !se.rex.matches(Regex("block:[0-9a-f-]{36}"))) throw Problem(400, "rex is a block id")
        val new = se.copy(id = id, reportedAt = clock(), cwd = se.cwd.take(500), mail = se.mail.take(120), repo = se.repo.take(80), branch = se.branch.take(120), brief = se.brief.take(4000), named = se.named.map(::real).distinct(), activeAt = se.activeAt.takeIf { it > 0 } ?: clock(), tasks = se.tasks.entries.groupBy({ real(it.key) }, { it.value }).mapValues { it.value.max() })
        val keep = clock() - 30L * 24 * 3_600_000
        // A helper that stops with its task still running is the first thing to try to mend: its parent is told, once.
        val before = s.sessions.find { it.id == id }
        val parent = s.sessions.find { it.id == new.parent && !it.ended }
        // Only for a helper that stopped just now: old ones would bury the session in news about the past.
        val left = if (new.ended && before?.ended != true && parent != null && new.activeAt > clock() - 3_600_000) s.tasks.filter { it.id in new.named && it.status == Status.Running } else emptyList()
        val notes = left.mapIndexed { i, t ->
            Note(s.nextNote + i, parent!!.id, "From the board, not from the user: your helper ${id.substringAfterLast('.')} has stopped, and task ${t.id} (${t.title.take(80)}) is still marked running. " +
                "Take it over, start another helper for it, or set it to done, review or queued.", clock(), t.id)
        }
        s.copy(sessions = s.sessions.filter { it.id != id && it.activeAt > keep } + new, notes = s.notes + notes, nextNote = s.nextNote + notes.size) to new
    }

    // ---- files being changed. Kept in memory only: a lease lasts minutes, and writing each one down would make every page load the board again.
    private val leases = mutableListOf<Lease>()

    private fun overlap(a: String, b: String) = a == b || (a.endsWith("/") && b.startsWith(a)) || (b.endsWith("/") && a.startsWith(b))

    /** The leases that still count: not run out, and not held by a session that has closed. */
    fun leases(): List<Lease> = synchronized(leases) {
        val now = clock()
        val closed = read().sessions.filter { it.ended }.map { it.id }.toSet()
        leases.removeAll { it.until <= now || it.holder in closed }
        leases.toList()
    }

    /**
     * Gives [n].holder every path asked for, or none of them. A path somebody else holds, or a folder around it, or a file inside it, refuses the lot:
     * taking half would leave two sessions each waiting for the other's half.
     */
    fun lease(n: NewLease): List<Lease> = synchronized(leases) {
        if (!n.holder.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.@/-]{0,120}"))) throw Problem(400, "Bad holder '${n.holder}'")
        if (n.paths.isEmpty() || n.paths.size > 50) throw Problem(400, "Give 1 to 50 paths")
        if (n.minutes !in 1..240) throw Problem(400, "minutes must be 1 to 240")
        val paths = n.paths.map { it.trim() }.distinct()
        paths.firstOrNull { !it.startsWith("/") || it.length > 500 || it == "/" || "/../" in "$it/" || it.any { c -> c.isISOControl() } }?.let { throw Problem(400, "Bad path '$it': give the full path of a file, or of a folder with / at its end") }
        val live = leases()
        val now = clock()
        paths.forEach { p ->
            live.firstOrNull { it.holder != n.holder && overlap(it.path, p) }?.let { other ->
                val left = ((other.until - now) / 60_000 + 1).coerceAtLeast(1)
                throw Problem(409, "${other.path} is being changed by ${other.name.ifEmpty { other.holder.take(8) }}" + (if (other.task.isNotEmpty()) " for task ${other.task}" else "") +
                    ". Its lease runs out in $left min unless it changes the file again. Work on something else, or agree with it by mail (post)")
            }
        }
        if (live.count { it.holder == n.holder && it.path !in paths } + paths.size > 200) throw Problem(409, "One session holds at most 200 files. Release some")
        val name = n.name.take(80).ifEmpty { read().sessions.find { it.id == n.holder }?.mail.orEmpty() }
        val mine = paths.map { p -> Lease(p, n.holder, name, n.task.take(80), live.find { it.holder == n.holder && it.path == p }?.since ?: now, now + n.minutes * 60_000L) }
        leases.removeAll { it.holder == n.holder && it.path in paths }
        leases += mine
        mine
    }

    /** Gives files back before their time: the paths named, or all of the holder's when none is named. */
    fun release(r: Release): Int = synchronized(leases) {
        val before = leases.size
        leases.removeAll { it.holder == r.holder && (r.paths.isEmpty() || it.path in r.paths) }
        before - leases.size
    }

    /** A small job goes into a run of its own that is always there, so it needs no planning: a title is enough. */
    fun addJob(j: NewJob): Task {
        if (j.title.isBlank() || j.title.length > 200) throw Problem(400, "A job needs a title of at most 200 characters")
        val s = read()
        val run = s.runs.find { it.code == JOBS } ?: addRun(NewRun("Small jobs", "One-line jobs that need no plan. Any agent with nothing else to do may take one.", maxParallel = 5, code = JOBS))
        val taken = read().tasks.filter { it.runId == run.id }.map { it.key }.toSet()
        val key = generateSequence(taken.size + 1) { it + 1 }.map { "j$it" }.first { it !in taken }
        val api = s.apis.firstOrNull { it.id == "claude-code" } ?: s.apis.first()
        return addTasks(run.id, listOf(NewTask(key, j.title.trim(), j.info.take(4000), listOf(api.id), priority = j.priority))).first()
    }

    fun addRun(r: NewRun, example: Boolean = false): Run = change { s ->
        if (r.name.isBlank()) throw Problem(400, "A run needs a name")
        if (r.maxParallel !in 1..100) throw Problem(400, "maxParallel must be 1 to 100")
        amount(r.budgetUsd, "budgetUsd")
        val run = Run("r${s.nextRun}", r.name.trim(), r.goal.trim(), r.budgetUsd, r.maxParallel, clock(), example, r.code?.let { checkCode(it, s.runs) } ?: runCode(r.name, s.runs.map { it.code }), notDoing = r.notDoing.trim())
        s.copy(nextRun = s.nextRun + 1, runs = s.runs + run) to run
    }

    private fun imageDir(taskId: String) = File(file.absoluteFile.parentFile, "images/$taskId")

    fun addImage(id: String, name: String, bytes: ByteArray): Task {
        if (!name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,60}\\.(png|jpg|jpeg|webp)"))) throw Problem(400, "Name images like home.png (png, jpg or webp)")
        if (bytes.isEmpty() || bytes.size > 10_000_000) throw Problem(400, "Images must be under 10 MB")
        return change { s ->
            val t = task(s, id)
            if (name !in t.images && t.images.size >= 20) throw Problem(400, "A task can have at most 20 images")
            imageDir(id).mkdirs()
            File(imageDir(id), name).writeBytes(bytes)
            replace(s, t.copy(images = (t.images - name) + name, updatedAt = clock()))
        }
    }

    /** Only names recorded on the task are served, so a request can't reach any other file. */
    fun image(id: String, name: String): File {
        if (name !in task(read(), id).images) throw Problem(404, "No image '$name'")
        return File(imageDir(id), name)
    }

    /** Only files an agent listed on the task can be reached, by position. */
    fun listedFile(id: String, index: Int?): Pair<TaskFile, File> {
        val f = index?.let { task(read(), id).files.getOrNull(it) } ?: throw Problem(404, "No such file on this task")
        return f to fullPath(f.path)
    }

    /** A run's documents can be reached the same way, by position. */
    fun listedDoc(runId: String, index: Int?): Pair<RunDoc, File> {
        val d = index?.let { run(read(), runId).docs.getOrNull(it) } ?: throw Problem(404, "No such document on this run")
        return d to fullPath(d.path)
    }

    private fun fullPath(path: String) = File(if (path.startsWith("~/")) System.getProperty("user.home") + path.drop(1) else path)

    fun viewFile(id: String, index: Int?): FileView = textOf(listedFile(id, index).second)

    fun textOf(f: File): FileView {
        if (holdsSecrets(f)) return FileView(problem = "The board doesn't show keys, passwords or sign-in records")
        if (f.isDirectory) return FileView(problem = "This is a folder")
        if (!f.isFile) return FileView(problem = "This file doesn't exist")
        if (f.length() > 5_000_000) return FileView(problem = "Too big to show here")
        val text = try { f.readText() } catch (e: java.io.IOException) { return FileView(problem = "The board can't read this file") }
        if ('\u0000' in text) return FileView(problem = "Not a text file")
        val lines = text.lines()
        val (diff, note) = gitChanges(f)
        return FileView(lines.take(8000).joinToString("\n") { it.take(4000) }, lines.size > 8000, diff = diff, diffNote = note)
    }

    fun deleteRun(id: String) = change { s ->
        run(s, id)
        s.tasks.filter { it.runId == id }.forEach { imageDir(it.id).deleteRecursively() }
        s.copy(runs = s.runs.filter { it.id != id }, tasks = s.tasks.filter { it.runId != id }) to Unit
    }

    fun addTasks(runId: String, new: List<NewTask>): List<Task> = change { s ->
        run(s, runId)
        if (new.isEmpty()) throw Problem(400, "No tasks given")
        val existing = s.tasks.filter { it.runId == runId }
        val added = new.map { n ->
            if (!n.key.matches(Regex("[A-Za-z0-9][A-Za-z0-9-]{0,40}"))) throw Problem(400, "Bad key '${n.key}': use letters, numbers and dashes")
            if (n.title.isBlank()) throw Problem(400, "Task '${n.key}' needs a title")
            if (n.needs.isEmpty()) throw Problem(400, "Task '${n.key}' needs at least one API in 'needs'")
            amount(n.estimateMin, "estimateMin")
            Task("$runId-${n.key}", runId, n.key, n.title.trim(), n.info, n.agent, n.model, n.needs.distinct(), n.deps.distinct(),
                estimateMin = n.estimateMin, updatedAt = clock(), priority = n.priority, area = checkArea(n.area), reviews = n.reviews.trim())
        }
        val all = existing + added
        added.firstOrNull { r -> r.reviews.isNotEmpty() && (r.reviews == r.key || all.none { it.key == r.reviews }) }
            ?.let { throw Problem(400, "Task '${it.key}' reviews '${it.reviews}', which is not another task in this run") }
        all.groupBy { it.key }.entries.firstOrNull { it.value.size > 1 }?.let { throw Problem(409, "Task key '${it.key}' is used twice") }
        graphProblem(all)?.let { throw Problem(400, it) }
        s.copy(tasks = s.tasks + added) to added
    }

    /** Checking and starting happen under one lock, so two agents can't take the same task. */
    fun claim(id: String, c: Claim, apis: List<ApiStatus>): Task =
        patch(id, TaskPatch(status = Status.Running, agent = c.agent.ifBlank { null }, model = c.model.ifBlank { null }), apis, claiming = true)

    fun patch(id: String, p: TaskPatch, apis: List<ApiStatus>, claiming: Boolean = false): Task = change { s ->
        val now = clock()
        val old = task(s, id)
        val (status, progress) = p
        val line = p.log
        if (progress != null && progress !in 0..100) throw Problem(400, "progress must be 0 to 100")
        amount(p.etaMin, "etaMin"); amount(p.estimateMin, "estimateMin")
        var t = old.copy(
            info = p.info ?: old.info, agent = p.agent ?: old.agent, model = p.model ?: old.model,
            estimateMin = p.estimateMin ?: old.estimateMin, priority = p.priority ?: old.priority,
            area = p.area?.let(::checkArea) ?: old.area, title = p.title?.trim()?.ifEmpty { throw Problem(400, "A task needs a title") } ?: old.title,
            // Changing only where it belongs isn't a sign of life from the agent.
            updatedAt = if (p == TaskPatch(priority = p.priority, area = p.area, title = p.title)) old.updatedAt else now,
            ask = p.ask ?: old.ask, result = p.result ?: old.result, links = p.links ?: old.links,
            files = p.files ?: old.files, options = p.options ?: old.options,
        )
        if (t.result.length > 200_000) throw Problem(400, "result can be at most 200,000 characters")
        t.links.firstOrNull { !it.url.startsWith("https://") && !it.url.startsWith("http://") }
            ?.let { throw Problem(400, "Links must start with http:// or https://. Put file contents in 'result' instead") }
        if (t.files.size > 50 || t.options.size > 6) throw Problem(400, "At most 50 files and 6 options")
        t.files.firstOrNull { !it.path.startsWith("/") && !it.path.startsWith("~/") }?.let { throw Problem(400, "Use the full file path, not '${it.path}'") }
        if (status == Status.Review && t.ask.isBlank())
            throw Problem(400, "Say what you need from the person in 'ask', and put the work they should check in 'files', 'result', 'links' or images")
        if (claiming && old.status != Status.Queued) throw Problem(409, "Task is already ${old.status.name.lowercase()}")
        if (status != null && status != old.status) {
            t = when (status) {
                Status.Running -> {
                    s.runs.find { it.id == old.runId }?.stopped?.takeIf { it.isNotEmpty() }?.let { throw Problem(409, "The run is stopped, so nothing starts: $it. The user lets it go on") }
                    // A check by whoever did the work finds what they already saw. The board knows agents by the name they claim with.
                    if (old.status == Status.Queued && old.reviews.isNotEmpty()) s.tasks.find { it.runId == old.runId && it.key == old.reviews }?.let { work ->
                        if (t.agent.isBlank()) throw Problem(400, "Claim a review with the reviewing agent's own name in \"agent\"")
                        if (t.agent.equals(work.agent, true)) throw Problem(409, "'${t.agent}' did the work in ${work.key}, so somebody else has to review it: start a fresh agent with another name")
                    }
                    if (old.status == Status.Queued) {
                        val r = readiness(old, s.tasks.filter { it.runId == old.runId }.associateBy { it.key }, apis.associateBy { it.def.id })
                        if (r.state != Ready.Ready) throw Problem(409, "Not buildable yet. ${r.reason}")
                    } else if (old.status != Status.Review) throw Problem(409, "Set the task back to queued first")
                    t.copy(startedAt = old.startedAt ?: now, finishedAt = null)
                }
                Status.Queued -> t.copy(progress = 0, progressAt = null, startedAt = null, finishedAt = null, etaMin = null, etaAt = null)
                Status.Done -> {
                    // Done is a claim until the work is there to look at. A person may say so without it, and so may their yes to a review.
                    val shown = t.result.isNotBlank() || t.files.isNotEmpty() || t.links.isNotEmpty() || t.images.isNotEmpty()
                    if (!shown && old.status != Status.Review && line?.startsWith("You:") != true)
                        throw Problem(400, "Attach the work before done: send \"result\" (what changed and how it was tested), \"files\" or \"links\" in the same request, or upload a picture first")
                    t.copy(progress = 100, finishedAt = now, startedAt = old.startedAt ?: now)
                }
                Status.Failed, Status.Cancelled -> t.copy(finishedAt = now)
                Status.Review -> t
            }.copy(status = status, ask = if (status == Status.Review) t.ask else "", options = if (status == Status.Review) t.options else emptyList())
        }
        // A question belongs to review. Sent with any other status it would sit on the task where nobody is asked it.
        if (t.status != Status.Review) t = t.copy(ask = "", options = emptyList())
        if (progress != null && t.status != Status.Done) t = t.copy(progress = progress, progressAt = now)
        if (p.etaMin != null) t = t.copy(etaMin = p.etaMin, etaAt = now)
        if (!line.isNullOrBlank()) t = t.copy(log = (t.log + LogLine(now, line.take(2000))).takeLast(100))
        replace(s, t)
    }

    fun usage(id: String, u: Usage): Task = change { s ->
        val old = task(s, id)
        if (listOf(u.inputTokens, u.outputTokens, u.cacheReadTokens, u.cacheWriteTokens, u.cacheWrite1hTokens).any { it < 0 }) throw Problem(400, "Token counts can't be negative")
        amount(u.costUsd, "costUsd")
        val cost = costOf(u.copy(model = u.model.ifBlank { old.model }))
        replace(s, old.copy(
            inputTokens = old.inputTokens + u.inputTokens, outputTokens = old.outputTokens + u.outputTokens,
            cacheReadTokens = old.cacheReadTokens + u.cacheReadTokens, cacheWriteTokens = old.cacheWriteTokens + u.cacheWriteTokens,
            cacheWrite1hTokens = old.cacheWrite1hTokens + u.cacheWrite1hTokens,
            costUsd = if (cost == null) old.costUsd else (old.costUsd ?: 0.0) + cost,
            costIncomplete = old.costIncomplete || cost == null, updatedAt = clock(),
        ))
    }

    fun putApi(a: ApiDef) = change { s ->
        if (!a.id.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,60}"))) throw Problem(400, "Bad API id '${a.id}'")
        if (a.kind != ApiKind.Manual && a.target.isBlank()) throw Problem(400, "This kind of API needs a target")
        s.copy(apis = s.apis.filter { it.id != a.id } + a) to Unit
    }

    fun deleteApi(id: String) = change { s ->
        if (s.apis.none { it.id == id }) throw Problem(404, "No API '$id'")
        s.copy(apis = s.apis.filter { it.id != id }) to Unit
    }

    /** A made-up run, so the board can be seen working before an orchestrator uses it. */
    fun addExample(): Run {
        val run = addRun(NewRun("Example: weather app", "Build a small weather app with a forecast screen and tests. Sample data, no agents are running.", 5.0, 3), true)
        val m = 60_000L
        val now = clock()
        fun t(key: String, title: String, info: String, need: String, model: String, est: Double, vararg deps: String) =
            Task("${run.id}-$key", run.id, key, title, info, "", model, listOf(need), deps.toList(), estimateMin = est, updatedAt = now)
        val list = listOf(
            t("research", "Compare weather data sources", "Need free hourly forecasts. Compare limits, coverage and licence terms.", "claude-code", "claude-sonnet-5-6", 8.0)
                .copy(status = Status.Done, progress = 100, agent = "researcher", startedAt = now - 31 * m, finishedAt = now - 24 * m, inputTokens = 84_000, outputTokens = 9_200, costUsd = 0.26,
                    log = listOf(LogLine(now - 31 * m, "Started"), LogLine(now - 24 * m, "Picked Open-Meteo"))),
            t("models", "Data models and client", "Kotlin client for the forecast endpoint, with caching.", "claude-code", "claude-opus-5-6", 15.0, "research")
                .copy(status = Status.Running, progress = 70, agent = "backend", startedAt = now - 14 * m, progressAt = now, inputTokens = 210_000, outputTokens = 31_000, costUsd = 1.46,
                    log = listOf(LogLine(now - 14 * m, "Started"), LogLine(now - 2 * m, "Client works, adding the cache"))),
            t("design", "Forecast screen design", "One screen: now, next 24 hours, next 7 days.", "claude-code", "claude-opus-5-6", 12.0, "research")
                .copy(status = Status.Review, progress = 90, agent = "designer", startedAt = now - 22 * m, inputTokens = 96_000, outputTokens = 18_000, costUsd = 0.74,
                    log = listOf(LogLine(now - 3 * m, "Two layouts ready")),
                    options = listOf("A", "B"),
                    ask = "Which layout do you want, A or B? I'd pick A because it shows rain sooner.",
                    result = "Layout A: big temperature on top, hourly strip under it, then the week.\nLayout B: the week first, tap a day for its hours."),
            t("copy", "Write the store listing", "Short and long description from the README.", "ollama", "gpt-oss:20b", 6.0, "research"),
            t("screen", "Build the forecast screen", "Use the approved layout and the client from the models task.", "claude-code", "claude-opus-5-6", 25.0, "models", "design"),
            t("tests", "UI and client tests", "Cover offline, slow network and bad data.", "claude-code", "claude-sonnet-5-6", 14.0, "screen"),
            t("maps", "Rain radar layer", "Animated radar tiles over the map.", "maps-api", "claude-opus-5-6", 20.0, "models"),
        )
        change { s -> s.copy(tasks = s.tasks + list) to Unit }
        return run
    }

    private fun replace(s: State, t: Task) = s.copy(tasks = s.tasks.map { if (it.id == t.id) t else it }) to t
    private fun run(s: State, id: String) = s.runs.find { it.id == id } ?: throw Problem(404, "No run '$id'")
    private fun task(s: State, id: String) = s.tasks.find { it.id == id } ?: throw Problem(404, "No task '$id'")
    private fun checkArea(a: String) = a.trim().also { if (it.length > 24) throw Problem(400, "An area is a short name like Android, at most 24 characters") }
    private fun amount(v: Double?, name: String) { if (v != null && (v < 0 || !v.isFinite())) throw Problem(400, "$name can't be negative") }
}

private val SECRET_FOLDERS = listOf(".ssh", ".gnupg", ".aws", ".azure", ".kube", ".docker", ".password-store", ".config/gh", ".config/gcloud", ".config/op",
    "Library/Keychains", "Library/Cookies", "Library/Application Support/com.apple.TCC")
private val SECRET_NAMES = setOf(".netrc", ".npmrc", ".pypirc", ".git-credentials", ".claude.json", "credentials", "credentials.json", ".credentials.json",
    "remote.auth.json", "remote.token", "push.topic", "id_rsa", "id_dsa", "id_ecdsa", "id_ed25519", "id_ed25519_sk", "id_ecdsa_sk")
private val SECRET_ENDINGS = listOf(".pem", ".key", ".p12", ".pfx", ".keychain", ".keychain-db", ".kdbx", ".jks", ".keystore")

/**
 * True for a file that is a key, a password store or a sign-in record. Any path can be listed on a task, so these are never shown,
 * whoever asks. The real place is judged, so a link to such a file is no way round.
 */
internal fun holdsSecrets(file: File): Boolean {
    val real = try { file.canonicalFile } catch (e: java.io.IOException) { return true }
    val home = File(System.getProperty("user.home")).let { try { it.canonicalPath } catch (e: java.io.IOException) { it.absolutePath } }
    val path = real.path.lowercase()
    val name = real.name.lowercase()
    return SECRET_FOLDERS.any { (home + "/" + it).lowercase().let { folder -> path == folder || path.startsWith("$folder/") } } ||
        name in SECRET_NAMES || name == ".env" || name.startsWith(".env.") || SECRET_ENDINGS.any { name.endsWith(it) }
}

/** What changed in [file] since the last commit, or a note saying why there is nothing to show. */
private fun gitChanges(file: File): Pair<String?, String> {
    // These switches stop a repository's own settings from running other programs.
    fun git(vararg args: String): Pair<Int, String> {
        val p = ProcessBuilder("git", "-c", "core.fsmonitor=false", "-C", file.absoluteFile.parent, *args)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val out = p.inputStream.bufferedReader().readText()
        return p.waitFor() to out
    }
    return try {
        if (git("rev-parse", "--is-inside-work-tree").first != 0) return null to "This file isn't in a Git repository, so there are no changes to compare."
        if (git("ls-files", "--error-unmatch", "--", file.name).first != 0) return null to "This is a new file that Git isn't tracking yet."
        val (code, out) = git("diff", "--no-ext-diff", "--no-textconv", "--no-color", "HEAD", "--", file.name)
        if (code != 0) null to "Git couldn't compare this file."
        else if (out.isBlank()) null to "No changes since the last commit."
        else out.take(1_000_000) to ""
    } catch (e: java.io.IOException) {
        null to "Git isn't available."
    }
}

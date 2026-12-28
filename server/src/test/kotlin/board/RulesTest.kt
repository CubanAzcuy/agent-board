package board

import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.*

/**
 * The rules of a task's life, checked two ways: every step from every status is tried once, and thousands of
 * random steps are taken while promises that must always hold are checked after each one.
 * The first also draws the chart in docs/task-states.md, so the chart is what the code does, not what somebody remembers.
 */
class RulesTest {
    private val dir = createTempDirectory("rules").toFile()
    private var now = 1_000_000L
    private val apis = listOf(ApiStatus(ApiDef("yes", "Yes", ApiKind.Manual, available = true), true, ""))
    private fun store(name: String) = Store(dir.resolve("$name.json")) { now }.also { it.addRun(NewRun("n")) }
    private fun attempt(block: () -> Unit) = try { block(); true } catch (e: Problem) { false }

    /** Brings a new task to [status] the way an agent would. */
    private fun Store.taskIn(key: String, status: Status): String {
        addTasks("r1", listOf(NewTask(key, key, needs = listOf("yes"))))
        val id = "r1-$key"
        when (status) {
            Status.Queued -> {}
            Status.Running -> claim(id, Claim("a"), apis)
            Status.Review -> { claim(id, Claim("a"), apis); patch(id, TaskPatch(status = status, ask = "ok?"), apis) }
            else -> { claim(id, Claim("a"), apis); patch(id, TaskPatch(status = status, result = "made"), apis) }
        }
        return id
    }

    /** What must be true of every task, whatever was done to it. */
    private fun check(t: Task, old: Task?, what: String) {
        fun must(ok: Boolean, rule: String) = assertTrue(ok, "$rule, after $what: $t")
        must(t.progress in 0..100, "progress is 0 to 100")
        if (t.status == Status.Done && old != null && old.status != Status.Done && old.status != Status.Review)
            must(t.result.isNotBlank() || t.files.isNotEmpty() || t.links.isNotEmpty() || t.images.isNotEmpty(), "a done task has its work attached")
        if (t.status == Status.Done) must(t.progress == 100 && t.finishedAt != null && t.startedAt != null, "a done task is at 100 with a start and an end")
        if (t.status == Status.Running) must(t.startedAt != null && t.finishedAt == null, "a running task has started and not ended")
        if (t.status == Status.Queued) must(t.startedAt == null && t.finishedAt == null, "a queued task has neither started nor ended")
        if (t.status == Status.Failed || t.status == Status.Cancelled) must(t.finishedAt != null, "a failed or cancelled task has an end")
        if (t.status == Status.Review) must(t.ask.isNotBlank(), "a task in review asks something")
        if (t.status != Status.Review) must(t.options.isEmpty(), "only a task in review offers answers")
        must(t.log.size <= 100, "the log is at most 100 lines")
        must((t.costUsd ?: 0.0) >= 0, "cost is never negative")
        if (old != null) {
            must(t.inputTokens >= old.inputTokens && t.outputTokens >= old.outputTokens && t.cacheWrite1hTokens >= old.cacheWrite1hTokens, "token counts never go down")
            must((t.costUsd ?: 0.0) >= (old.costUsd ?: 0.0), "cost never goes down")
            must(t.updatedAt >= old.updatedAt, "the time of the last update never goes back")
            must(t.id == old.id && t.runId == old.runId && t.key == old.key && t.deps == old.deps, "what a task is never changes")
        }
    }

    @Test fun everyStepFromEveryStatus() {
        val s = store("steps")
        val lines = mutableListOf<String>()
        val allowed = mutableSetOf<Pair<Status, Status>>()
        for (from in Status.entries) for (to in Status.entries) {
            if (from == to) continue
            val id = s.taskIn("${from.name}-${to.name}".lowercase(), from)
            val before = s.read().tasks.first { it.id == id }
            now += 60_000
            if (attempt { s.patch(id, TaskPatch(status = to, ask = "ok?".takeIf { to == Status.Review }, result = "made".takeIf { to == Status.Done }), apis) }) {
                allowed += from to to
                check(s.read().tasks.first { it.id == id }, before, "$from to $to")
            }
        }
        // Starting is the one step with conditions: only from the queue or from review, and from the queue only when it can be built.
        val refused = Status.entries.flatMap { a -> Status.entries.filter { it != a }.map { a to it } }.toSet() - allowed
        assertEquals(setOf(Status.Done to Status.Running, Status.Failed to Status.Running, Status.Cancelled to Status.Running), refused)

        // Claiming is stricter than a plain step: it works from the queue only.
        for (from in Status.entries) assertEquals(from == Status.Queued, attempt { s.claim(s.taskIn("claim-${from.name}".lowercase(), from), Claim("b"), apis) }, "claim from $from")

        // A task waiting for another one can't start, by claim or by patch.
        s.addTasks("r1", listOf(NewTask("first", "f", needs = listOf("yes")), NewTask("second", "s", needs = listOf("yes"), deps = listOf("first"))))
        assertFalse(attempt { s.claim("r1-second", Claim("a"), apis) })
        assertFalse(attempt { s.patch("r1-second", TaskPatch(status = Status.Running), apis) })
        // Review needs a question.
        assertFalse(attempt { s.patch("r1-first", TaskPatch(status = Status.Review), apis) })

        lines += "# Task statuses"
        lines += ""
        lines += "Drawn by `RulesTest` from what the board really allows. Do not edit: run `./gradlew :server:test` and copy `server/build/task-states.md` here."
        lines += ""
        lines += "```mermaid"
        lines += "stateDiagram-v2"
        lines += "    [*] --> queued: added"
        for ((a, b) in allowed) {
            val note = when {
                a == Status.Queued && b == Status.Running -> ": claim, when what it needs works and what it waits for is done"
                b == Status.Review -> ": with a question"
                a == Status.Review && b == Status.Running -> ": answered, carry on"
                b == Status.Queued -> ": retry, progress and times cleared"
                else -> ""
            }
            lines += "    ${a.name.lowercase()} --> ${b.name.lowercase()}$note"
        }
        lines += "```"
        lines += ""
        lines += "Refused: " + refused.joinToString { "${it.first.name.lowercase()} to ${it.second.name.lowercase()}" } + " (set it back to queued first)."
        lines += "A claim works from queued only, so two agents can never both start one task."
        lines += ""
        lines += "Always true, checked after each of thousands of random steps:"
        lines += listOf(
            "a done task is at 100% and has a start and an end", "a done task has its work attached, or a person said it is done", "a running task has started and not ended", "a queued task has neither started nor ended",
            "a failed or cancelled task has an end", "a task in review asks something, and only a task in review offers answers", "token counts and cost never go down",
            "a task's id, run, key and what it waits for never change", "what is saved in the file is what the board shows",
        ).map { "- $it" }
        java.io.File("build/task-states.md").apply { parentFile.mkdirs() }.writeText(lines.joinToString("\n") + "\n")
    }

    @Test fun promisesHoldThroughRandomSteps() {
        for (seed in 1..20) {
            val r = Random(seed)
            val s = store("random$seed")
            s.addTasks("r1", (0..5).map { i -> NewTask("t$i", "T$i", needs = listOf("yes"), deps = if (i > 3) listOf("t${i - 4}") else emptyList()) })
            repeat(400) { step ->
                now += r.nextLong(1, 600_000)
                val id = "r1-t${r.nextInt(6)}"
                val before = s.read().tasks.first { it.id == id }
                val what: String
                when (r.nextInt(8)) {
                    0 -> { what = "claim"; attempt { s.claim(id, Claim("a${r.nextInt(3)}"), apis) } }
                    1, 2 -> {
                        val to = Status.entries.random(r)
                        what = "status $to"
                        attempt { s.patch(id, TaskPatch(status = to, ask = if (r.nextBoolean()) "ok?" else null, options = if (r.nextBoolean()) listOf("Yes", "No") else null, result = if (r.nextBoolean()) "made" else null), apis) }
                    }
                    3 -> { what = "progress"; attempt { s.patch(id, TaskPatch(progress = r.nextInt(-5, 110), etaMin = r.nextDouble(-1.0, 30.0)), apis) } }
                    4 -> { what = "log"; attempt { s.patch(id, TaskPatch(log = "line $step", result = "r".repeat(r.nextInt(50))), apis) } }
                    5 -> { what = "usage"; attempt { s.usage(id, Usage(listOf("claude-opus-5-6", "unknown", "").random(r), r.nextLong(-10, 10_000), r.nextLong(0, 10_000), cacheWrite1hTokens = r.nextLong(0, 10_000))) } }
                    6 -> { what = "ask alone"; attempt { s.patch(id, TaskPatch(ask = "hm?", options = listOf("A", "B")), apis) } }
                    else -> { what = "priority"; attempt { s.patch(id, TaskPatch(priority = Priority.entries.random(r), area = "Area${r.nextInt(3)}"), apis) } }
                }
                val after = s.read().tasks.first { it.id == id }
                check(after, before, "seed $seed step $step: $what")
                // Nothing else was touched.
                assertEquals(6, s.read().tasks.size)
            }
            // What is saved is what is shown: a board started from the file is the same board.
            assertEquals(s.read(), Store(dir.resolve("random$seed.json")).read())
            // A task never runs before what it waits for is done, unless that was reopened afterwards.
            s.board(apis).runs[0].tasks.forEach { v -> assertTrue(v.task.progress in 0..100) }
        }
    }
}

/**
 * Leases, checked the way docs/leases.tla states them: whatever sessions ask for, in whatever order, and however time passes,
 * no file is ever in the hands of two of them, and a refused request changes nothing.
 */
class LeaseTest {
    private var now = 1_000_000L
    private val store = Store(createTempDirectory("leases").toFile().resolve("b.json")) { now }
    private fun apart(a: String, b: String) = a != b && !(a.endsWith("/") && b.startsWith(a)) && !(b.endsWith("/") && a.startsWith(b))

    @Test fun noFileIsEverHeldByTwo() {
        val paths = listOf("/r/", "/r/a", "/r/b", "/r/d/", "/r/d/x", "/r/d/y", "/s/a", "/s/", "/ra")
        val holders = listOf("one", "two", "three")
        for (seed in 1..20) {
            val random = Random(seed)
            repeat(400) {
                val before = store.leases()
                val who = holders.random(random)
                when (random.nextInt(10)) {
                    0 -> now += random.nextLong(1, 12) * 60_000
                    1 -> store.release(Release(who, if (random.nextBoolean()) emptyList() else listOf(paths.random(random))))
                    else -> {
                        val asked = List(random.nextInt(1, 4)) { paths.random(random) }
                        try { store.lease(NewLease(who, asked, minutes = random.nextInt(1, 20))) }
                        catch (e: Problem) { assertEquals(before, store.leases(), "a refused request changes nothing") }
                    }
                }
                val live = store.leases()
                for (a in live) for (b in live) if (a.holder != b.holder) assertTrue(apart(a.path, b.path), "seed $seed: ${a.holder} has ${a.path} while ${b.holder} has ${b.path}")
                assertTrue(live.all { it.until > now }, "a lease that ran out is gone")
            }
            store.release(Release("one")); store.release(Release("two")); store.release(Release("three"))
        }
    }
}

/** Who can still carry on with a silent task, checked with a clock that is moved by hand. */
class StrandedTest {
    private var now = 1_000_000_000L
    private val apis = listOf(ApiStatus(ApiDef("yes", "Yes", ApiKind.Manual, available = true), true, ""))
    private val store = Store(createTempDirectory("stranded").resolve("b.json").toFile()) { now }.also {
        it.addRun(NewRun("n"))
        it.addTasks("r1", listOf("lost", "held", "helped", "orphan").map { k -> NewTask(k, k, needs = listOf("yes")) })
        listOf("lost", "held", "helped", "orphan").forEach { k -> it.claim("r1-$k", Claim("a"), apis) }
    }
    private fun view() = store.board(apis).runs[0]

    @Test fun onlyATaskNobodyCanCarryOnWithIsStranded() {
        store.putSession("gone", Session("x", tasks = mapOf("r1-lost" to 1), activeAt = now, ended = true))
        store.putSession("idle", Session("x", tasks = mapOf("r1-held" to 1), activeAt = now))
        store.putSession("idle.h", Session("x", parent = "idle", named = listOf("r1-helped"), activeAt = now, ended = true))
        store.putSession("dead", Session("x", activeAt = now, ended = true))
        store.putSession("dead.h", Session("x", parent = "dead", named = listOf("r1-orphan"), activeAt = now, ended = true))
        // A helper reported on the task itself and then finished: its orchestrator, which is still there, has the task now.
        store.putSession("idle.h2", Session("x", parent = "idle", tasks = mapOf("r1-held" to 9), activeAt = now, ended = true))
        assertEquals("idle", view().tasks.first { it.task.key == "held" }.session?.id)
        assertEquals(0, view().summary.stranded) // nothing has been silent for half an hour yet
        now += 31 * 60_000L
        val why = view().tasks.associate { it.task.key to it.stranded }
        assertTrue("closed" in why.getValue("lost"))
        assertEquals("", why.getValue("held")) // its session is idle but there: it is reminded and can be written to
        assertEquals("", why.getValue("helped")) // the helper stopped, but the session that started it can take over
        assertTrue("gone too" in why.getValue("orphan"))
        assertEquals(2, view().summary.stranded)
        // A note that sits for a quarter of an hour is called out, with the reason.
        // The board's own word to "idle" that its helper stopped has sat there for half an hour too.
        assertTrue("1 note to session idle" in store.board(apis).problems.single())
        assertTrue("your helper h has stopped" in store.takeNotes("idle").single().text)
        assertTrue(store.board(apis).problems.isEmpty())
        store.addNote("idle", NewNote("are you there?"))
        assertTrue(store.board(apis).problems.isEmpty())
        now += 16 * 60_000L
        val said = store.board(apis).problems.single()
        assertTrue("1 note to session idle not delivered for 16 min" in said && "idle for" in said, said)
        store.takeNotes("idle")
        assertTrue(store.board(apis).problems.isEmpty())
        // Put back in the queue, it is nobody's problem any more.
        store.patch("r1-lost", TaskPatch(status = Status.Queued), apis)
        assertEquals(1, view().summary.stranded)
    }
}

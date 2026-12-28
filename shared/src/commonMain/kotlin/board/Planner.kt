package board

import kotlin.math.max
import kotlin.math.roundToInt

private const val MIN = 60_000.0
const val QUIET_AFTER_MIN = 10

/** Can this task be built right now: is everything before it done, and do its APIs answer? */
fun readiness(t: Task, tasks: Map<String, Task>, apis: Map<String, ApiStatus>): Readiness {
    if (t.status != Status.Queued) return Readiness(Ready.Started)
    val dead = t.deps.filter { tasks[it]?.status in listOf(Status.Failed, Status.Cancelled, null) }
    if (dead.isNotEmpty()) return Readiness(Ready.Blocked, "Did not finish: ${dead.joinToString()}")
    val missing = t.needs.filter { apis[it]?.ok != true }
    if (missing.isNotEmpty()) {
        return Readiness(Ready.Blocked, missing.joinToString("; ") { id ->
            apis[id]?.let { "${it.def.name}: ${it.detail}" } ?: "$id is not a registered API"
        })
    }
    val waiting = t.deps.filter { tasks[it]?.status != Status.Done }
    if (waiting.isNotEmpty()) return Readiness(Ready.Waiting, "Waiting on ${waiting.joinToString()}")
    return Readiness(Ready.Ready, "Can run with ${t.needs.joinToString { apis[it]?.def?.name ?: it }}")
}

/** Best guess of minutes left: what the agent said, else its pace so far, else the plan's estimate. */
fun timeLeft(t: Task, now: Long): TimeLeft? {
    fun result(min: Double, basis: String) = TimeLeft(max(0.0, min), basis, overdue = min < 0)
    if (t.status == Status.Queued) return t.estimateMin?.let { result(it, "planned") }
    if (t.status != Status.Running) return null
    val started = t.startedAt ?: return null
    val elapsed = (now - started) / MIN
    val eta = t.etaMin
    val etaAt = t.etaAt
    val progressAt = t.progressAt
    return when {
        eta != null && etaAt != null -> result(eta - (now - etaAt) / MIN, "from the agent")
        t.progress >= 5 && progressAt != null ->
            result((progressAt - started) / MIN * 100 / t.progress - elapsed, "from its pace")
        t.estimateMin != null -> result(t.estimateMin - elapsed, "planned")
        else -> null
    }
}

/** How important each queued task really is: its own priority, or that of a more important task waiting for it, with that task's key. */
private fun importance(list: List<Task>, ready: Map<String, Readiness>): Map<String, Pair<Priority, String?>> {
    val open = list.filter { it.status == Status.Queued && ready.getValue(it.key).state != Ready.Blocked }
    val known = mutableMapOf<String, Pair<Priority, String?>>()
    fun of(t: Task): Pair<Priority, String?> = known.getOrPut(t.key) {
        val top = open.filter { t.key in it.deps }.map { it.key to of(it) }.minByOrNull { it.second.first }
        if (top != null && top.second.first < t.priority) top.second.first to (top.second.second ?: top.first) else t.priority to null
    }
    return open.associate { it.key to of(it) }
}

fun viewRun(run: Run, list: List<Task>, apis: Map<String, ApiStatus>, now: Long): RunView {
    val byKey = list.associateBy { it.key }
    val ready = list.associate {
        // In a stopped run nothing new starts, whatever else is true of the task.
        it.key to if (run.stopped.isNotEmpty() && it.status == Status.Queued) Readiness(Ready.Blocked, "The run is stopped: ${run.stopped}") else readiness(it, byKey, apis)
    }
    val left = list.associate { it.key to timeLeft(it, now) }

    // Play the plan forward with maxParallel agents to see when each task starts and ends.
    // A task with no estimate counts as 0 minutes, which makes the total a minimum.
    val endsAt = mutableMapOf<String, Double>()
    val startsAt = mutableMapOf<String, Double>()
    list.filter { it.status == Status.Done }.forEach { endsAt[it.key] = 0.0 }
    val active = list.filter { it.status == Status.Running || it.status == Status.Review }
    active.forEach { endsAt[it.key] = left[it.key]?.minutes ?: 0.0 }
    val slots = active.filter { it.status == Status.Running }.map { endsAt.getValue(it.key) }.toMutableList()
    while (slots.size < max(1, run.maxParallel)) slots.add(0.0)
    val importance = importance(list, ready)
    val picks = mutableListOf<String>()
    val pending = list.filter { it.status == Status.Queued && ready.getValue(it.key).state != Ready.Blocked }.toMutableList()
    while (true) {
        // The next free agent takes the most important task that can start by then.
        slots.sort()
        val next = pending.filter { t -> t.deps.all { it in endsAt } }.minWithOrNull(
            compareBy({ t -> max(slots[0], t.deps.maxOfOrNull { endsAt.getValue(it) } ?: 0.0) }, { importance.getValue(it.key).first }),
        ) ?: break
        pending.remove(next)
        picks += next.key
        val start = max(slots.removeAt(0), next.deps.maxOfOrNull { endsAt.getValue(it) } ?: 0.0)
        startsAt[next.key] = start
        endsAt[next.key] = start + (left[next.key]?.minutes ?: 0.0)
        slots.add(endsAt.getValue(next.key))
    }

    // What can start now comes first, whatever the estimates say about the rest.
    val order = picks.sortedBy { ready.getValue(it).state != Ready.Ready }.withIndex().associate { (i, key) -> key to i + 1 }

    val open = list.filter { it.status !in listOf(Status.Done, Status.Failed, Status.Cancelled) }
    val counted = list.filter { it.status != Status.Cancelled }
    val typical = counted.mapNotNull { it.estimateMin }.filter { it > 0 }.average().takeIf { !it.isNaN() } ?: 1.0
    fun weight(t: Task) = t.estimateMin?.takeIf { it > 0 } ?: typical
    val total = counted.sumOf(::weight)
    // Round down near the end so an unfinished run never reads 100%.
    val pct = if (total == 0.0) 0 else (counted.sumOf { weight(it) * it.progress } / total).roundToInt()
    return RunView(
        run,
        list.map { t ->
            val quiet = ((now - t.updatedAt) / MIN).toInt()
            TaskView(
                t, ready.getValue(t.key), left[t.key], startsAt[t.key],
                quiet.takeIf { t.status == Status.Running && it >= QUIET_AFTER_MIN },
                order[t.key], importance[t.key]?.second,
            )
        },
        Summary(
            progress = if (counted.any { it.status != Status.Done }) pct.coerceAtMost(99) else pct,
            leftMin = open.mapNotNull { endsAt[it.key] }.maxOrNull() ?: 0.0,
            unknownTime = open.count { it.key in endsAt && left[it.key] == null },
            stuck = open.count { it.key !in endsAt },
            costUsd = list.sumOf { it.costUsd ?: 0.0 },
            costIncomplete = list.any { it.costIncomplete || (it.costUsd == null && it.startedAt != null) },
            costReported = list.any { it.costUsd != null },
            ready = ready.values.count { it.state == Ready.Ready },
            running = list.count { it.status == Status.Running },
            open = open.size,
        ),
    )
}

/** Returns a problem with the dependency graph, or null when it is fine. */
fun graphProblem(tasks: List<Task>): String? {
    val byKey = tasks.associateBy { it.key }
    tasks.forEach { t -> t.deps.firstOrNull { it !in byKey }?.let { return "Task '${t.key}' depends on '$it', which is not in this run" } }
    val done = mutableSetOf<String>()
    while (true) {
        val next = tasks.filter { it.key !in done && done.containsAll(it.deps) }
        if (next.isEmpty()) break
        next.forEach { done += it.key }
    }
    val loop = byKey.keys - done
    return if (loop.isEmpty()) null else "These tasks wait on each other in a loop: ${loop.joinToString()}"
}

/** A short id made from a run's name: "MetalCompose ..." is MC, "Native look round 3" is NLR. Adds a number if it is taken. */
fun runCode(name: String, taken: Collection<String>): String {
    val words = Regex("[A-Za-z][A-Za-z0-9]*").findAll(name).map { it.value }.toList()
    val capitals = words.firstOrNull().orEmpty().filter { it.isUpperCase() }
    val base = when {
        capitals.length in 2..4 -> capitals
        words.size > 1 -> words.take(3).joinToString("") { it.take(1) }
        else -> words.firstOrNull()?.take(3) ?: "RUN"
    }.uppercase()
    val used = taken.map { it.uppercase() }
    return if (base !in used) base else generateSequence(2) { it + 1 }.map { "$base$it" }.first { it !in used }
}

/** Several runs seen as one. They go on side by side, so the time left is the longest one's. */
fun combine(views: List<RunView>): RunView {
    if (views.size == 1) return views[0]
    val all = views.map { it.summary }
    val counts = views.map { v -> v.tasks.count { it.task.status != Status.Cancelled } }
    val total = counts.sum()
    val budgets = views.map { it.run.budgetUsd }
    return RunView(
        Run(views.joinToString("+") { it.run.id }, "All runs", budgetUsd = if (null in budgets) null else budgets.sumOf { it!! }, maxParallel = views.sumOf { it.run.maxParallel },
            stopped = views.filter { it.run.stopped.isNotEmpty() }.joinToString("; ") { "${it.run.code}: ${it.run.stopped}" }),
        views.flatMap { it.tasks },
        Summary(
            progress = if (total == 0) 0 else all.zip(counts).sumOf { (s, n) -> s.progress * n } / total,
            leftMin = all.maxOfOrNull { it.leftMin } ?: 0.0,
            unknownTime = all.sumOf { it.unknownTime }, stuck = all.sumOf { it.stuck }, costUsd = all.sumOf { it.costUsd },
            costIncomplete = all.any { it.costIncomplete }, costReported = all.any { it.costReported },
            ready = all.sumOf { it.ready }, running = all.sumOf { it.running }, open = all.sumOf { it.open }, stalled = all.any { it.stalled }, stranded = all.sumOf { it.stranded },
        ),
    )
}

/** Every task is done or cancelled, and none waits on a person. A run without tasks has not started yet. */
val RunView.finished get() = tasks.isNotEmpty() && tasks.all { it.task.status == Status.Done || it.task.status == Status.Cancelled }

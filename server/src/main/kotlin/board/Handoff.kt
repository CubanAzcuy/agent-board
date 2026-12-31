package board

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val day = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
private fun at(ms: Long?) = ms?.takeIf { it > 0 }?.let { day.format(Instant.ofEpochMilli(it)) } ?: "-"
private fun money(v: Double) = "$" + "%.2f".format(v)
private fun count(n: Long) = if (n < 1_000_000) "${(n + 500) / 1_000}k" else "%.1fM".format(n / 1_000_000.0)
private fun firstLines(text: String, lines: Int, chars: Int = 600) =
    text.trim().lines().filter { it.isNotBlank() }.take(lines).joinToString("\n").let { if (it.length > chars) it.take(chars) + "…" else it }

/**
 * One run written up for the person who takes it over: what was wanted, where it stands, what waits for them,
 * what was made and where it is, and what it cost. Everything in it comes from the board, so it can be checked against it.
 */
fun handoff(v: RunView, sessions: List<SessionView>, now: Long): String = buildString {
    val run = v.run
    val tasks = v.tasks
    fun of(vararg s: Status) = tasks.filter { it.task.status in s }
    fun name(t: Task) = "${run.code}-${t.key}"
    appendLine("# Handoff: ${run.name} (${run.code})")
    appendLine()
    appendLine("Written by the agent board on ${at(now)} from run `${run.id}`. Nothing here is from memory: each line is a task, a log line or a count on the board.")
    appendLine()
    if (run.goal.isNotBlank()) { appendLine("## What was wanted"); appendLine(); appendLine(run.goal.trim()); appendLine() }

    if (run.notDoing.isNotBlank()) { appendLine("## Decided against"); appendLine(); appendLine(run.notDoing.trim()); appendLine() }

    if (run.docs.isNotEmpty()) {
        appendLine("## Documents"); appendLine()
        run.docs.forEach { d -> appendLine("- ${d.label.ifEmpty { d.path.substringAfterLast('/') }}: `${d.path}`") }
        appendLine()
    }
    appendLine("## Where it stands")
    appendLine()
    if (run.stopped.isNotEmpty()) { appendLine("**Stopped** on ${at(run.stoppedAt)}${if (run.stoppedBy.isEmpty()) "" else " by ${run.stoppedBy}"}: ${run.stopped} Nothing new starts until you let it go on."); appendLine() }
    if (v.summary.stalled) { appendLine("**Nobody is working on it**, though work is left that does not wait for you."); appendLine() }
    appendLine("${v.summary.progress}% done. " + Status.entries.map { s -> "${of(s).size} ${if (s == Status.Review) "waiting for you" else s.name.lowercase()}" }.filter { !it.startsWith("0 ") }.joinToString(", ") + ".")
    val areas = tasks.filter { it.task.area.isNotBlank() }.groupBy { it.task.area }
    if (areas.isNotEmpty()) {
        appendLine()
        appendLine("| Part | Done | Open | Waiting for you |")
        appendLine("|---|---|---|---|")
        areas.forEach { (a, l) -> appendLine("| $a | ${l.count { it.task.status == Status.Done }} | ${l.count { it.task.status == Status.Queued || it.task.status == Status.Running }} | ${l.count { it.task.status == Status.Review }} |") }
    }
    appendLine()

    of(Status.Review).takeIf { it.isNotEmpty() }?.let { l ->
        appendLine("## Waiting for your answer"); appendLine()
        l.forEach { t ->
            appendLine("- **${name(t.task)}** ${t.task.title}")
            appendLine("  - Asks: ${t.task.ask.trim().replace("\n", " ")}")
            if (t.task.options.isNotEmpty()) appendLine("  - Ready answers: ${t.task.options.joinToString(" / ")}")
            t.task.files.take(3).forEach { f -> appendLine("  - Look at `${f.path}${f.line?.let { ":$it" } ?: ""}` ${f.note}") }
        }
        appendLine()
    }

    of(Status.Running).takeIf { it.isNotEmpty() }?.let { l ->
        appendLine("## Being worked on"); appendLine()
        l.forEach { t ->
            val who = t.task.agent.ifBlank { "nobody named" }
            val quiet = t.quietMin
            val life = if (t.stranded.isNotEmpty()) "**stranded**: ${t.stranded}" else when {
                t.session?.state == SessionState.Ended -> "its session has closed: nobody is working on it"
                quiet != null && t.session?.state == SessionState.Working -> "its session is busy but has not reported for ${quiet / 60} h"
                quiet != null -> "quiet for ${quiet / 60} h ${quiet % 60} min"
                else -> "reporting"
            }
            appendLine("- **${name(t.task)}** ${t.task.title} (${t.task.progress}%, $who, $life)")
            t.task.log.lastOrNull()?.let { appendLine("  - Last said, ${at(it.at)}: ${firstLines(it.text, 2, 300).replace("\n", " ")}") }
        }
        appendLine()
    }

    of(Status.Failed).takeIf { it.isNotEmpty() }?.let { l ->
        appendLine("## Failed"); appendLine()
        l.forEach { t -> appendLine("- **${name(t.task)}** ${t.task.title}: ${firstLines(t.task.log.lastOrNull()?.text ?: t.task.result.ifBlank { "no reason given" }, 2, 300).replace("\n", " ")}") }
        appendLine()
    }

    of(Status.Queued).takeIf { it.isNotEmpty() }?.let { l ->
        appendLine("## Not started"); appendLine()
        l.sortedBy { it.order ?: Int.MAX_VALUE }.forEach { t ->
            val why = when (t.ready.state) { Ready.Ready -> "can start, number ${t.order} in line"; else -> t.ready.reason.ifBlank { t.ready.state.name.lowercase() } }
            appendLine("- **${name(t.task)}** ${t.task.title} ($why)")
        }
        appendLine()
    }

    of(Status.Done).takeIf { it.isNotEmpty() }?.let { l ->
        appendLine("## Done"); appendLine()
        val bare = l.count { it.task.result.isBlank() && it.task.files.isEmpty() && it.task.links.isEmpty() && it.task.images.isEmpty() }
        if (bare > 0) { appendLine("$bare of ${l.size} finished tasks have no work attached, so they can only be checked in the project itself. They are marked below."); appendLine() }
        l.sortedBy { it.task.finishedAt }.forEach { t ->
            val proof = listOfNotNull(
                "${t.task.files.size} files".takeIf { t.task.files.isNotEmpty() }, "${t.task.links.size} links".takeIf { t.task.links.isNotEmpty() },
                "${t.task.images.size} pictures".takeIf { t.task.images.isNotEmpty() },
            ).joinToString(", ")
            appendLine("- **${name(t.task)}** ${t.task.title} (${at(t.task.finishedAt)}${if (proof.isEmpty()) "" else ", $proof"}${if (t.task.result.isBlank() && proof.isEmpty()) ", **nothing attached**" else ""})")
            if (t.task.result.isNotBlank()) appendLine("  - ${firstLines(t.task.result, 2, 300).replace("\n", " ")}")
            if (t.ownReview) appendLine("  - **Reviewed by the session that did the work**, so it was not a second pair of eyes.")
        }
        appendLine()
    }

    val files = tasks.flatMap { t -> t.task.files.map { it.path to name(t.task) } }.groupBy({ it.first }, { it.second })
    if (files.isNotEmpty()) {
        appendLine("## Files the work points at"); appendLine()
        files.entries.sortedBy { it.key }.take(200).forEach { (path, by) -> appendLine("- `$path` (${by.distinct().joinToString()})") }
        if (files.size > 200) appendLine("- and ${files.size - 200} more")
        appendLine()
    }

    appendLine("## What it cost"); appendLine()
    val s = v.summary
    appendLine(if (s.costReported) "Reported on tasks: ${money(s.costUsd)}${if (s.costIncomplete) " or more, because some tasks reported nothing" else ""}." else "No task reported a cost.")
    val mine = tasks.mapNotNull { it.session }.distinctBy { it.id }.mapNotNull { m -> sessions.find { it.id == m.id } }
    if (mine.isNotEmpty()) {
        appendLine()
        appendLine("Sessions that worked on it, measured from their own records at list price. A session may have done other work too, so this is an upper bound for the run:")
        appendLine()
        appendLine("| Session | State | Tokens in | Tokens out | Context now | List price |")
        appendLine("|---|---|---|---|---|---|")
        mine.forEach { m -> appendLine("| `${m.id.take(8)}` | ${m.state.name.lowercase()} | ${count(m.inputTokens)} | ${count(m.outputTokens)} | ${count(m.contextTokens)}${if (m.contextTokens >= LARGE_CONTEXT) " (large)" else ""} | ${m.costUsd?.let(::money) ?: "unknown"}${if (m.costIncomplete) " or more" else ""} |") }
    }
    run.budgetUsd?.let { appendLine(); appendLine("Budget: ${money(it)}.") }
    appendLine()

    appendLine("## How to check this"); appendLine()
    appendLine("- The run itself: `GET /api/runs/${run.code}` on the board, or the board page filtered to ${run.code}.")
    appendLine("- The rules a task follows, and what is always true of one: `docs/task-states.md` in the board's code, drawn by its tests.")
    appendLine("- A session's record: `~/.claude/projects/PROJECT/SESSION.jsonl` on the computer it ran on.")
}

package board

import kotlin.math.ceil
import kotlin.math.roundToLong

fun minutes(m: Double): String {
    val n = ceil(m - 1e-6).toInt()
    return when {
        n <= 0 -> "under 1m"
        n < 60 -> "${n}m"
        n % 60 == 0 -> "${n / 60}h"
        else -> "${n / 60}h ${n % 60}m"
    }
}

fun ago(now: Long, at: Long): String {
    val m = (now - at) / 60_000
    return when {
        m < 1 -> "just now"
        m < 60 -> "${m}m ago"
        m < 48 * 60 -> "${m / 60}h ago"
        else -> "${m / 1440}d ago"
    }
}

fun usd(v: Double): String {
    if (v > 0 && v < 0.01) return "under $0.01"
    val cents = (v * 100).roundToLong()
    return "$${cents / 100}.${(cents % 100).toString().padStart(2, '0')}"
}

fun tokens(n: Long): String = when {
    n < 1_000 -> "$n"
    n < 999_500 -> "${(n + 500) / 1_000}k"
    else -> "${n / 1_000_000}.${n % 1_000_000 / 100_000}M"
}

fun Status.label() = if (this == Status.Review) "Needs you" else name

fun taskCost(t: Task): String = when {
    t.costUsd == null && t.costIncomplete -> "price unknown"
    t.costUsd == null -> if (t.status == Status.Queued) "-" else "not reported"
    else -> usd(t.costUsd!!) + if (t.costIncomplete) " or more" else ""
}

fun orchestratorPrompt(run: Run) = buildString {
    append("You are the orchestrator for run ${run.code} (\"${run.name}\", id ${run.id}) on my agent board. ")
    append("First read the instructions: curl -s $boardUrl/api . ")
    if (boardToken.isNotEmpty()) append("The board needs a token, ask me for it. ")
    if (run.goal.isNotBlank()) append("The goal: ${run.goal} ")
    append("Look at GET /api/board to see which APIs work. If the run has no tasks yet, split the goal into tasks with info, needs, deps and estimateMin, add them, and show me the plan before building. ")
    append("Then take tasks in the order GET /api/runs/${run.code}/ready gives them, first one first, and ask for that list again before each new task because I change priorities. Claim each one, hand it to an agent, and keep status, progress, etaMin and usage up to date. ")
    append("Use status review when you need a decision from me. Only report real costs.")
}

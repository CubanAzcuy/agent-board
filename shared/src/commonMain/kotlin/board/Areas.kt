package board

/** How far one part of the project is. [progress] counts every task the same, because few tasks have an estimate. */
data class AreaView(val name: String, val progress: Int, val done: Int, val total: Int, val running: Int, val next: TaskView?) {
    val left get() = total - done
}

/** The parts of the project in the order they are worked on: what comes up first, then what is finished. Empty when no task has an area. */
fun areas(tasks: List<TaskView>): List<AreaView> = tasks.filter { it.task.area.isNotBlank() && it.task.status != Status.Cancelled }.groupBy { it.task.area }.map { (name, mine) ->
    val done = mine.count { it.task.status == Status.Done }
    val percent = mine.sumOf { if (it.task.status == Status.Done) 100 else it.task.progress } / mine.size
    AreaView(name, if (done < mine.size) percent.coerceAtMost(99) else 100, done, mine.size, mine.count { it.task.status == Status.Running }, mine.filter { it.order != null }.minByOrNull { it.order!! })
}.sortedWith(compareBy({ it.left == 0 }, { if (it.running > 0) 0 else it.next?.order ?: Int.MAX_VALUE }, { it.name }))

/** How the cards in a column are sorted. [Next] is the order they get picked up in. */
enum class Sort(val label: String) { Next("Next up"), Area("Area"), Progress("Most done"), Changed("Latest change"), Name("Name") }

/** [tasks] come in the column's own order, and stay in it where [sort] sees no difference. */
fun sortTasks(tasks: List<TaskView>, sort: Sort, areas: List<String>): List<TaskView> = when (sort) {
    Sort.Next -> tasks
    Sort.Area -> tasks.sortedBy { v -> areas.indexOf(v.task.area).let { if (it < 0) areas.size else it } }
    Sort.Progress -> tasks.sortedByDescending { it.task.progress }
    Sort.Changed -> tasks.sortedByDescending { it.task.updatedAt }
    Sort.Name -> tasks.sortedBy { it.task.title.lowercase() }
}

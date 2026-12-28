package board

import kotlin.test.*

class PlannerTest {
    private val now = 100 * 60_000L
    private fun ago(min: Int) = now - min * 60_000L
    private val ok = mapOf("a" to ApiStatus(ApiDef("a", "A", ApiKind.Manual), true, ""))
    private fun task(key: String, vararg deps: String, est: Double? = 10.0, status: Status = Status.Queued, needs: String = "a") =
        Task("r-$key", "r", key, key, needs = listOf(needs), deps = deps.toList(), estimateMin = est, status = status)
    private fun view(vararg t: Task, parallel: Int = 3) = viewRun(Run("r", "r", maxParallel = parallel), t.toList(), ok, now)

    @Test fun parallelTasksOverlapButOneAgentRunsThemInTurn() {
        val t = arrayOf(task("x"), task("y"), task("z", "x", "y"))
        assertEquals(20.0, view(*t).summary.leftMin)
        assertEquals(30.0, view(*t, parallel = 1).summary.leftMin)
    }

    private fun queue(vararg t: Task, parallel: Int = 1) = view(*t, parallel = parallel).tasks.filter { it.order != null }.sortedBy { it.order }.map { it.task.key }

    @Test fun areasShowHowFarEachPartIsAndWhatComesFirst() {
        val v = view(
            task("w").copy(area = "Windows", priority = Priority.Low), task("a1", status = Status.Done).copy(area = "Android"), task("a2").copy(area = "Android", progress = 50),
            task("a3", status = Status.Cancelled).copy(area = "Android"), task("d", status = Status.Done).copy(area = "Docs"), task("none"),
        ).tasks
        val areas = areas(v)
        assertEquals(listOf("Android", "Windows", "Docs"), areas.map { it.name })
        assertEquals(listOf(75, 0, 100), areas.map { it.progress })
        assertEquals(listOf("a2", "w", null), areas.map { it.next?.task?.key })
        assertEquals(listOf("a1", "a2", "a3", "w", "d", "none"), sortTasks(v, Sort.Area, areas.map { it.name }).map { it.task.key })
        assertEquals("a1", sortTasks(v, Sort.Name, emptyList()).first().task.key)
    }

    @Test fun picksByPriorityThenPlanOrder() {
        val high = Priority.High
        assertEquals(listOf("c", "a", "b", "d"), queue(task("a"), task("b"), task("c").copy(priority = high), task("d").copy(priority = Priority.Low)))
        // z is important, so what it waits for moves up, through more than one step.
        val v = arrayOf(task("a"), task("x"), task("y", "x"), task("z", "y").copy(priority = high))
        assertEquals(listOf("x", "a", "y", "z"), queue(*v))
        assertEquals(listOf(null, "z", "z", null), view(*v).tasks.map { it.liftedBy })
        // Startable work comes before waiting work, even with no estimates. Started and blocked tasks have no place.
        assertEquals(listOf("a", "b", "c"), queue(task("a", est = null), task("b", est = null), task("c", "a", est = null).copy(priority = high)))
        assertEquals(listOf("b"), queue(task("a", status = Status.Done), task("b"), task("n", needs = "nope").copy(priority = high), task("m", "n")))
    }

    @Test fun readyNeedsBothDepsAndApi() {
        val v = view(task("x"), task("y", "x"), task("z", needs = "nope"), task("w", "z"))
        assertEquals(listOf(Ready.Ready, Ready.Waiting, Ready.Blocked, Ready.Waiting), v.tasks.map { it.ready.state })
        assertEquals(2, v.summary.stuck)
    }

    @Test fun unknownEstimateIsCountedNotGuessed() {
        val s = view(task("x", est = null), task("y", "x")).summary
        assertEquals(10.0, s.leftMin); assertEquals(1, s.unknownTime)
    }

    @Test fun timeLeftPrefersAgentThenPaceThenPlan() {
        val r = task("x", status = Status.Running).copy(startedAt = ago(20))
        assertTrue(timeLeft(r, now)!!.overdue)
        val paced = r.copy(progress = 50, progressAt = ago(10)) // half in 10 min, so 20 in total
        assertEquals(0.0, timeLeft(paced, now)!!.minutes)
        assertEquals(3.0, timeLeft(paced.copy(etaMin = 5.0, etaAt = ago(2)), now)!!.minutes)
    }

    @Test fun costs() {
        assertEquals(4.0 + 2.0 + 0.2, costOf(Usage("claude-opus-5-6", 1_000_000, 100_000, 1_000_000))!!, 1e-9)
        assertNull(costOf(Usage("mystery", 5)))
        assertEquals(0.0, costOf(Usage("gpt-oss:20b", 5_000)))
        assertEquals(0.1, costOf(Usage("claude-haiku-5-5", 200_000))!!, 1e-9)
    }

    @Test fun findsLoops() {
        assertNotNull(graphProblem(listOf(task("x", "y"), task("y", "x"))))
        assertNotNull(graphProblem(listOf(task("x", "gone"))))
        assertNull(graphProblem(listOf(task("x"), task("y", "x"))))
    }

    @Test fun combinesRunsThatGoOnTogether() {
        fun view(id: String, budget: Double?, vararg t: Task) = viewRun(Run(id, id, budgetUsd = budget, maxParallel = 2), t.toList(), emptyMap(), 0)
        val a = view("a", 5.0, Task("a-1", "a", "1", "x", status = Status.Done, progress = 100, costUsd = 1.0, startedAt = 0, finishedAt = 0))
        val b = view("b", 3.0, Task("b-1", "b", "1", "x", status = Status.Running, progress = 50, startedAt = 0, etaMin = 9.0, etaAt = 0))
        val both = combine(listOf(a, b))
        assertEquals(75, both.summary.progress); assertEquals(9.0, both.summary.leftMin); assertEquals(8.0, both.run.budgetUsd)
        assertEquals(1, both.summary.open); assertEquals(4, both.run.maxParallel); assertEquals(2, both.tasks.size)
        assertEquals(null, combine(listOf(a, view("c", null))).run.budgetUsd)
    }

    @Test fun knowsWhenARunIsFinished() {
        fun view(vararg s: Status) = viewRun(Run("r", "r"), s.mapIndexed { i, st -> Task("r-$i", "r", "$i", "x", status = st, startedAt = 0, finishedAt = 0) }, emptyMap(), 0)
        assertEquals(true, view(Status.Done, Status.Cancelled).finished)
        assertEquals(false, view().finished)
        for (s in listOf(Status.Queued, Status.Running, Status.Review, Status.Failed)) assertEquals(false, view(Status.Done, s).finished)
    }

    @Test fun makesShortCodes() {
        assertEquals("MC", runCode("MetalCompose 1:1 Parity", emptyList()))
        assertEquals("NLR", runCode("Native look round 3", emptyList()))
        assertEquals("WEA", runCode("weather", emptyList()))
        assertEquals("RUN2", runCode("123", listOf("RUN")))
    }
}

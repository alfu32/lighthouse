package lh.cli

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import lh.report.RunReport
import lh.runner.Plan
import lh.storage.RequestItem

/**
 * `lh run --parallel N` (FR-RUN-08). The unit of parallelism is the **top-level folder**: requests inside one group keep
 * their order and share variables exactly as in a sequential run; requests at the collection root form one group.
 *
 * Each group is an independent run: its own runtime variables, iteration data cursor and `setNextRequest` scope, so
 * a variable set by a script in one folder is NOT visible in another (that would be a race). Cookies and OAuth tokens
 * are shared (thread-safe stores). `--bail` stops the group that failed, not the others.
 *
 * The report is deterministic: results are merged in plan order per iteration, whatever finished first.
 */
object ParallelRuns {
    fun groups(plan: Plan): List<Plan> {
        val by = LinkedHashMap<String, MutableList<RequestItem>>()
        plan.items.forEach { by.getOrPut(if (it.path.contains('/')) it.path.substringBefore('/') else "") { ArrayList() } += it }
        return by.values.map { Plan(plan.collection, it) }
    }

    suspend fun run(plan: Plan, workers: Int, runOne: suspend (Plan) -> RunReport): RunReport {
        val parts = if (workers <= 1) listOf(plan) else groups(plan)
        if (parts.size <= 1) return runOne(plan)
        val gate = Semaphore(workers)
        val reports = coroutineScope { parts.map { p -> async(Dispatchers.IO) { gate.withPermit { runOne(p) } } }.awaitAll() }
        // stable sort keeps group (= plan) order inside each iteration
        val items = reports.flatMap { it.items }.sortedBy { it.iteration }
        val first = reports.minBy { it.startedAtEpochMs }
        return first.copy(items = items)
    }
}

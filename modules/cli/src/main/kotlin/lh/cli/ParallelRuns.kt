package lh.cli

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import lh.report.RunReport
import lh.runner.Plan
import lh.storage.RequestItem

/**
 * `lh run --parallel N` (FR-RUN-08). The unit of parallelism is the **top-level folder**: requests inside one group keep
 * their order and share variables exactly as in a sequential run; requests at the collection root form one group.
 *
 * Each group is an independent run: its own runtime variables, iteration data cursor and `setNextRequest` scope, so
 * a variable set by a script in one folder is NOT visible in another (that would be a race). Cookies and OAuth tokens
 * are shared (thread-safe stores). `--bail` stops every group: requests already in flight finish, nothing new starts.
 *
 * `--parallel-requests N` goes one step further: every request is its own group, so independent requests of one folder run
 * concurrently. That is only safe when no request depends on another's variables or on order, so it is refused
 * ([requestLevelProblem]) when any script uses `setNextRequest`/`skipRequest` or writes variables.
 *
 * The report is deterministic: results are merged in plan order per iteration, whatever finished first.
 */
object ParallelRuns {
    fun groups(plan: Plan, perRequest: Boolean = false): List<Plan> {
        if (perRequest) return plan.items.map { Plan(plan.collection, listOf(it)) }
        val by = LinkedHashMap<String, MutableList<RequestItem>>()
        plan.items.forEach { by.getOrPut(if (it.path.contains('/')) it.path.substringBefore('/') else "") { ArrayList() } += it }
        return by.values.map { Plan(plan.collection, it) }
    }

    private val flowOrVariableWrite = Regex(
        """setNextRequest|skipRequest|bru\.runner|\bvariables\s*\.\s*(set|unset|clear)\b|\b(environment|globals|collectionVariables|variables)\s*\.\s*(set|unset|clear|replaceIn)\b|\bbru\s*\.\s*(setVar|setEnvVar|setGlobalEnvVar|deleteVar|deleteAllVars)\b|\binsomnia\s*\.\s*(setVar|setEnvironmentVar|setGlobalVar)\b""",
    )

    /** Null when requests may run concurrently; otherwise why not (names the first offending script). */
    fun requestLevelProblem(plan: Plan): String? {
        fun check(where: String, s: lh.model.Scripts): String? =
            listOfNotNull(s.pre, s.post, s.tests).firstNotNullOfOrNull { flowOrVariableWrite.find(it)?.value }
                ?.let { "$where uses '${it.replace(Regex("\\s+"), "")}'" }
        check("the collection scripts", plan.collection.config.scripts)?.let { return it }
        fun walk(items: List<lh.storage.Item>): String? {
            for (i in items) when (i) {
                is lh.storage.FolderItem -> check("folder '${i.path}'", i.meta.scripts)?.let { return it } ?: walk(i.children)?.let { return it }
                is RequestItem -> if (plan.items.any { it.path == i.path }) check("request '${i.path}'", i.request.scripts)?.let { return it }
            }
            return null
        }
        return walk(plan.collection.items)?.let { "--parallel-requests refused: $it, which makes requests depend on each other (order or shared variables). Run without it, or use --parallel to parallelize whole folders." }
    }

    suspend fun run(plan: Plan, workers: Int, perRequest: Boolean = false, runOne: suspend (Plan) -> RunReport): RunReport {
        val parts = if (workers <= 1) listOf(plan) else groups(plan, perRequest)
        if (parts.size <= 1) return runOne(plan)
        val gate = Semaphore(workers)
        // The permit is taken here, before the group is started, so groups start in plan order (the first N at once, the next
        // when a worker is free). Taking it inside the coroutine would let any waiting group win the free worker.
        val reports = coroutineScope { parts.map { p -> gate.acquire(); async(Dispatchers.IO) { try { runOne(p) } finally { gate.release() } } }.awaitAll() }
        // stable sort keeps group (= plan) order inside each iteration
        val items = reports.flatMap { it.items }.sortedBy { it.iteration }
        val first = reports.minBy { it.startedAtEpochMs }
        return first.copy(items = items)
    }
}

package lh.cli

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import lh.mock.LogEntry
import lh.mock.MockManager
import lh.mock.MockStartException
import lh.mock.MockStatus
import lh.script.quickjs.QuickJsScriptEngine
import java.io.PrintStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One background mock: what `lh mock status|stop|logs` need to find and verify the process. */
@Serializable
data class MockEntry(
    val name: String,
    val pid: Long,
    /** Epoch millis at which the OS started the process; guards against a recycled pid being mistaken for the mock. */
    val processStart: Long,
    val startedAt: Long,
    val host: String,
    val port: Int,
    val baseUrl: String,
    val file: String,
    val log: String,
)

/**
 * `~/.lighthouse/run/mocks.json` (or `$LH_HOME/run/mocks.json`): the daemon registry. Writes are atomic and guarded by
 * a file lock so concurrent `start`/`stop` calls and exiting daemons do not clobber each other.
 */
class MockRegistry(val home: Path = defaultHome()) {
    private val dir = home.resolve("run")
    private val file = dir.resolve("mocks.json")
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    fun logFile(name: String): Path = dir.resolve(name.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".log")

    fun list(): List<MockEntry> = locked { read() }

    fun get(name: String): MockEntry? = list().firstOrNull { it.name == name }

    fun put(entry: MockEntry) { locked { write(read().filterNot { it.name == entry.name } + entry) } }

    fun remove(name: String, pid: Long? = null) { locked { write(read().filterNot { it.name == name && (pid == null || it.pid == pid) }) } }

    /** Entries whose process is gone are dropped; returns the live ones. */
    fun live(): List<MockEntry> = locked {
        val all = read()
        val alive = all.filter { isAlive(it) }
        if (alive.size != all.size) write(alive)
        alive
    }

    private fun read(): List<MockEntry> =
        if (Files.isRegularFile(file)) runCatching { json.decodeFromString<List<MockEntry>>(Files.readString(file)) }.getOrDefault(emptyList()) else emptyList()

    private fun write(entries: List<MockEntry>) {
        val tmp = Files.createTempFile(dir, "mocks", ".tmp")
        Files.writeString(tmp, json.encodeToString(entries))
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun <T> locked(block: () -> T): T {
        Files.createDirectories(dir)
        FileChannel.open(dir.resolve("mocks.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { ch ->
            ch.lock().use { return block() }
        }
    }

    companion object {
        fun defaultHome(env: Map<String, String> = System.getenv()): Path =
            env["LH_HOME"]?.takeIf { it.isNotBlank() }?.let(Path::of) ?: Path.of(System.getProperty("user.home"), ".lighthouse")

        fun isAlive(e: MockEntry): Boolean {
            val h = ProcessHandle.of(e.pid).orElse(null) ?: return false
            if (!h.isAlive) return false
            val start = h.info().startInstant().orElse(null) ?: return true
            return kotlin.math.abs(start.toEpochMilli() - e.processStart) < 2_000
        }
    }
}

/** Runs mocks inside this process: a [MockManager] plus the optional JS engine for handler routes. */
class MockHost(allowScripts: Boolean, watch: Boolean = true) : AutoCloseable {
    private val js: QuickJsScriptEngine? = if (allowScripts) runCatching { QuickJsScriptEngine(poolSize = 2) }.getOrNull() else null
    val manager = MockManager(js, watchFiles = watch)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Starts the mock at [file]; failures (bad file, port in use) surface as [ConfigError] with the engine's remedy text. */
    fun start(file: Path): MockStatus = try {
        manager.start(file)
    } catch (e: MockStartException) {
        throw ConfigError(e.message ?: "cannot start mock $file")
    }

    /** Starts an in-memory definition (generated from examples, or a file with command-line overrides); no hot reload. */
    fun start(def: lh.mock.MockDef, baseDir: Path): MockStatus = try {
        manager.start(def, baseDir)
    } catch (e: MockStartException) {
        throw ConfigError(e.message ?: "cannot start mock ${def.name}")
    }

    /** Prints one line per served request to [out]. */
    fun printRequests(name: String, out: PrintStream) {
        scope.launch { manager.log(name).events.collect { out.println(formatLogLine(it)); out.flush() } }
    }

    override fun close() {
        scope.cancel()
        runCatching { manager.close() }
        runCatching { js?.close() }
    }

    companion object {
        private val clock = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault())
        fun formatLogLine(e: LogEntry): String =
            "${clock.format(e.time)} ${e.method} ${e.path}${if (e.query.isNotEmpty()) "?${e.query}" else ""} -> " +
                "${e.fault?.let { "fault:${it.name.lowercase()}" } ?: e.status ?: "-"} ${if (e.matched) e.route ?: "(route)" else "(no route)"} ${e.durationMs}ms"
    }
}

/** Implementation of `lh mock …` without Clikt, so it can be tested in-process. */
object MockService {
    /** Foreground `lh mock run`: serves until [stop] is released (Ctrl+C in the real command). Returns the exit code. */
    fun serve(
        file: Path, out: PrintStream, err: PrintStream, stop: CountDownLatch, daemon: Boolean = false, watch: Boolean = true, registry: MockRegistry? = null, done: CountDownLatch? = null,
        options: MockRunOptions = MockRunOptions(), started: ((MockStatus) -> Unit)? = null,
    ): Int {
        try { return serveInner(file, out, err, stop, daemon, watch, registry, options, started) } finally { done?.countDown() }
    }

    private fun serveInner(file: Path, out: PrintStream, err: PrintStream, stop: CountDownLatch, daemon: Boolean, watch: Boolean, registry: MockRegistry?, options: MockRunOptions, started: ((MockStatus) -> Unit)?): Int {
        // null = the mock file is served as it is (hot reload on); otherwise an in-memory definition
        val prepared = MockSources.prepare(file, options, err)
        MockHost(allowScripts = true, watch = watch && prepared == null).use { host ->
            if (daemon) {
                val reg = registry ?: MockRegistry()
                val name = prepared?.def?.name ?: runCatching { lh.mock.MockLoader.load(file.toAbsolutePath().normalize()).name }.getOrNull()
                if (name != null) reg.live().firstOrNull { it.name == name }?.let { throw ConfigError("mock '$name' is already running (pid ${it.pid}); run `lh mock stop $name` first") }
            }
            val status = if (prepared == null) host.start(file) else host.start(prepared.def, prepared.baseDir)
            if (status.host == "0.0.0.0" || status.host == "::") err.println("warning: mock '${status.name}' listens on ${status.host} and is reachable from the network")
            val sessionMock = status.baseUrl.orEmpty().let { !it.startsWith("http") }
            err.println("mock '${status.name}' serving ${status.routes} ${if (sessionMock) "session state(s)" else "route(s)"} at ${status.baseUrl} (Ctrl+C to stop)")
            MockSources.announceTls(status, options, err)
            started?.invoke(status)
            host.printRequests(status.name, out)
            var registered: MockEntry? = null
            if (daemon) {
                val reg = registry ?: MockRegistry()
                val self = ProcessHandle.current()
                registered = MockEntry(
                    status.name, self.pid(), self.info().startInstant().map(Instant::toEpochMilli).orElse(System.currentTimeMillis()), System.currentTimeMillis(),
                    status.host, status.port, status.baseUrl.orEmpty(), file.toAbsolutePath().normalize().toString(), reg.logFile(status.name).toString(),
                )
                reg.put(registered)
            }
            try { stop.await() } finally {
                registered?.let { (registry ?: MockRegistry()).remove(it.name, it.pid) }
            }
        }
        return ExitCodes.OK
    }

    /** `lh mock start`: spawn a detached JVM of this same application running `mock run --daemon`, wait until it registers. */
    fun start(file: Path, out: PrintStream, registry: MockRegistry = MockRegistry(), timeoutMs: Long = 20_000, options: MockRunOptions = MockRunOptions()): Int {
        val abs = file.toAbsolutePath().normalize()
        val def = MockSources.prepare(abs, options, java.io.PrintStream(java.io.OutputStream.nullOutputStream()))?.def
            ?: try { lh.mock.MockLoader.load(abs) } catch (e: lh.mock.MockConfigException) { throw ConfigError("cannot start ${abs.fileName}:\n${e.message}") }
            catch (e: java.io.IOException) { throw ConfigError("cannot read $abs: ${e.message}") }
        registry.live().firstOrNull { it.name == def.name }?.let { throw ConfigError("mock '${def.name}' is already running (pid ${it.pid}) at ${it.baseUrl}") }

        val java = Path.of(System.getProperty("java.home"), "bin", if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java").toString()
        val logFile = registry.logFile(def.name)
        Files.createDirectories(logFile.parent)
        val command = listOf(java, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), "lh.cli.MainKt", "mock", "run", "--daemon") + options.toArgs() + abs.toString()
        val pb = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.to(logFile.toFile()))
        pb.environment()["LH_HOME"] = registry.home.toString()
        val process = pb.start()
        process.outputStream.close() // no stdin: the daemon must never wait for input

        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            registry.list().firstOrNull { it.name == def.name && it.pid == process.pid() }?.let {
                out.println("mock '${it.name}' started (pid ${it.pid}) at ${it.baseUrl}; logs: lh mock logs ${it.name}")
                return ExitCodes.OK
            }
            if (!process.isAlive) {
                val tail = runCatching { Files.readAllLines(logFile).takeLast(15).joinToString("\n") }.getOrDefault("")
                throw ConfigError("mock '${def.name}' failed to start (exit ${process.exitValue()}):\n$tail")
            }
            Thread.sleep(50)
        }
        process.destroyForcibly()
        throw ConfigError("mock '${def.name}' did not become ready within ${timeoutMs / 1000}s; see $logFile")
    }

    fun stop(names: List<String>, all: Boolean, out: PrintStream, registry: MockRegistry = MockRegistry()): Int {
        val live = registry.live()
        val targets = if (all) live else names.map { n -> live.firstOrNull { it.name == n } ?: throw CliError("no running mock named '$n' (see `lh mock status`)") }
        if (targets.isEmpty()) { out.println("no mocks running"); return ExitCodes.OK }
        for (e in targets) {
            val h = ProcessHandle.of(e.pid).orElse(null)
            if (h != null) {
                // Children first-listed, then the process: on Windows a child can outlive its parent and keep the log file open.
                val family = runCatching { h.descendants().toList() }.getOrDefault(emptyList()) + h
                h.destroy()
                val ended = runCatching { h.onExit().get(5, TimeUnit.SECONDS) }.isSuccess
                if (!ended) h.destroyForcibly()
                family.forEach { if (it.isAlive) it.destroyForcibly() }
                // Return only when they are gone, so the caller can delete or reuse the mock's files and port at once.
                family.forEach { runCatching { it.onExit().get(5, TimeUnit.SECONDS) } }
            }
            registry.remove(e.name, e.pid)
            out.println("stopped mock '${e.name}' (pid ${e.pid})")
        }
        return ExitCodes.OK
    }

    fun status(out: PrintStream, registry: MockRegistry = MockRegistry()): Int {
        val live = registry.live()
        if (live.isEmpty()) { out.println("no mocks running"); return ExitCodes.OK }
        val now = System.currentTimeMillis()
        out.println("NAME".padEnd(20) + "PID".padEnd(9) + "UPTIME".padEnd(10) + "URL".padEnd(30) + "FILE")
        live.forEach { e -> out.println(e.name.padEnd(20) + e.pid.toString().padEnd(9) + uptime((now - e.startedAt) / 1000).padEnd(10) + e.baseUrl.padEnd(30) + e.file) }
        return ExitCodes.OK
    }

    /** Prints the last [lines] lines of the mock's request log; with [follow] keeps printing until [stop] is released. */
    fun logs(name: String, lines: Int, follow: Boolean, out: PrintStream, stop: CountDownLatch = CountDownLatch(1), registry: MockRegistry = MockRegistry()): Int {
        val entry = registry.get(name)
        val file = entry?.let { Path.of(it.log) } ?: registry.logFile(name).takeIf { Files.isRegularFile(it) } ?: throw CliError("no log for mock '$name' (see `lh mock status`)")
        if (!Files.isRegularFile(file)) throw CliError("log file not found: $file")
        var all = Files.readAllLines(file)
        all.takeLast(lines).forEach(out::println)
        var printed = all.size
        while (follow && !stop.await(300, TimeUnit.MILLISECONDS)) {
            all = runCatching { Files.readAllLines(file) }.getOrDefault(all)
            if (all.size > printed) { all.drop(printed).forEach(out::println); printed = all.size; out.flush() }
        }
        return ExitCodes.OK
    }

    private fun uptime(seconds: Long): String = when {
        seconds < 60 -> "${seconds}s"; seconds < 3600 -> "${seconds / 60}m${seconds % 60}s"; else -> "${seconds / 3600}h${seconds % 3600 / 60}m"
    }
}

/** A user-facing failure that maps to exit code 2 (runtime/usage) rather than 3. */
class CliError(message: String) : com.github.ajalt.clikt.core.CliktError(message)

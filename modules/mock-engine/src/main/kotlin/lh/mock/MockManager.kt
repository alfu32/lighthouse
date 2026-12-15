package lh.mock

import java.io.IOException
import java.net.BindException
import java.net.ServerSocket
import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import lh.script.ScriptEngine
import lh.session.ProtocolLibrary

/** A mock could not be started; [message] is written for end users and includes remedies. */
class MockStartException(message: String, cause: Throwable? = null, val suggestedPort: Int? = null) : RuntimeException(message, cause)

enum class MockState { RUNNING, STOPPED, FAILED }

data class MockStatus(
    val name: String,
    val state: MockState,
    val host: String,
    val port: Int,
    val baseUrl: String?,
    val routes: Int,
    val requestsServed: Long,
    val source: Path?,
    val startedAt: Instant?,
    /** Last start/reload problem; cleared by a successful reload. */
    val lastError: String?,
    /** True when the listener is HTTPS. */
    val tls: Boolean = false,
    /** PEM of the served leaf certificate (HTTPS only): what a client has to trust. */
    val certificatePem: String? = null,
    /** True when [certificatePem] was generated at start (self-signed), false when it was read from the mock's cert file. */
    val certificateGenerated: Boolean = false,
)

sealed interface ManagerEvent {
    val name: String
    data class Started(override val name: String, val port: Int) : ManagerEvent
    data class Stopped(override val name: String) : ManagerEvent
    data class Reloaded(override val name: String, val routes: Int, val restarted: Boolean) : ManagerEvent
    data class ReloadFailed(override val name: String, val error: String) : ManagerEvent
}

/**
 * Starts, stops and hot-reloads multiple mocks (on-screen panel and headless daemon share this).
 * [scriptEngine] is optional; routes with JS handlers answer 501 without it.
 */
class MockManager(
    private val scriptEngine: ScriptEngine? = null,
    private val serverFactory: MockHttpServerFactory = RawHttpServerFactory,
    private val logCapacity: Int = 1000,
    private val watchFiles: Boolean = true,
    private val reloadDebounceMs: Long = 150,
) : AutoCloseable {

    private class Entry(
        @Volatile var def: MockDef,
        val baseDir: Path,
        val source: Path?,
        val runtime: MockRuntime,
    ) {
        @Volatile var server: MockHttpServer? = null
        @Volatile var state: MockState = MockState.STOPPED
        @Volatile var lastError: String? = null
        @Volatile var startedAt: Instant? = null
        @Volatile var boundPort: Int = 0
        @Volatile var pending: ScheduledFuture<*>? = null
        @Volatile var tls: MockTlsMaterial? = null
        @Volatile var tlsDef: MockTlsDef? = null
    }

    private val lock = Any()
    private val entries = ConcurrentHashMap<String, Entry>()
    private val _events = MutableSharedFlow<ManagerEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<ManagerEvent> = _events

    private val scheduler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "lh-mock-reload").apply { isDaemon = true } }
    private var watcher: WatchService? = null
    private val watched = ConcurrentHashMap<WatchKey, Path>()

    // ---- lifecycle ----

    fun start(file: Path): MockStatus {
        val abs = file.toAbsolutePath().normalize()
        val def = try { MockLoader.load(abs) } catch (e: MockConfigException) { throw MockStartException("Cannot start ${abs.fileName}:\n${e.message}", e) }
        return start(def, abs.parent ?: Path.of("."), abs)
    }

    fun start(def: MockDef, baseDir: Path = Path.of(".").toAbsolutePath().normalize(), source: Path? = null): MockStatus {
        val problems = MockLoader.validate(def)
        if (problems.isNotEmpty()) throw MockStartException("Invalid mock '${def.name}':\n" + problems.joinToString("\n"))
        synchronized(lock) {
            val existing = entries[def.name]
            if (existing != null && existing.state == MockState.RUNNING) {
                throw MockStartException("Mock '${def.name}' is already running on ${def.host}:${existing.boundPort}. Stop it first or rename the mock.")
            }
            checkManagerConflict(def)
            val runtime = MockRuntime(def, baseDir, scriptEngine, RequestLog(logCapacity))
            val entry = Entry(def, baseDir, source, runtime)
            entries[def.name] = entry   // registered first so a failed bind stays visible as FAILED with its error
            bind(entry, def)
            if (watchFiles && source != null) watch(source, def.name)
            _events.tryEmit(ManagerEvent.Started(def.name, entry.boundPort))
            return statusOf(def.name, entry)
        }
    }

    fun stop(name: String): MockStatus {
        synchronized(lock) {
            val e = entries[name] ?: throw NoSuchElementException("No mock named '$name'")
            e.pending?.cancel(false)
            runCatching { e.server?.close() }
            e.server = null
            if (e.state != MockState.STOPPED) _events.tryEmit(ManagerEvent.Stopped(name))
            e.state = MockState.STOPPED
            return statusOf(name, e)
        }
    }

    fun stopAll() { entries.keys.toList().forEach { runCatching { stop(it) } } }

    /** Re-reads the mock's source file now (the same path hot reload takes). */
    fun reload(name: String): MockStatus {
        val e = entries[name] ?: throw NoSuchElementException("No mock named '$name'")
        reloadEntry(name, e)
        return statusOf(name, e)
    }

    /** Resets state, scenarios, counters and sequence cursors; clears the request log. */
    fun reset(name: String) {
        val e = entries[name] ?: throw NoSuchElementException("No mock named '$name'")
        e.runtime.reset(); e.runtime.log.clear()
    }

    fun status(name: String): MockStatus = entries[name]?.let { statusOf(name, it) } ?: throw NoSuchElementException("No mock named '$name'")
    fun statuses(): List<MockStatus> = entries.entries.sortedBy { it.key }.map { statusOf(it.key, it.value) }
    fun log(name: String): RequestLog = (entries[name] ?: throw NoSuchElementException("No mock named '$name'")).runtime.log
    fun runtime(name: String): MockRuntime = (entries[name] ?: throw NoSuchElementException("No mock named '$name'")).runtime
    /** Forgets a stopped mock (and its log). */
    fun remove(name: String) {
        synchronized(lock) {
            val e = entries[name] ?: return
            require(e.state != MockState.RUNNING) { "Mock '$name' is running; stop it first" }
            entries.remove(name)
        }
    }

    override fun close() {
        stopAll()
        scheduler.shutdownNow()
        runCatching { watcher?.close() }
    }

    // ---- binding and diagnostics ----

    private fun checkManagerConflict(def: MockDef) {
        if (def.port == 0) return
        entries.forEach { (n, e) ->
            if (n != def.name && e.state == MockState.RUNNING && e.boundPort == def.port && hostsOverlap(e.def.host, def.host)) {
                throw MockStartException("Port ${def.port} is already used by running mock '$n'. Choose another port for '${def.name}' (e.g. port: 0 for an automatic one), or stop '$n'.", null, freePort(def.host))
            }
        }
    }

    private fun hostsOverlap(a: String, b: String) = a == b || a == "0.0.0.0" || b == "0.0.0.0" || a == "::" || b == "::"

    private fun bind(entry: Entry, def: MockDef) {
        val tlsDef = def.tls?.takeIf { it.enabled } ?: if (def.session != null && SessionMockServer.needsTls(def.session!!)) MockTlsDef() else null
        val material = if (tlsDef == null) null else try {
            // a hot reload that keeps the same tls block keeps the generated certificate (clients already trust it)
            entry.tls?.takeIf { it.generated && tlsDef.cert == null && tlsDef == entry.tlsDef } ?: MockTls.material(tlsDef, def.host, entry.baseDir)
        } catch (e: Exception) {
            entry.state = MockState.FAILED
            entry.lastError = "TLS: ${e.message}"
            throw MockStartException("Cannot start mock '${def.name}': TLS: ${e.message}", e)
        }
        entry.tls = material
        entry.tlsDef = tlsDef
        val server = if (def.session != null) SessionMockServer(def.host, def.port, def.session!!, entry.runtime.log, material?.context)
            else (if (material != null) TlsHttpServerFactory(material.context) else serverFactory).create(def.host, def.port, entry.runtime)
        try {
            server.start()
        } catch (e: BindException) {
            val suggestion = freePort(def.host)
            val why = if (e.message?.contains("denied", true) == true || e.message?.contains("permission", true) == true)
                "Permission denied binding ${def.host}:${def.port} (ports below 1024 usually need elevated rights)."
            else "Port ${def.port} on ${def.host} is already in use by another process."
            entry.state = MockState.FAILED
            entry.lastError = why
            throw MockStartException("Cannot start mock '${def.name}': $why" + (suggestion?.let { " Free port available: $it. Set 'port: 0' in the mock file to pick one automatically." } ?: ""), e, suggestion)
        } catch (e: IOException) {
            entry.state = MockState.FAILED
            entry.lastError = e.message
            throw MockStartException("Cannot start mock '${def.name}' on ${def.host}:${def.port}: ${e.message}", e)
        }
        entry.server = server
        entry.boundPort = server.port
        entry.startedAt = Instant.now()
        entry.state = MockState.RUNNING
        entry.lastError = null
    }

    private fun sessionScheme(s: lh.model.SessionSpec) = s.transport.ifBlank { "tcp" }.lowercase()

    private fun freePort(host: String): Int? = runCatching { ServerSocket(0, 1, java.net.InetAddress.getByName(host)).use { it.localPort } }.getOrNull()

    private fun statusOf(name: String, e: Entry) = MockStatus(
        name = name, state = e.state, host = e.def.host, port = e.boundPort,
        baseUrl = if (e.state == MockState.RUNNING) "${e.def.session?.let { sessionScheme(it) } ?: if (e.tls != null) "https" else "http"}://${if (e.def.host == "0.0.0.0" || e.def.host == "::") "localhost" else e.def.host}:${e.boundPort}" else null,
        routes = e.def.session?.let { ProtocolLibrary.get(it.library.orEmpty())?.session?.states?.size ?: it.states.size } ?: e.runtime.routeCount, requestsServed = e.runtime.log.total, source = e.source, startedAt = e.startedAt, lastError = e.lastError,
        tls = e.tls != null, certificatePem = e.tls?.certificatePem, certificateGenerated = e.tls?.generated == true,
    )

    // ---- hot reload ----

    private fun reloadEntry(name: String, e: Entry) {
        val src = e.source ?: throw MockStartException("Mock '$name' was started from an in-memory definition and has no file to reload.")
        synchronized(lock) {
            val newDef = try { MockLoader.load(src) } catch (t: Throwable) {
                val msg = if (t is MockConfigException) t.message!! else (t.message ?: t.javaClass.name)
                e.lastError = "Reload failed, keeping previous routes:\n$msg"
                _events.tryEmit(ManagerEvent.ReloadFailed(name, msg))
                return
            }
            if (newDef.name != name) {
                val msg = "Mock name cannot change on reload (was '$name', now '${newDef.name}'). Stop and start it again."
                e.lastError = msg
                _events.tryEmit(ManagerEvent.ReloadFailed(name, msg))
                return
            }
            val needsRebind = e.state != MockState.RUNNING || newDef.host != e.def.host || (newDef.port != 0 && newDef.port != e.boundPort) || newDef.tls?.takeIf { it.enabled } != e.tlsDef || newDef.session != null
            e.runtime.swap(newDef)
            e.def = newDef
            if (needsRebind) {
                runCatching { e.server?.close() }
                e.server = null
                try {
                    bind(e, if (newDef.session != null && newDef.port == 0 && e.boundPort != 0) newDef.copy(port = e.boundPort) else newDef)
                } catch (t: MockStartException) {
                    _events.tryEmit(ManagerEvent.ReloadFailed(name, t.message ?: "rebind failed"))
                    return
                }
            }
            e.lastError = null
            _events.tryEmit(ManagerEvent.Reloaded(name, e.runtime.routeCount, needsRebind))
        }
    }

    private fun watch(source: Path, name: String) {
        val ws = watcher ?: synchronized(this) {
            watcher ?: FileSystems.getDefault().newWatchService().also { w ->
                watcher = w
                Thread({ pump(w) }, "lh-mock-watch").apply { isDaemon = true }.start()
            }
        }
        val dir = source.parent ?: return
        if (watched.values.none { it == dir }) {
            runCatching { watched[dir.register(ws, ENTRY_MODIFY, ENTRY_CREATE)] = dir }
        }
    }

    private fun pump(ws: WatchService) {
        try {
            while (true) {
                val key = ws.take()
                val dir = watched[key]
                if (dir != null) {
                    for (ev in key.pollEvents()) {
                        val changed = (ev.context() as? Path)?.let { dir.resolve(it).normalize() } ?: continue
                        entries.forEach { (name, e) -> if (e.source == changed) schedule(name, e) }
                    }
                }
                if (!key.reset()) watched.remove(key)
            }
        } catch (_: ClosedWatchServiceException) { } catch (_: InterruptedException) { }
    }

    private fun schedule(name: String, e: Entry) {
        e.pending?.cancel(false)
        e.pending = try { scheduler.schedule({ runCatching { reloadEntry(name, e) } }, reloadDebounceMs, TimeUnit.MILLISECONDS) } catch (_: Exception) { null }
    }
}

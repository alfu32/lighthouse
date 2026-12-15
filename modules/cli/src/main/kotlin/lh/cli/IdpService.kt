package lh.cli

import lh.auth.BrowserLauncher
import lh.idp.IdpConfig
import lh.idp.MockIdp
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** `lh mock idp` and `lh run --with-idp`: the mock OAuth 2.0 / OIDC provider (modules/mock-idp) behind the CLI. */
/** TLS options of `lh mock idp` (same meaning as the mock server's): [tls] generates a self-signed certificate, [cert] + [key] serve your own, [exportCert] writes the served certificate. */
data class IdpTlsOptions(val tls: Boolean = false, val cert: Path? = null, val key: Path? = null, val exportCert: Path? = null) {
    val any: Boolean get() = tls || cert != null || key != null

    /** Command line words that reproduce these options (for the detached process). */
    fun toArgs(): List<String> = buildList {
        if (tls) add("--tls")
        cert?.let { add("--tls-cert"); add(it.toAbsolutePath().normalize().toString()) }
        key?.let { add("--tls-key"); add(it.toAbsolutePath().normalize().toString()) }
        exportCert?.let { add("--export-cert"); add(it.toAbsolutePath().normalize().toString()) }
    }
}

object IdpService {
    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault())

    fun load(file: Path?, port: Int?, tls: IdpTlsOptions? = null): IdpConfig {
        if (tls != null && (tls.cert == null) != (tls.key == null)) throw ConfigError("--tls-cert and --tls-key go together")
        if (tls?.exportCert != null && tls.any.not() && !loadRaw(file).let { it.tls?.enabled == true }) throw ConfigError("--export-cert needs an HTTPS IdP (add --tls or a tls: block)")
        val base = loadRaw(file).let { c ->
            when {
                tls?.cert != null && tls.key != null ->
                    c.copy(tls = lh.mock.MockTlsDef(cert = tls.cert.toAbsolutePath().normalize().toString(), key = tls.key.toAbsolutePath().normalize().toString()))
                tls?.tls == true && c.tls?.enabled != true -> c.copy(tls = lh.mock.MockTlsDef())
                else -> c
            }
        }
        return if (port != null) base.copy(port = port) else base
    }

    private fun loadRaw(file: Path?): IdpConfig = run {
        if (file == null) IdpConfig() else {
            if (!Files.isRegularFile(file)) throw ConfigError("IdP config not found: $file")
            try { IdpConfig.load(file) } catch (e: Exception) { throw ConfigError("cannot read IdP config $file: ${e.message?.lineSequence()?.firstOrNull()}") }
        }
    }

    /** [baseDir]: where a relative `tls.cert` / `tls.key` of the config starts (the config file's folder). */
    fun startIdp(config: IdpConfig, baseDir: Path = Path.of("").toAbsolutePath()): MockIdp = try { MockIdp.start(config, baseDir = baseDir) } catch (e: java.io.IOException) {
        throw ConfigError("cannot start the mock IdP on ${config.host}:${config.port}: ${e.message}")
    } catch (e: IllegalArgumentException) { throw ConfigError("invalid IdP config: ${e.message}") }

    /** Prints what a client needs to talk to an HTTPS IdP and writes the certificate when [IdpTlsOptions.exportCert] is set. */
    fun announceTls(idp: MockIdp, o: IdpTlsOptions?, err: PrintStream) {
        val m = idp.tlsMaterial ?: run {
            if (o?.exportCert != null) throw ConfigError("--export-cert needs an HTTPS IdP (add --tls or a tls: block)")
            return
        }
        err.println("TLS: HTTPS, certificate SHA-256 ${m.sha256}")
        if (m.generated) err.println("TLS: self-signed certificate generated for this run; clients must trust it (lh run --cacert FILE with --export-cert FILE, or --insecure)")
        o?.exportCert?.let { f ->
            f.toAbsolutePath().parent?.let(Files::createDirectories)
            Files.writeString(f, m.certificatePem)
            err.println("TLS: certificate written to $f")
        }
    }

    /** Variables a collection can use: `{{idp.issuer}}`, `{{idp.token_url}}`, ... */
    fun variables(idp: MockIdp): Map<String, String> {
        val e = idp.endpoints
        return linkedMapOf(
            "idp.url" to idp.baseUrl, "idp.issuer" to e.issuer, "idp.discovery_url" to e.discovery, "idp.authorization_url" to e.authorization,
            "idp.token_url" to e.token, "idp.userinfo_url" to e.userinfo, "idp.jwks_url" to e.jwks, "idp.introspection_url" to e.introspection,
            "idp.revocation_url" to e.revocation, "idp.end_session_url" to e.endSession, "idp.device_authorization_url" to e.deviceAuthorization,
        )
    }

    fun describe(idp: MockIdp, out: PrintStream) {
        val e = idp.endpoints
        out.println("mock IdP serving at ${idp.baseUrl}")
        listOf(
            "issuer" to e.issuer, "discovery" to e.discovery, "authorization" to e.authorization, "token" to e.token, "userinfo" to e.userinfo, "jwks" to e.jwks,
            "introspection" to e.introspection, "revocation" to e.revocation, "end session" to e.endSession,
            "device authorization" to e.deviceAuthorization, "device verification" to e.deviceVerification,
        ).forEach { (k, v) -> out.println("  ${k.padEnd(21)} $v") }
        val c = idp.config
        out.println("  clients: ${c.clients.joinToString(", ") { it.id }.ifEmpty { "(none configured)" }}")
        out.println("  users:   ${c.users.joinToString(", ") { it.username }.ifEmpty { "(none configured)" }}${c.usersFile?.let { " + $it" } ?: ""}")
        if (c.autoApprove) out.println("  auto-approve: on (user: ${c.autoApproveUser ?: c.users.firstOrNull()?.username ?: "first user"}); no login page is shown")
        else out.println("  auto-approve: off (the login page is shown at the authorization endpoint)")
        if (c.host == "0.0.0.0" || c.host == "::") out.println("warning: the IdP listens on ${c.host} and issues tokens to anyone who can reach it")
    }

    /**
     * Foreground `lh mock idp`: serves until [stop] is released; every request is printed to [out].
     * With [daemon] it registers in the mock registry so `lh mock status|stop|logs` manage it like any other mock.
     */
    fun serve(file: Path?, port: Int?, name: String, out: PrintStream, err: PrintStream, stop: CountDownLatch, daemon: Boolean = false, registry: MockRegistry? = null, done: CountDownLatch? = null, started: ((MockIdp) -> Unit)? = null, tlsOptions: IdpTlsOptions? = null): Int {
        try {
            val reg = if (daemon) registry ?: MockRegistry() else null
            reg?.live()?.firstOrNull { it.name == name }?.let { throw ConfigError("'$name' is already running (pid ${it.pid}); run `lh mock stop $name` first") }
            startIdp(load(file, port, tlsOptions), file?.toAbsolutePath()?.parent ?: Path.of("").toAbsolutePath()).use { idp ->
                describe(idp, err)
                announceTls(idp, tlsOptions, err)
                err.println("(Ctrl+C to stop)")
                var registered: MockEntry? = null
                if (reg != null) {
                    val self = ProcessHandle.current()
                    registered = MockEntry(
                        name, self.pid(), self.info().startInstant().map(Instant::toEpochMilli).orElse(System.currentTimeMillis()), System.currentTimeMillis(),
                        idp.config.host, idp.port, idp.baseUrl, file?.toAbsolutePath()?.normalize()?.toString() ?: "(defaults)", reg.logFile(name).toString(),
                    )
                    reg.put(registered)
                }
                started?.invoke(idp)
                try {
                    var printed = 0
                    while (true) {
                        val released = stop.await(150, TimeUnit.MILLISECONDS)
                        val all = idp.requests
                        // the log is capped: when it wrapped, print from the start of what is left
                        if (all.size < printed) printed = 0
                        all.drop(printed).forEach { out.println("${clock.format(Instant.ofEpochMilli(it.atMs))} ${it.method} ${it.path} -> ${it.status}") }
                        printed = all.size
                        out.flush()
                        if (released) break
                    }
                } finally { registered?.let { reg?.remove(it.name, it.pid) } }
            }
            return ExitCodes.OK
        } finally { done?.countDown() }
    }

    /** `lh mock idp --detach`: a detached JVM of this application running `mock idp --daemon`. */
    fun start(file: Path?, port: Int?, name: String, out: PrintStream, registry: MockRegistry = MockRegistry(), timeoutMs: Long = 20_000, tlsOptions: IdpTlsOptions? = null): Int {
        load(file, port, tlsOptions) // fail early on a bad config
        registry.live().firstOrNull { it.name == name }?.let { throw ConfigError("'$name' is already running (pid ${it.pid}) at ${it.baseUrl}") }
        val java = Path.of(System.getProperty("java.home"), "bin", if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java").toString()
        val logFile = registry.logFile(name)
        Files.createDirectories(logFile.parent)
        val command = buildList {
            add(java); add("--enable-native-access=ALL-UNNAMED"); add("-cp"); add(System.getProperty("java.class.path")); add("lh.cli.MainKt")
            add("mock"); add("idp"); add("--daemon"); add("--name"); add(name)
            if (file != null) { add("--config"); add(file.toAbsolutePath().normalize().toString()) }
            if (port != null) { add("--port"); add(port.toString()) }
            tlsOptions?.let { addAll(it.toArgs()) }
        }
        val pb = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.to(logFile.toFile()))
        pb.environment()["LH_HOME"] = registry.home.toString()
        val process = pb.start()
        process.outputStream.close()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            registry.list().firstOrNull { it.name == name && it.pid == process.pid() }?.let {
                out.println("mock IdP '${it.name}' started (pid ${it.pid}) at ${it.baseUrl}; logs: lh mock logs ${it.name}; stop: lh mock stop ${it.name}")
                return ExitCodes.OK
            }
            if (!process.isAlive) {
                val tail = runCatching { Files.readAllLines(logFile).takeLast(15).joinToString("\n") }.getOrDefault("")
                throw ConfigError("mock IdP '$name' failed to start (exit ${process.exitValue()}):\n$tail")
            }
            Thread.sleep(50)
        }
        process.destroyForcibly()
        throw ConfigError("mock IdP '$name' did not become ready within ${timeoutMs / 1000}s; see $logFile")
    }
}

/**
 * "Browser" for `lh run --with-idp`: when the authorization URL points at the in-process mock IdP (which auto-approves),
 * follow the redirects ourselves so the loopback listener receives the code. Anything else goes to [fallback].
 */
class MockIdpBrowser(private val idp: MockIdp, private val fallback: BrowserLauncher) : BrowserLauncher {
    override fun open(url: String): Boolean {
        val base = idp.baseUrl.trimEnd('/')
        val issuer = idp.endpoints.authorization.substringBefore("?")
        if (!(url.startsWith("$base/") || url.startsWith(issuer)) || !idp.config.autoApprove) return fallback.open(url)
        Thread.ofVirtual().name("lh-idp-browser").start {
            runCatching {
                // this "browser" only talks to its own in-process IdP: its own certificate is accepted, nothing else is
                val b = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).connectTimeout(Duration.ofSeconds(5))
                if (idp.tlsMaterial != null) b.sslContext(lh.tls.TlsTrust.cached(lh.model.TlsPolicy(verify = false)).sslContext)
                b.build().use { c ->
                    c.send(HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(15)).GET().build(), HttpResponse.BodyHandlers.discarding())
                }
            }
        }
        return true
    }
}

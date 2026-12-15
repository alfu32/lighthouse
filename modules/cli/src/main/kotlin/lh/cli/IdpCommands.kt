package lh.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MockIdpCommand : CliktCommand(name = "idp") {
    override fun help(context: Context) = "Serve a mock OAuth 2.0 / OpenID Connect provider (discovery, JWKS, authorize, token, device, userinfo, introspection)"
    private val config by option("--config", "-c", help = "IdP config (YAML: clients, users, scopes, token lifetimes); defaults when omitted").path(mustExist = true, canBeDir = false)
    private val port by option("--port", "-p", help = "listen port (overrides the config; 0 picks a free one)").int()
    private val detach by option("--detach", help = "run in the background; manage with `lh mock status|stop|logs`").flag()
    private val name by option("--name", help = "name in the background registry").default("idp")
    private val daemon by option("--daemon", help = "register in the background registry (used by --detach)").flag()
    private val tls by option("--tls", help = "serve HTTPS with a generated self-signed certificate (issuer and endpoints become https://)").flag()
    private val tlsCert by option("--tls-cert", help = "serve HTTPS with this PEM certificate (chain)").path(mustExist = true, canBeDir = false)
    private val tlsKey by option("--tls-key", help = "unencrypted PKCS#8 private key for --tls-cert").path(mustExist = true, canBeDir = false)
    private val exportCert by option("--export-cert", help = "write the served certificate (PEM) to this file so clients can trust it (lh run --cacert FILE)").path()

    private fun tlsOptions() = IdpTlsOptions(tls, tlsCert, tlsKey, exportCert).takeIf { it.any || it.exportCert != null }

    override fun run() {
        if (detach) { IdpService.start(config, port, name, System.out, tlsOptions = tlsOptions()); return }
        val stop = CountDownLatch(1); val done = CountDownLatch(1)
        val hook = Thread({ stop.countDown(); done.await(5, TimeUnit.SECONDS) }, "lh-shutdown")
        Runtime.getRuntime().addShutdownHook(hook)
        val code = try { IdpService.serve(config, port, name, System.out, System.err, stop, daemon, done = done, tlsOptions = tlsOptions()) } finally { runCatching { Runtime.getRuntime().removeShutdownHook(hook) } }
        if (code != 0) throw ProgramResult(code)
    }
}

/** Options shared by `lh mock run` and `lh mock start`. */
class MockOverrides : com.github.ajalt.clikt.parameters.groups.OptionGroup(name = "Overrides") {
    private val fromExamples by option("--from-examples", help = "serve the saved examples of a collection folder, or the documented responses of an OpenAPI/Postman/Insomnia file").flag()
    private val port by option("--port", "-p", help = "listen port (overrides the file; 0 picks a free one)").int()
    private val name by option("--name", help = "mock name (overrides the file)")
    private val tls by option("--tls", help = "serve HTTPS with a generated self-signed certificate").flag()
    private val tlsCert by option("--tls-cert", help = "serve HTTPS with this PEM certificate (chain)").path(mustExist = true, canBeDir = false)
    private val tlsKey by option("--tls-key", help = "unencrypted PKCS#8 private key for --tls-cert").path(mustExist = true, canBeDir = false)
    private val exportCert by option("--export-cert", help = "write the served certificate (PEM) to this file so clients can trust it").path()
    fun toOptions() = MockRunOptions(fromExamples, port, name, tls, tlsCert, tlsKey, exportCert)
}

class MockGenerate : CliktCommand(name = "generate") {
    override fun help(context: Context) = "Write a *.mock.yaml built from the saved examples of a collection (or the responses of an OpenAPI/Postman/Insomnia document)"
    private val source by argument("source", help = "collection folder or importable document").path(mustExist = true)
    private val out by option("--out", "-o", help = "file to write (stdout when omitted)").path()
    override fun run() {
        val r = MockSources.fromExamples(source.toAbsolutePath().normalize())
        r.skipped.forEach { echo("note: $it", err = true) }
        if (r.def.routes.isEmpty()) throw ConfigError("no saved examples in $source")
        val yaml = lh.mock.ExampleMocks.toYaml(r.def)
        val o = out
        if (o != null) { o.toAbsolutePath().parent?.let(java.nio.file.Files::createDirectories); java.nio.file.Files.writeString(o, yaml); echo("wrote $o (${r.def.routes.size} route(s))", err = true) } else echo(yaml, trailingNewline = false)
    }
}

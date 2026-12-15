package lh.cli

import lh.mock.ExampleMocks
import lh.mock.MockDef
import lh.mock.MockStatus
import lh.mock.MockTlsDef
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

/** Command-line overrides of `lh mock run|start`. With all defaults the mock file is served untouched (hot reload on). */
data class MockRunOptions(
    /** Build the mock from saved examples: [MockSources.fromExamples]. */
    val fromExamples: Boolean = false,
    val port: Int? = null,
    val name: String? = null,
    /** Serve HTTPS with a generated self-signed certificate. */
    val tls: Boolean = false,
    /** Serve HTTPS with this PEM certificate chain and PKCS#8 key. */
    val tlsCert: Path? = null,
    val tlsKey: Path? = null,
    /** Write the served certificate (PEM) here so a client can trust it. */
    val exportCert: Path? = null,
) {
    val overrides: Boolean get() = fromExamples || port != null || name != null || tls || tlsCert != null || tlsKey != null

    fun toArgs(): List<String> = buildList {
        if (fromExamples) add("--from-examples")
        port?.let { add("--port"); add(it.toString()) }
        name?.let { add("--name"); add(it) }
        if (tls) add("--tls")
        tlsCert?.let { add("--tls-cert"); add(it.toAbsolutePath().normalize().toString()) }
        tlsKey?.let { add("--tls-key"); add(it.toAbsolutePath().normalize().toString()) }
        exportCert?.let { add("--export-cert"); add(it.toAbsolutePath().normalize().toString()) }
    }
}

object MockSources {
    class Prepared(val def: MockDef, val baseDir: Path)

    /** Null when [source] is a plain mock file without overrides. */
    fun prepare(source: Path, o: MockRunOptions, err: PrintStream): Prepared? {
        if ((o.tlsCert == null) != (o.tlsKey == null)) throw ConfigError("--tls-cert and --tls-key go together")
        val abs = source.toAbsolutePath().normalize()
        val base: MockDef
        val baseDir: Path
        if (o.fromExamples) {
            val r = fromExamples(abs)
            r.skipped.forEach { err.println("note: $it") }
            if (r.def.routes.isEmpty()) throw ConfigError("no saved examples in $source: nothing to serve (save a response as an example, or import an OpenAPI document that documents responses)")
            base = r.def
            baseDir = if (Files.isDirectory(abs)) abs else abs.parent ?: Path.of(".")
        } else {
            if (Files.isDirectory(abs)) throw ConfigError("$source is a folder; use --from-examples to serve the saved examples of a collection")
            if (!o.overrides) return null
            base = try { lh.mock.MockLoader.load(abs) } catch (e: lh.mock.MockConfigException) { throw ConfigError("cannot start ${abs.fileName}:\n${e.message}") }
                catch (e: java.io.IOException) { throw ConfigError("cannot read $abs: ${e.message}") }
            baseDir = abs.parent ?: Path.of(".")
            err.println("note: command-line overrides are in effect; the mock file is not hot-reloaded")
        }
        var def = base
        o.name?.let { def = def.copy(name = it) }
        o.port?.let { def = def.copy(port = it) }
        val cert = o.tlsCert; val key = o.tlsKey
        if (cert != null && key != null) def = def.copy(tls = MockTlsDef(cert = cert.toAbsolutePath().normalize().toString(), key = key.toAbsolutePath().normalize().toString()))
        else if (o.tls && def.tls?.enabled != true) def = def.copy(tls = MockTlsDef())
        return Prepared(def, baseDir)
    }

    /** [source] is a collection folder, or any importable document (OpenAPI, Postman, Insomnia, Bruno) that carries examples. */
    fun fromExamples(source: Path): ExampleMocks.Result =
        try { lh.mock.ExampleCollections.fromSource(source) } catch (e: lh.mock.ExampleSourceException) { throw ConfigError(e.message ?: "cannot read $source") }

    fun announceTls(status: MockStatus, o: MockRunOptions, err: PrintStream) {
        val pem = status.certificatePem ?: run {
            if (o.exportCert != null) throw ConfigError("--export-cert needs an HTTPS mock (add --tls or a tls: block)")
            return
        }
        if (status.certificateGenerated) err.println("TLS: self-signed certificate generated for this run; clients must trust it (lh run --insecure, or add the exported certificate to the trusted list)")
        o.exportCert?.let { f ->
            f.toAbsolutePath().parent?.let(Files::createDirectories)
            Files.writeString(f, pem)
            err.println("TLS: certificate written to $f")
        }
    }
}

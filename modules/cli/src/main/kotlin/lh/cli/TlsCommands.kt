package lh.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import lh.exec.CertInfo
import lh.model.TlsConfig
import lh.model.TlsPolicy
import lh.storage.CollectionRepository
import lh.storage.TlsTarget
import lh.storage.TlsTrustStore
import lh.tls.CertFiles
import lh.tls.InspectResult
import lh.tls.TlsInspector
import lh.tls.TlsLayer
import lh.tls.TlsLayers
import lh.tls.TlsTrustReport
import lh.tls.TlsUserConfig
import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Command line TLS options shared by `lh run` and `lh tls` (FR-TLS-06). */
data class TlsCliOptions(
    val insecure: Boolean = false,
    val cacerts: List<Path> = emptyList(),
    val noSystemStore: Boolean = false,
)

/** `lh tls ...` and the TLS parts of `lh run` / `lh doctor` without Clikt: testable, returns exit codes. */
object TlsService {
    private val DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC)

    private fun truthy(v: String?) = v != null && v.trim().lowercase() in setOf("1", "true", "yes", "on")

    /** Flags plus `LH_TLS_INSECURE` and `LH_CACERT` (several files separated like PATH). Flags and environment add up. */
    fun withEnvironment(o: TlsCliOptions, env: Map<String, String>): TlsCliOptions = o.copy(
        insecure = o.insecure || truthy(env["LH_TLS_INSECURE"]),
        cacerts = o.cacerts + env["LH_CACERT"].orEmpty().split(File.pathSeparator).map { it.trim() }.filter { it.isNotEmpty() }.map(Path::of),
        noSystemStore = o.noSystemStore || truthy(env["LH_TLS_NO_SYSTEM_STORE"]),
    )

    /** The innermost ("command line") layer, or null when nothing was asked. Certificate files are checked here so a typo fails before any request. */
    fun overrideLayer(o: TlsCliOptions): TlsConfig? {
        for (f in o.cacerts) {
            try { CertFiles.loadEntry(f) } catch (e: IllegalArgumentException) { throw ConfigError("--cacert: ${e.message}") }
        }
        val c = TlsConfig(
            verify = if (o.insecure) false else null,
            useSystemStore = if (o.noSystemStore) false else null,
            trustedCerts = o.cacerts.map { it.toAbsolutePath().normalize().toString() },
        )
        return c.takeUnless { it.isEmpty() }
    }

    fun appLayer(env: Map<String, String>): TlsLayer {
        val file = TlsUserConfig.path(env)
        return try { TlsUserConfig.layer(file) } catch (e: IllegalArgumentException) { throw ConfigError(e.message ?: "cannot read $file") }
    }

    /** Layers of a command that is not tied to one request: app settings, the collection (when given), the command line. */
    fun layers(o: TlsCliOptions, env: Map<String, String>, collection: Path? = null): List<TlsLayer> = buildList {
        add(appLayer(env))
        if (collection != null) {
            val cfg = try { CollectionRepository().load(collection).config } catch (e: Exception) { throw ConfigError(e.message ?: "cannot read collection $collection") }
            cfg.tls?.let { add(TlsLayer(it, collection, "collection")) }
        }
        overrideLayer(o)?.let { add(TlsLayer(it, null, "command line")) }
    }

    fun policy(o: TlsCliOptions, env: Map<String, String>, collection: Path? = null): TlsPolicy =
        try { TlsLayers.resolve(layers(o, env, collection)) } catch (e: IllegalArgumentException) { throw ConfigError(e.message ?: "invalid TLS settings") }

    /** `--to app` (default) or `--to collection:<dir>` / `--to folder:<dir>:<folder path>`. */
    fun target(to: String?): TlsTarget {
        val t = to?.trim().orEmpty()
        return when {
            t.isEmpty() || t.equals("app", true) -> TlsTarget.App
            t.startsWith("collection:", true) -> TlsTarget.Collection(collectionDir(t.substringAfter(':')))
            t.startsWith("folder:", true) -> {
                val rest = t.substringAfter(':')
                // the folder path is everything after the LAST colon, so Windows drive letters in the directory survive
                val cut = rest.lastIndexOf(':')
                if (cut <= 1) throw ConfigError("--to folder:<collection dir>:<folder path> expects both parts")
                TlsTarget.Folder(collectionDir(rest.substring(0, cut)), rest.substring(cut + 1).trim('/'))
            }
            else -> throw ConfigError("--to expects app, collection:<dir> or folder:<dir>:<folder path>, got '$to'")
        }
    }

    private fun collectionDir(s: String): Path {
        val dir = Path.of(s.ifBlank { "." }).toAbsolutePath().normalize()
        if (!CollectionRepository().isCollection(dir)) throw ConfigError("not a Lighthouse collection: $dir")
        return dir
    }

    fun describe(t: TlsTarget): String = when (t) {
        TlsTarget.App -> "your settings (${TlsUserConfig.path()})"
        is TlsTarget.Collection -> "collection ${t.root}"
        is TlsTarget.Folder -> "folder ${t.folderPath} of collection ${t.root}"
    }

    private fun parse(target: String): Pair<String, Int> =
        try { TlsInspector.parseTarget(target) } catch (e: Exception) { throw ConfigError(e.message ?: "invalid host: $target") }

    private fun connect(host: String, port: Int, policy: TlsPolicy, timeoutMs: Int): InspectResult =
        try { TlsInspector.inspect(host, port, policy, timeoutMs) } catch (e: IllegalArgumentException) { throw ConfigError(e.message ?: "invalid TLS settings") } catch (e: Exception) {
            throw CliFailure("cannot get a certificate from $host:$port: ${e.message ?: e.javaClass.simpleName}")
        }

    private fun printCert(out: PrintStream, index: Int, c: CertInfo) {
        out.println("[$index] ${c.subject}")
        out.println("    issuer:   ${c.issuer}${if (c.selfSigned) "  (self-signed)" else ""}")
        out.println("    valid:    ${DATE.format(c.notBefore)}  to  ${DATE.format(c.notAfter)}")
        if (c.sans.isNotEmpty()) out.println("    names:    ${c.sans.joinToString(", ")}")
        out.println("    SHA-256:  ${c.sha256}")
    }

    /** `lh tls inspect`: prints the chain and whether the effective policy accepts it. Exit 0 accepted, 1 not accepted. */
    fun inspect(target: String, policy: TlsPolicy, out: PrintStream, timeoutMs: Int = 10_000, pem: Boolean = false): Int {
        val (host, port) = parse(target)
        val r = connect(host, port, policy, timeoutMs)
        out.println("$host:$port  ${r.protocol}  ${r.cipherSuite}")
        r.chain.forEachIndexed { i, c -> printCert(out, i, c); if (pem) out.print(c.pem.trimEnd() + "\n") }
        val f = r.failure
        when {
            !policy.verify -> out.println("verification: DISABLED (every certificate is accepted)")
            f == null -> out.println("verification: OK")
            else -> out.println("verification: FAILED (${f.reason.name.lowercase().replace('_', ' ')}): ${f.message}")
        }
        return if (f == null) 0 else 1
    }

    /**
     * `lh tls trust`: shows the certificate and, after confirmation, stores it in [to]. [index] selects the chain entry
     * (0 = the server's own certificate; a later entry is an issuing authority and trusts everything it issued).
     */
    fun trust(target: String, to: TlsTarget, yes: Boolean, index: Int, policy: TlsPolicy, out: PrintStream, err: PrintStream, stdin: InputStream, timeoutMs: Int = 10_000): Int {
        val (host, port) = parse(target)
        val r = connect(host, port, policy.copy(verify = true), timeoutMs)
        if (index !in r.chain.indices) throw ConfigError("--index $index: the server sent ${r.chain.size} certificate(s) (0..${r.chain.size - 1})")
        val cert = r.chain[index]
        printCert(out, index, cert)
        if (r.failure == null) out.println("note: this server is already trusted by the current settings")
        if (index > 0 || (cert.selfSigned && r.chain.size > 1)) out.println("note: this is an issuing authority: every certificate it issued will be trusted")
        if (!yes) {
            out.print("Trust this certificate in ${describe(to)}? [y/N] "); out.flush()
            val answer = BufferedReader(stdin.reader()).readLine()?.trim()?.lowercase().orEmpty()
            if (answer != "y" && answer != "yes") { err.println("not trusted (nothing was changed)"); return ExitCodes.TEST_FAILURES }
        }
        val added = try { TlsTrustStore().add(cert.pem, to) } catch (e: IllegalArgumentException) { throw ConfigError(e.message ?: "cannot store the certificate") }
        out.println(if (added.alreadyPresent) "already trusted: ${added.listedAs} in ${describe(to)}" else "trusted: ${added.file} (listed as ${added.listedAs} in ${describe(to)})")
        if (to !is TlsTarget.App && !added.alreadyPresent) out.println("The file holds a public certificate only; it is safe to commit with the collection.")
        return 0
    }

    /** `lh tls add FILE`: lists an existing certificate file or directory by reference. */
    fun addFile(file: Path, to: TlsTarget, out: PrintStream): Int {
        val listed = try { TlsTrustStore().addPath(file, to) } catch (e: IllegalArgumentException) { throw ConfigError(e.message ?: "cannot read $file") }
        out.println("trusted: $listed in ${describe(to)}")
        return 0
    }

    /** `lh tls list`: settings and trusted certificates of each given target. */
    fun list(targets: List<TlsTarget>, out: PrintStream): Int {
        val store = TlsTrustStore()
        for (t in targets) {
            val cfg = try { store.config(t) } catch (e: IllegalArgumentException) { throw ConfigError(e.message ?: "cannot read ${describe(t)}") }
            out.println(describe(t))
            out.println("  verify certificates:        ${cfg.verify?.let { if (it) "yes" else "NO (everything is accepted)" } ?: "inherit (yes unless an outer level says otherwise)"}")
            out.println("  operating system store:     ${cfg.useSystemStore?.let { if (it) "yes" else "no" } ?: "inherit (yes)"}")
            val certs = store.list(t)
            if (certs.isEmpty()) out.println("  trusted certificates:       none")
            for (c in certs) {
                val i = c.info
                if (i == null) out.println("  ! ${c.listedAs}: ${c.error}")
                else out.println("  ${i.sha256}\n      ${i.subject}  (until ${DATE.format(i.notAfter)}${if (i.notAfter.isBefore(java.time.Instant.now())) ", EXPIRED" else ""})\n      ${c.listedAs}")
            }
        }
        return 0
    }

    /** `lh tls untrust`: removes by SHA-256 fingerprint (a prefix of 8+ hex digits) or by the listed path. */
    fun untrust(what: String, to: TlsTarget, out: PrintStream, err: PrintStream): Int {
        val store = TlsTrustStore()
        val hex = what.filter { it.isLetterOrDigit() }
        val looksLikeFingerprint = hex.length >= 8 && hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' } && !what.contains('/') && !what.contains('.')
        val removed = if (looksLikeFingerprint) store.remove(what, to) else if (store.removeEntry(what, to)) 1 else 0
        if (removed == 0) { err.println("no trusted certificate matches '$what' in ${describe(to)} (see `lh tls list`)"); return ExitCodes.TEST_FAILURES }
        out.println("removed $removed certificate(s) from ${describe(to)}")
        return 0
    }

    /** `lh tls set`: the two switches of a target; null leaves a switch as it is, "inherit" clears it. */
    fun set(to: TlsTarget, verify: String?, systemStore: String?, out: PrintStream): Int {
        fun tri(name: String, v: String?, current: Boolean?): Boolean? = when (v?.lowercase()) {
            null -> current
            "on", "true", "yes" -> true
            "off", "false", "no" -> false
            "inherit", "default" -> null
            else -> throw ConfigError("$name expects on, off or inherit, got '$v'")
        }
        val store = TlsTrustStore()
        val cfg = store.config(to)
        val next = cfg.copy(verify = tri("--verify", verify, cfg.verify), useSystemStore = tri("--system-store", systemStore, cfg.useSystemStore))
        store.saveConfig(to, next)
        out.println("saved ${describe(to)}")
        if (next.verify == false) out.println("WARNING: certificate verification is now DISABLED there: every server certificate is accepted")
        return 0
    }

    /** The TLS part of `lh doctor`. */
    fun doctorLines(env: Map<String, String>): List<String> {
        val out = ArrayList<String>()
        val file = TlsUserConfig.path(env)
        val policy = try { TlsLayers.resolve(listOf(TlsUserConfig.layer(file))) } catch (e: IllegalArgumentException) {
            out += "TLS settings: ${e.message}"; TlsPolicy.DEFAULT
        }
        out += "TLS trust (settings: $file${if (Files.isRegularFile(file)) "" else ", not present: defaults apply"})"
        val report = try { TlsTrustReport.current(policy) } catch (e: Exception) { out += "  could not build the trust report: ${e.message}"; return out }
        report.lines().forEach { out += "  $it" }
        return out
    }
}

/** A failure that is not the user's configuration (network unreachable, ...): exit code 2 with a one-line message. */
class CliFailure(message: String) : Exception(message)

private fun CliktCommand.guard(block: () -> Int) {
    val code = try { block() } catch (e: CliFailure) { echo("error: ${e.message}", err = true); ExitCodes.RUNTIME_OR_USAGE }
    if (code != 0) throw ProgramResult(code)
}

class Tls : CliktCommand(name = "tls") {
    override fun help(context: Context) = "Inspect server certificates and manage the certificates Lighthouse trusts"
    override fun run() = Unit
}

private const val TO_HELP = "where: app (your settings, default), collection:<dir> or folder:<dir>:<folder path>"

abstract class TlsConnectCommand(name: String) : CliktCommand(name = name) {
    protected val host by argument("host", help = "HOST, HOST:PORT or a URL (default port 443)")
    protected val insecure by option("--insecure", "-k", help = "do not verify TLS certificates").flag()
    protected val cacert by option("--cacert", help = "extra trusted certificate file or directory (PEM, DER, PKCS#7, PKCS#12, JKS; repeatable)").path().multiple()
    protected val noSystemStore by option("--no-system-trust-store", help = "do not use the operating system's certificate store").flag()
    protected val collection by option("--collection", help = "also apply this collection's TLS settings").path(mustExist = true, canBeFile = false)
    protected val timeout by option("--timeout", help = "connect and handshake timeout in ms").int().default(10_000)
    protected fun policy(): TlsPolicy {
        val env = System.getenv()
        return TlsService.policy(TlsService.withEnvironment(TlsCliOptions(insecure, cacert, noSystemStore), env), env, collection)
    }
}

class TlsInspect : TlsConnectCommand("inspect") {
    override fun help(context: Context) = "Show the certificate chain a server presents and whether it is trusted"
    private val pem by option("--pem", help = "also print each certificate as PEM").flag()
    override fun run() = guard { TlsService.inspect(host, policy(), System.out, timeout, pem) }
}

class TlsTrustCommand : TlsConnectCommand("trust") {
    override fun help(context: Context) = "Trust the certificate a server presents (asks first; --yes skips the question)"
    private val to by option("--to", help = TO_HELP)
    private val yes by option("--yes", "-y", help = "do not ask for confirmation").flag()
    private val index by option("--index", help = "which certificate of the chain: 0 the server's own (default), 1.. its issuers").int().default(0)
    override fun run() = guard { TlsService.trust(host, TlsService.target(to ?: collection?.let { "collection:$it" }), yes, index, policy(), System.out, System.err, System.`in`, timeout) }
}

class TlsAdd : CliktCommand(name = "add") {
    override fun help(context: Context) = "Trust a certificate file or a directory of certificates (referenced by path, not copied)"
    private val file by argument("file").path(mustExist = true)
    private val to by option("--to", help = TO_HELP)
    override fun run() = guard { TlsService.addFile(file, TlsService.target(to), System.out) }
}

class TlsList : CliktCommand(name = "list") {
    override fun help(context: Context) = "List TLS settings and trusted certificates"
    private val to by option("--to", "--in", help = "$TO_HELP (repeatable; default: app)").multiple()
    override fun run() = guard { TlsService.list(to.ifEmpty { listOf("app") }.map(TlsService::target), System.out) }
}

class TlsUntrust : CliktCommand(name = "untrust") {
    override fun help(context: Context) = "Stop trusting a certificate (SHA-256 fingerprint or its first 8+ hex digits, or the listed path)"
    private val what by argument("fingerprint")
    private val to by option("--to", "--from", help = TO_HELP)
    override fun run() = guard { TlsService.untrust(what, TlsService.target(to), System.out, System.err) }
}

class TlsSet : CliktCommand(name = "set") {
    override fun help(context: Context) = "Change certificate handling: --verify off accepts every certificate, --system-store off ignores the operating system store"
    private val to by option("--to", help = TO_HELP)
    private val verify by option("--verify", help = "on, off or inherit")
    private val systemStore by option("--system-store", help = "on, off or inherit")
    override fun run() = guard { TlsService.set(TlsService.target(to), verify, systemStore, System.out) }
}

fun tlsCommand(): CliktCommand = Tls().subcommands(TlsInspect(), TlsTrustCommand(), TlsAdd(), TlsList(), TlsUntrust(), TlsSet())

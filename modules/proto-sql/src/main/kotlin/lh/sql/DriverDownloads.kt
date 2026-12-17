package lh.sql

import lh.model.TlsPolicy
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile
import javax.net.ssl.SSLException

/** Marks the one place a test may point the downloader at another repository. Not a user setting; opt in with `@OptIn(InternalDriverTestApi::class)`. */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR, message = "Only tests may change the driver repository")
@Retention(AnnotationRetention.BINARY)
annotation class InternalDriverTestApi

enum class DriverFailure { REFUSED, NETWORK, TLS, HTTP, SIZE, CHECKSUM, INVALID_JAR, DISK, CANCELLED }

/** A download or install that did not complete. The message is plain words for the user; nothing was installed. */
class DriverDownloadException(val failure: DriverFailure, message: String, cause: Throwable? = null) : Exception(message, cause)

/** Cancels a running install from another thread. */
class DownloadControl {
    @Volatile var cancelled = false; private set
    @Volatile private var call: okhttp3.Call? = null
    fun cancel() { cancelled = true; call?.cancel() }
    internal fun attach(c: okhttp3.Call) { call = c; if (cancelled) c.cancel() }
    internal fun check() { if (cancelled) throw DriverDownloadException(DriverFailure.CANCELLED, "download cancelled — nothing was installed") }
}

/** [fileIndex] of [fileCount] files; [done] of [total] bytes of the current file. */
data class DriverProgress(val fileName: String, val fileIndex: Int, val fileCount: Int, val done: Long, val total: Long)

sealed interface InstallResult {
    val main: Path
    data class Installed(override val main: Path, val files: List<Path>) : InstallResult
    data class AlreadyInstalled(override val main: Path) : InstallResult
}

/** HTTP client of driver downloads: the app's TLS trust (core-tls, the same layering as every request) and the JVM's proxy selector. */
object DriverHttp {
    /** The user's app-level TLS settings (`tls.yaml`, trust list, system store) as a policy; unreadable settings fall back to the defaults. */
    fun appTrust(env: Map<String, String> = System.getenv()): TlsPolicy = runCatching {
        lh.tls.TlsLayers.resolve(listOf(lh.tls.TlsUserConfig.layer(lh.tls.TlsUserConfig.path(env))))
    }.getOrDefault(TlsPolicy.DEFAULT)

    fun client(trust: TlsPolicy = TlsPolicy.DEFAULT): OkHttpClient {
        val b = OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).writeTimeout(30, TimeUnit.SECONDS)
            .protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
        // Proxy: the app-wide proxy settings (Preferences > Proxy / CLI flags), including proxy authentication.
        lh.http.applyResolver(b, lh.net.ProxyContext.resolver)
        lh.tls.OkHttpTls.apply(b, trust)
        return b.build()
    }
}

/**
 * Downloads a catalog driver into `<home>/drivers`, verifies it, and removes it again. No AWT. The URL is computed from the catalog entry alone
 * ([DriverCatalog.urlOf]); nothing from a request, collection, variable or JDBC URL reaches this class. Nothing is ever started from here on its own:
 * callers invoke [install] from an explicit user action (a button, `lh sql driver install`).
 */
class DriverDownloads private constructor(val driversDir: Path, http: OkHttpClient, private val baseUrl: String, private val testBase: Boolean) {
    /** Installs into `<home>/drivers`. */
    constructor(home: Path, http: OkHttpClient = DriverHttp.client(DriverHttp.appTrust())) : this(DriverCatalog.driversDir(home), http, DriverCatalog.BASE_URL, false)

    private val http: OkHttpClient = http.newBuilder().followRedirects(false).followSslRedirects(false).build()

    companion object {
        const val MAX_REDIRECTS = 3
        /** A downloader that reads from [baseUrl] (a `http://127.0.0.1:port/` fake repository) instead of Maven Central. */
        @InternalDriverTestApi
        fun forTests(home: Path, http: OkHttpClient, baseUrl: String): DriverDownloads = DriverDownloads(DriverCatalog.driversDir(home), http, baseUrl, true)

        /** Installs into [dir] itself (`lh sql driver install --dir`). */
        fun inDirectory(dir: Path, http: OkHttpClient = DriverHttp.client(DriverHttp.appTrust())): DriverDownloads = DriverDownloads(dir, http, DriverCatalog.BASE_URL, false)

        /** Like [inDirectory] against another repository: tests only. */
        @InternalDriverTestApi
        fun inDirectoryForTests(dir: Path, http: OkHttpClient, baseUrl: String): DriverDownloads = DriverDownloads(dir, http, baseUrl, true)
    }

    init {
        val u = baseUrl.toHttpUrlOrNull()
        require(u != null && allowedScheme(u, initial = true)) { "the driver repository must be an https address" }
    }

    private fun allowedScheme(u: HttpUrl, initial: Boolean) = u.isHttps || (testBase && initial && u.host == "127.0.0.1")

    fun fileOf(a: DriverArtifact): Path = driversDir.resolve(a.fileName)
    fun mainFile(entry: CatalogEntry): Path? = entry.main?.let(::fileOf)

    /** Cheap: every file is there with the pinned size. */
    fun isInstalled(entry: CatalogEntry): Boolean = entry.downloadable && DriverCatalog.looksInstalled(driversDir, entry)

    /** The URLs [install] would fetch, for the confirmation dialog. */
    fun urlsOf(entry: CatalogEntry): List<String> = entry.files.map { DriverCatalog.urlOf(it, baseUrl) }

    fun install(entry: CatalogEntry, control: DownloadControl = DownloadControl(), progress: (DriverProgress) -> Unit = {}): InstallResult {
        val main = entry.main ?: throw DriverDownloadException(DriverFailure.REFUSED, "${entry.name} is not on Maven Central: get it from ${entry.manualUrl} and add the JAR")
        val dir = driversDir
        try { Files.createDirectories(dir) } catch (e: IOException) { throw DriverDownloadException(DriverFailure.DISK, "cannot create the drivers folder $dir: ${e.message}", e) }
        if (entry.files.all { DriverCatalog.matches(fileOf(it), it) }) return InstallResult.AlreadyInstalled(fileOf(main))
        val fetched = ArrayList<Pair<DriverArtifact, Path>>()
        try {
            val todo = entry.files.filterNot { DriverCatalog.matches(fileOf(it), it) }
            todo.forEachIndexed { i, a ->
                control.check()
                fetched += a to fetch(a, dir, control) { done, total -> progress(DriverProgress(a.fileName, i, todo.size, done, total)) }
            }
            for ((a, tmp) in fetched) validateJar(tmp, if (a == main) entry.driverClasses else emptyList(), entry.name)
            control.check()
            for ((a, tmp) in fetched) move(tmp, fileOf(a))
            return InstallResult.Installed(fileOf(main), entry.files.map(::fileOf))
        } finally { fetched.forEach { runCatching { Files.deleteIfExists(it.second) } } }
    }

    /** Closes the driver's class loader (Windows keeps open JARs locked), then deletes its files. Returns the files that were removed. */
    fun uninstall(entry: CatalogEntry): List<Path> {
        val removed = ArrayList<Path>()
        for (a in entry.files) {
            val f = fileOf(a)
            SqlDrivers.removeUserJar(f)
            try { if (Files.deleteIfExists(f)) removed.add(f) } catch (e: IOException) { throw DriverDownloadException(DriverFailure.DISK, "cannot delete $f: ${e.message}", e) }
        }
        return removed
    }

    /** Loads the installed driver through [SqlDrivers] (the same path as a JAR added by hand). */
    fun load(entry: CatalogEntry): DriverJar = SqlDrivers.addUserJar(fileOf(entry.main ?: throw IllegalArgumentException("no JAR for ${entry.name}")))

    private fun move(from: Path, to: Path) {
        SqlDrivers.removeUserJar(to)
        try {
            try { Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
            catch (e: AtomicMoveNotSupportedException) { Files.move(from, to, StandardCopyOption.REPLACE_EXISTING) }
        } catch (e: IOException) { throw DriverDownloadException(DriverFailure.DISK, "cannot write ${to.fileName} to ${to.parent}: ${e.message ?: e.javaClass.simpleName} — nothing was installed", e) }
    }

    /** Opens the file as a JAR (no class is loaded or run) and requires one of [classes] when given. */
    private fun validateJar(file: Path, classes: List<String>, name: String) {
        try {
            JarFile(file.toFile(), false).use { jar ->
                if (classes.isNotEmpty() && classes.none { jar.getEntry(it.replace('.', '/') + ".class") != null })
                    throw DriverDownloadException(DriverFailure.INVALID_JAR, "the downloaded file is not the $name driver (it has no ${classes.first()}) — nothing was installed")
            }
        } catch (e: java.util.zip.ZipException) {
            throw DriverDownloadException(DriverFailure.INVALID_JAR, "the downloaded file is not a JAR — nothing was installed", e)
        } catch (e: IOException) {
            throw DriverDownloadException(DriverFailure.INVALID_JAR, "the downloaded file cannot be read as a JAR: ${e.message} — nothing was installed", e)
        }
    }

    /** Streams one artifact to a temp file in [dir] after checking size and SHA-256; the temp file is removed on any failure. */
    private fun fetch(a: DriverArtifact, dir: Path, ctl: DownloadControl, onBytes: (Long, Long) -> Unit): Path {
        var url: HttpUrl = DriverCatalog.urlOf(a, baseUrl).toHttpUrlOrNull() ?: throw DriverDownloadException(DriverFailure.REFUSED, "invalid repository address")
        var hops = 0
        val tmp = try { Files.createTempFile(dir, ".download-", ".part") } catch (e: IOException) { throw DriverDownloadException(DriverFailure.DISK, "cannot write to $dir: ${e.message}", e) }
        try {
            while (true) {
                if (!allowedScheme(url, initial = hops == 0)) throw DriverDownloadException(DriverFailure.REFUSED, "refused: the download address is not HTTPS (${url.scheme}://${url.host}) — nothing was installed")
                ctl.check()
                val call = http.newCall(Request.Builder().url(url).header("User-Agent", "Lighthouse").header("Accept", "application/java-archive, application/octet-stream, */*").build())
                ctl.attach(call)
                try {
                    call.execute().use { resp ->
                        when {
                            resp.code in listOf(301, 302, 303, 307, 308) -> {
                                if (++hops > MAX_REDIRECTS) throw DriverDownloadException(DriverFailure.REFUSED, "refused: more than $MAX_REDIRECTS redirects — nothing was installed")
                                val next = resp.header("Location")?.let { url.resolve(it) } ?: throw DriverDownloadException(DriverFailure.HTTP, "the repository sent a redirect without an address — nothing was installed")
                                url = next
                            }
                            resp.code == 200 -> { stream(a, resp, tmp, ctl, onBytes); return tmp }
                            else -> throw DriverDownloadException(DriverFailure.HTTP, "the repository answered HTTP ${resp.code} for ${a.fileName} — nothing was installed")
                        }
                    }
                } catch (e: DriverDownloadException) { throw e
                } catch (e: IOException) { throw translate(e, url, ctl) }
            }
        } catch (t: Throwable) { runCatching { Files.deleteIfExists(tmp) }; throw t }
    }

    private fun stream(a: DriverArtifact, resp: okhttp3.Response, tmp: Path, ctl: DownloadControl, onBytes: (Long, Long) -> Unit) {
        val body = resp.body
        val len = body.contentLength()
        if (len >= 0 && len != a.sizeBytes) throw DriverDownloadException(DriverFailure.SIZE, "the repository announces ${len} bytes for ${a.fileName} but ${a.sizeBytes} are expected — nothing was installed")
        val md = MessageDigest.getInstance("SHA-256")
        var total = 0L
        try {
            body.byteStream().use { input ->
                Files.newOutputStream(tmp).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        ctl.check()
                        val n = input.read(buf); if (n < 0) break
                        total += n
                        if (total > a.sizeBytes) throw DriverDownloadException(DriverFailure.SIZE, "the download is larger than the expected ${a.sizeBytes} bytes — aborted, nothing was installed")
                        md.update(buf, 0, n); out.write(buf, 0, n)
                        onBytes(total, a.sizeBytes)
                    }
                }
            }
        } catch (e: DriverDownloadException) { throw e
        } catch (e: IOException) { throw translate(e, resp.request.url, ctl, writing = true) }
        if (total != a.sizeBytes) throw DriverDownloadException(DriverFailure.SIZE, "the download ended early ($total of ${a.sizeBytes} bytes) — nothing was installed")
        val got = md.digest().joinToString("") { "%02x".format(it) }
        if (got != a.sha256) throw DriverDownloadException(DriverFailure.CHECKSUM, "checksum mismatch: expected ${a.sha256}, got $got — nothing was installed")
    }

    private fun translate(e: IOException, url: HttpUrl, ctl: DownloadControl, writing: Boolean = false): DriverDownloadException {
        if (ctl.cancelled) return DriverDownloadException(DriverFailure.CANCELLED, "download cancelled — nothing was installed", e)
        val host = url.host
        val cause = generateSequence<Throwable>(e) { it.cause }.toList()
        return when {
            writing && cause.any { it is java.nio.file.FileSystemException } -> DriverDownloadException(DriverFailure.DISK, "cannot write the file (${e.message}); is the disk full? — nothing was installed", e)
            cause.any { it is SSLException } -> DriverDownloadException(DriverFailure.TLS, "the secure connection to $host failed (${e.message}). If your network inspects TLS traffic, trust its certificate in Preferences > Security — nothing was installed", e)
            cause.any { it is UnknownHostException } -> DriverDownloadException(DriverFailure.NETWORK, "cannot reach $host: no network connection or the name cannot be resolved — nothing was installed", e)
            cause.any { it is SocketTimeoutException } -> DriverDownloadException(DriverFailure.NETWORK, "$host did not answer in time — nothing was installed", e)
            (e.message ?: "").contains("407") || (e.message ?: "").contains("proxy", true) -> DriverDownloadException(DriverFailure.NETWORK, "the proxy refused the connection to $host (${e.message}) — nothing was installed", e)
            else -> DriverDownloadException(DriverFailure.NETWORK, "the download from $host failed: ${e.message ?: e.javaClass.simpleName} — nothing was installed", e)
        }
    }
}

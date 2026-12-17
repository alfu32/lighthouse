package lh.sql

import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.Driver
import java.util.Properties
import java.util.ServiceLoader
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipFile

/** A driver JAR the user chose to trust: its code runs inside this process with the user's privileges. */
class DriverJar internal constructor(val path: Path, val loader: URLClassLoader, val drivers: List<Driver>, val classNames: List<String>) : AutoCloseable {
    override fun close() { runCatching { loader.close() } }
}

/** Where a driver for a URL was found. */
data class DriverChoice(val driver: Driver, val source: String)

/**
 * Registry of JDBC drivers: the bundled ones (found through `java.sql.Driver` ServiceLoader registrations) plus JARs the user added
 * (Preferences > Database drivers, `lh run --driver`, `LH_JDBC_DRIVERS`). User JARs are loaded in an isolated [URLClassLoader] (parent: the
 * platform loader, so they cannot see Lighthouse classes) and used directly through [Driver.connect]; nothing is registered with
 * `DriverManager`. Request files can never name a driver path: the only inputs are [setUserJars] and [addUserJar], called by the
 * application and the CLI from user-level settings.
 */
object SqlDrivers {
    private val user = CopyOnWriteArrayList<DriverJar>()
    private val errors = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val bundledCache by lazy { ServiceLoader.load(Driver::class.java, SqlDrivers::class.java.classLoader).stream().toList() }

    /** Driver class names a JAR advertises (`META-INF/services/java.sql.Driver`), without loading anything. */
    fun detect(jar: Path): List<String> = try {
        ZipFile(jar.toFile()).use { z ->
            val e = z.getEntry("META-INF/services/java.sql.Driver") ?: return emptyList()
            z.getInputStream(e).bufferedReader().readLines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }
        }
    } catch (e: Exception) { emptyList() }

    /** Loads [jar] into the registry (replacing an earlier load of the same path). Throws with an actionable message. */
    @Synchronized fun addUserJar(jar: Path): DriverJar {
        val abs = jar.toAbsolutePath().normalize()
        if (!Files.isRegularFile(abs)) throw IllegalArgumentException("driver JAR not found: $abs")
        removeUserJar(abs)
        val names = detect(abs)
        // A catalog driver that cannot work alone (Derby) has companion JARs next to it: they share its class loader.
        val companions = DriverCatalog.byMainFile(abs.fileName.toString())?.companions.orEmpty().map { abs.resolveSibling(it.fileName) }.filter { Files.isRegularFile(it) }
        val loader = URLClassLoader((listOf(abs) + companions).map { it.toUri().toURL() }.toTypedArray(), ClassLoader.getPlatformClassLoader())
        try {
            val drivers = ArrayList<Driver>()
            if (names.isEmpty()) {
                // No service file: nothing to detect. The JAR is still loaded so that a driver class can be named in the future; tell the caller.
                throw IllegalArgumentException("$abs has no META-INF/services/java.sql.Driver entry: it does not look like a JDBC driver JAR")
            }
            for (n in names) {
                val c = Class.forName(n, true, loader)
                drivers += c.getDeclaredConstructor().newInstance() as Driver
            }
            return DriverJar(abs, loader, drivers, names).also { user += it }
        } catch (e: Throwable) {
            runCatching { loader.close() }
            throw IllegalArgumentException("cannot load driver JAR $abs: ${e.message ?: e::class.simpleName}", e)
        }
    }

    @Synchronized fun removeUserJar(path: Path) {
        val abs = path.toAbsolutePath().normalize()
        user.filter { it.path == abs }.forEach { user.remove(it); it.close() }
    }

    /** Replaces the user JARs by [paths]; a JAR that cannot be loaded is reported in [lastErrors] and skipped. */
    @Synchronized fun setUserJars(paths: List<Path>) {
        clearUserJars(); errors.clear()
        for (p in paths) try { addUserJar(p) } catch (e: Exception) { errors[p.toString()] = e.message ?: "cannot load" }
    }

    @Synchronized fun clearUserJars() { user.toList().forEach { it.close() }; user.clear() }

    /** Splits an `LH_JDBC_DRIVERS`-style list (the platform path separator) into paths. */
    fun parsePathList(text: String?): List<Path> = text.orEmpty().split(java.io.File.pathSeparatorChar).map { it.trim() }.filter { it.isNotEmpty() }.map { Path.of(it) }

    fun userJars(): List<DriverJar> = user.toList()
    fun lastErrors(): Map<String, String> = errors.toMap()

    /** Names of the drivers of the bundled JARs (class names, no instantiation). */
    fun bundledDriverClasses(): List<String> = bundledCache.map { it.type().name }

    /** The driver that accepts [url]: user-added drivers first (an explicit choice), then the bundled ones. Null: none does. */
    fun find(url: String): DriverChoice? {
        for (j in user) for (d in j.drivers) if (accepts(d, url)) return DriverChoice(d, "added: ${j.path.fileName}")
        // Cheap path: the bundled driver the dialect names; otherwise ask every bundled driver.
        val dialect = SqlDialects.forUrl(url)
        val wanted = dialect?.driverClass?.takeIf { it.isNotEmpty() }
        val providers = bundledCache
        providers.firstOrNull { it.type().name == wanted }?.let { p -> val d = p.get(); if (accepts(d, url)) return DriverChoice(d, "bundled") }
        for (p in providers) { val d = runCatching { p.get() }.getOrNull() ?: continue; if (accepts(d, url)) return DriverChoice(d, "bundled") }
        return null
    }

    private fun accepts(d: Driver, url: String) = try { d.acceptsURL(url) } catch (e: Exception) { false }

    /** Status of the driver a dialect needs: `bundled`, `added` (with the JAR) or `missing`. */
    fun statusFor(dialect: SqlDialect): String {
        if (dialect.driverClass.isEmpty()) return "any driver for the URL"
        if (bundledCache.any { it.type().name == dialect.driverClass }) return "bundled"
        val wanted = setOf(dialect.driverClass) + DriverCatalog.forDialect(dialect.id)?.driverClasses.orEmpty()
        user.firstOrNull { j -> j.classNames.any { it in wanted } }?.let { return "added (${it.path.fileName})" }
        return "missing"
    }

    /** `jdbc:oracle:` of `jdbc:oracle:thin:@...` (the first two segments), for messages. */
    fun prefixOf(url: String): String = url.split(':').take(3).let { p -> if (p.size >= 3 && p[0] == "jdbc") "${p[0]}:${p[1]}:" else p.joinToString(":") }

    fun noDriverMessage(url: String): String {
        val p = prefixOf(url)
        val d = SqlDialects.forUrl(url)
        val where = d?.driverSource?.takeIf { it.isNotBlank() }?.let { " Get it from $it." }.orEmpty()
        val download = d?.let { DriverCatalog.forDialect(it.id) }?.takeIf { it.downloadable }?.let { " Or run lh sql driver install ${it.dialect} (CLI), or download it from the connection helper." }.orEmpty()
        return "no driver for $p: add the driver JAR in Preferences > Database drivers (desktop), or pass lh run --driver <jar> / set LH_JDBC_DRIVERS (CLI).$where$download"
    }

    /** Opens a connection: the matching driver's own `connect` (never DriverManager). Throws [java.sql.SQLException] or [SqlNoDriverException]. */
    fun connect(url: String, props: Properties): Connection {
        val choice = find(url) ?: throw SqlNoDriverException(noDriverMessage(url))
        return choice.driver.connect(url, props) ?: throw SqlNoDriverException(noDriverMessage(url))
    }
}

class SqlNoDriverException(message: String) : RuntimeException(message)

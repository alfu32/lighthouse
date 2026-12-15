package lh.nativebridge

import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.SymbolLookup
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

class NativeLoadException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** A shared library extracted to disk and bound for symbol lookup (never an executable). */
data class NativeLibrary(val fileName: String, val path: Path, val sha256: String, val lookup: SymbolLookup)

data class ExtractedLibrary(val fileName: String, val path: Path, val sha256: String, val cacheDir: Path, val reused: Boolean)

/**
 * Extracts shared libraries bundled as classpath resources `native/<os>-<arch>/<file>` into a
 * content-addressed cache `<cacheDir>/<sha256>/<file>` and binds them through the FFM API
 * (03 §4.3). Extraction is atomic, guarded by an in-process monitor and an inter-process file
 * lock, and falls back through several cache directories (noexec / read-only / unwritable).
 *
 * Integrity: if a sidecar resource `<file>.sha256` exists, the bundled bytes must match it.
 */
class NativeLoader(
    private val classLoader: ClassLoader = NativeLoader::class.java.classLoader,
    val cacheDirs: List<Path> = defaultCacheDirs(),
    val platform: PlatformKey = PlatformKey.current(),
    private val resourceRoot: String = "native",
) {
    private val loaded = ConcurrentHashMap<String, NativeLibrary>()

    fun resourcePath(fileName: String) = "$resourceRoot/$platform/$fileName"

    fun isBundled(fileName: String): Boolean = classLoader.getResource(resourcePath(fileName)) != null

    /**
     * Platforms the running jar carries natives for, read from `native/manifest.json` (written by the fat-JAR build;
     * 03 §4.2). Empty when there is no manifest, e.g. on a plain development classpath.
     */
    fun bundledPlatforms(): List<String> = runCatching {
        classLoader.getResourceAsStream("$resourceRoot/manifest.json")?.use { stream ->
            Json.parseToJsonElement(stream.readBytes().toString(Charsets.UTF_8)).jsonObject["libraries"]?.jsonArray
                ?.mapNotNull { it.jsonObject["platform"]?.jsonPrimitive?.content }?.distinct()?.sorted()
        }
    }.getOrNull().orEmpty()

    /** What to tell a user whose platform is not in this jar (per-platform fat JARs carry exactly one). */
    fun unsupportedPlatformHint(): String {
        val have = bundledPlatforms()
        val bundled = if (have.isEmpty()) "" else "This jar bundles natives for: ${have.joinToString(", ")}. "
        return bundled + "Download the universal lighthouse-<version>-all.jar, or the jar built for $platform, from the release page."
    }

    /** Bundled bytes and their verified sha256. */
    fun bundled(fileName: String): Pair<ByteArray, String> {
        val res = resourcePath(fileName)
        val bytes = classLoader.getResourceAsStream(res)?.use { it.readBytes() }
            ?: throw NativeLoadException("native library '$fileName' is not bundled for platform $platform (missing resource $res). ${unsupportedPlatformHint()}")
        val sha = sha256Hex(bytes)
        classLoader.getResourceAsStream("$res.sha256")?.use { it.readBytes().toString(Charsets.UTF_8).trim().lowercase() }?.let { expected ->
            if (expected != sha) throw NativeLoadException("integrity check failed for $res: bundled sha256 $sha != expected $expected")
        }
        return bytes to sha
    }

    /** Extract (or reuse) the library in the first usable cache directory. */
    fun extract(fileName: String): ExtractedLibrary = extractInternal(fileName, probe = false).first

    fun load(fileName: String, abiProbe: ((SymbolLookup) -> Unit)? = null): NativeLibrary =
        loaded[fileName] ?: synchronized(this) {
            loaded[fileName] ?: doLoad(fileName, abiProbe).also { loaded[fileName] = it }
        }

    private fun doLoad(fileName: String, abiProbe: ((SymbolLookup) -> Unit)?): NativeLibrary {
        val failures = mutableListOf<String>()
        for (dir in cacheDirs) {
            try {
                val (ex, lookup) = extractInternal(fileName, probe = true, only = dir)
                abiProbe?.invoke(lookup!!)
                return NativeLibrary(fileName, ex.path, ex.sha256, lookup!!)
            } catch (e: NativeLoadException) {
                if (e.message?.startsWith("integrity") == true || e.message?.contains("not bundled") == true) throw e
                failures += "${dir}: ${e.message}"
            } catch (e: Throwable) {
                failures += "${dir}: ${e.javaClass.simpleName}: ${e.message}"
            }
        }
        throw NativeLoadException(
            "could not load '$fileName' for $platform; tried ${cacheDirs.size} cache dir(s):\n  " +
                failures.joinToString("\n  ") + "\nRun `lh doctor` or set -Dlh.native.dir=<writable, exec-mounted dir>.",
        )
    }

    private fun extractInternal(fileName: String, probe: Boolean, only: Path? = null): Pair<ExtractedLibrary, SymbolLookup?> {
        val (bytes, sha) = bundled(fileName)
        val failures = mutableListOf<String>()
        for (dir in if (only != null) listOf(only) else cacheDirs) {
            try {
                val ex = extractTo(dir, fileName, bytes, sha)
                val lookup = if (probe) bind(ex.path) else null
                return ex to lookup
            } catch (e: IOException) {
                failures += "$dir: ${e.message}"
            } catch (e: NativeLoadException) {
                if (only != null) throw e
                failures += "$dir: ${e.message}"
            }
        }
        throw NativeLoadException("extraction failed: " + failures.joinToString("; "))
    }

    private fun bind(path: Path): SymbolLookup = try {
        SymbolLookup.libraryLookup(path, Arena.global())
    } catch (e: IllegalArgumentException) {
        throw NativeLoadException("cannot load $path (noexec mount, antivirus quarantine, or wrong architecture?): ${e.message}", e)
    }

    private fun extractTo(cacheDir: Path, fileName: String, bytes: ByteArray, sha: String): ExtractedLibrary {
        val dir = cacheDir.resolve(sha)
        val target = dir.resolve(fileName)
        if (isValid(target, sha)) return ExtractedLibrary(fileName, target, sha, cacheDir, reused = true)
        Files.createDirectories(dir)
        synchronized(LOCK_MONITOR) {
            FileChannel.open(cacheDir.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { ch ->
                ch.lock().use {
                    if (isValid(target, sha)) return ExtractedLibrary(fileName, target, sha, cacheDir, reused = true)
                    val tmp = Files.createTempFile(dir, "$fileName.", ".tmp")
                    try {
                        Files.write(tmp, bytes)
                        try {
                            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        } catch (_: AtomicMoveNotSupportedException) {
                            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
                        }
                    } finally {
                        Files.deleteIfExists(tmp)
                    }
                    if (!isValid(target, sha)) throw NativeLoadException("integrity: extracted file $target does not match sha256 $sha")
                }
            }
        }
        return ExtractedLibrary(fileName, target, sha, cacheDir, reused = false)
    }

    private fun isValid(file: Path, sha: String) = Files.isRegularFile(file) && runCatching { sha256Hex(Files.readAllBytes(file)) == sha }.getOrDefault(false)

    companion object {
        private val LOCK_MONITOR = Any()

        /** Process-wide default loader. */
        val default: NativeLoader by lazy { NativeLoader() }

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        /** Order: -Dlh.native.dir, $LH_NATIVE_DIR, per-user cache, java.io.tmpdir. */
        fun defaultCacheDirs(): List<Path> {
            val home = System.getProperty("user.home", ".")
            val user = System.getProperty("user.name", "user").replace(Regex("[^A-Za-z0-9_.-]"), "_")
            val platformCache: Path? = when {
                System.getProperty("os.name", "").lowercase().startsWith("windows") ->
                    System.getenv("LOCALAPPDATA")?.let { Paths.get(it, "lighthouse", "native") }
                System.getProperty("os.name", "").lowercase().startsWith("mac") ->
                    Paths.get(home, "Library", "Caches", "lighthouse", "native")
                else -> (System.getenv("XDG_CACHE_HOME")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) } ?: Paths.get(home, ".cache"))
                    .resolve("lighthouse").resolve("native")
            }
            return listOfNotNull(
                System.getProperty("lh.native.dir")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) },
                System.getenv("LH_NATIVE_DIR")?.takeIf { it.isNotBlank() }?.let { Paths.get(it) },
                platformCache,
                Paths.get(System.getProperty("java.io.tmpdir"), "lighthouse-native-$user"),
            ).distinct()
        }
    }
}

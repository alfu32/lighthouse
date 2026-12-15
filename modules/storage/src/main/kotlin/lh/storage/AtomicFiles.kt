package lh.storage

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

enum class WriteStage { TEMP_CREATED, TEMP_WRITTEN, TEMP_SYNCED, BEFORE_MOVE, AFTER_MOVE }

/** Thrown by test hooks to emulate a process crash: the temp file is left behind, the target is untouched. */
class SimulatedCrash(message: String = "simulated crash") : RuntimeException(message)

/** Observation/fault-injection points inside [AtomicFileWriter.write] (used for crash-injection tests). */
fun interface WriteHooks {
    fun at(stage: WriteStage, target: Path, temp: Path)

    companion object { val None = WriteHooks { _, _, _ -> } }
}

/** Remembers what this process wrote so the file watcher can ignore its own writes. */
class SelfWriteRegistry(private val ttl: Duration = Duration.ofSeconds(5)) {
    private data class Entry(val hash: String, val at: Long)

    private val entries = ConcurrentHashMap<Path, Entry>()

    fun record(path: Path, bytes: ByteArray) {
        entries[path.toAbsolutePath().normalize()] = Entry(sha256(bytes), System.nanoTime())
    }

    /** True if [path] currently holds exactly what this process wrote recently. */
    fun isSelfWrite(path: Path): Boolean {
        val key = path.toAbsolutePath().normalize()
        val e = entries[key] ?: return false
        if (System.nanoTime() - e.at > ttl.toNanos()) { entries.remove(key); return false }
        val current = try { sha256(Files.readAllBytes(key)) } catch (_: Exception) { return false }
        return current == e.hash
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

/**
 * Retry policy for the final rename. Windows refuses to replace a file that another thread or process has
 * open without share-delete (e.g. an editor, indexer, antivirus or a reader thread), failing with
 * [AccessDeniedException] or a sharing-violation [FileSystemException]; those are transient, so the rename is
 * retried with a short exponential backoff until [budget] is exhausted. Elsewhere failures are immediate.
 */
data class MoveRetry(val enabled: Boolean, val budget: Duration = Duration.ofSeconds(2), val maxDelayMs: Long = 50) {
    companion object {
        val Disabled = MoveRetry(enabled = false)
        fun platformDefault() = MoveRetry(enabled = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true))
    }
}

/** Replaces [target] with [temp]: atomic where the file system supports it, plain replace otherwise. */
fun defaultMove(temp: Path, target: Path) {
    try {
        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
    }
}

/**
 * Crash-safe file writer (FR-WS-03): write a sibling temp file, fsync, then atomically rename over the target.
 * A reader sees either the old complete file or the new complete file, never a partial one.
 */
class AtomicFileWriter(
    private val hooks: WriteHooks = WriteHooks.None,
    private val selfWrites: SelfWriteRegistry? = null,
    private val retry: MoveRetry = MoveRetry.platformDefault(),
    /** The rename step; replaceable so the retry behaviour can be tested on any OS. */
    private val mover: (temp: Path, target: Path) -> Unit = ::defaultMove,
) {
    fun write(target: Path, text: String) = write(target, text.toByteArray(Charsets.UTF_8))

    fun write(target: Path, bytes: ByteArray) {
        val abs = target.toAbsolutePath().normalize()
        val dir = abs.parent ?: error("no parent directory for $target")
        Files.createDirectories(dir)
        val temp = dir.resolve(".${abs.fileName}.${java.lang.Long.toHexString(System.nanoTime())}${TEMP_SUFFIX}")
        try {
            FileChannel.open(temp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { ch ->
                hooks.at(WriteStage.TEMP_CREATED, abs, temp)
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) ch.write(buf)
                hooks.at(WriteStage.TEMP_WRITTEN, abs, temp)
                ch.force(true)
                hooks.at(WriteStage.TEMP_SYNCED, abs, temp)
            }
            hooks.at(WriteStage.BEFORE_MOVE, abs, temp)
            moveWithRetry(temp, abs)
            selfWrites?.record(abs, bytes)
            syncDirectory(dir)
            hooks.at(WriteStage.AFTER_MOVE, abs, temp)
        } catch (crash: SimulatedCrash) {
            throw crash // a real crash would leave the temp file behind
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(temp) }
            throw t
        }
    }

    private fun moveWithRetry(temp: Path, target: Path) {
        val deadline = System.nanoTime() + retry.budget.toNanos()
        var delayMs = 1L
        while (true) {
            try {
                mover(temp, target)
                return
            } catch (e: FileSystemException) {
                val transient = e is AccessDeniedException || e.javaClass == FileSystemException::class.java
                if (!retry.enabled || !transient || System.nanoTime() >= deadline) throw e
                try { Thread.sleep(delayMs) } catch (ie: InterruptedException) { Thread.currentThread().interrupt(); throw e }
                delayMs = minOf(delayMs * 2, retry.maxDelayMs)
            }
        }
    }

    private fun syncDirectory(dir: Path) {
        try { FileChannel.open(dir, StandardOpenOption.READ).use { it.force(true) } } catch (_: Exception) { /* not supported on this OS */ }
    }

    companion object {
        const val TEMP_SUFFIX = ".lhtmp"

        fun isTemp(path: Path) = path.fileName.toString().endsWith(TEMP_SUFFIX)

        /** Removes temp files left by crashed writers; returns the number removed. */
        fun cleanupStaleTemps(root: Path, olderThan: Duration = Duration.ofMinutes(1)): Int {
            var n = 0
            val limit = System.currentTimeMillis() - olderThan.toMillis()
            Files.walk(root).use { s ->
                s.filter { Files.isRegularFile(it) && isTemp(it) }.forEach {
                    if (Files.getLastModifiedTime(it).toMillis() <= limit && runCatching { Files.deleteIfExists(it) }.getOrDefault(false)) n++
                }
            }
            return n
        }
    }
}

package lh.script.quickjs

import java.io.RandomAccessFile
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * Opt-in (-Dlh.trace=<file>) crash-attribution trace: a memory-mapped ring buffer. Dirty mapped pages
 * survive an abrupt process death (e.g. an unhandled 0xC0000005) without fsync, so the tail of the file
 * names the native call that was running. Zero cost when the property is absent.
 * Layout: bytes 0..7 = write position (long); 8.. = circular text data.
 */
internal object Trace {
    private const val SIZE = 4 * 1024 * 1024
    private val buf: MappedByteBuffer? = System.getProperty("lh.trace")?.takeIf { it.isNotBlank() }?.let { path ->
        RandomAccessFile(path, "rw").use { f -> f.setLength(SIZE.toLong()); f.channel.map(FileChannel.MapMode.READ_WRITE, 0, SIZE.toLong()) }
    }
    private var pos = 8L

    @JvmStatic fun on(): Boolean = buf != null

    @JvmStatic
    @Synchronized
    fun t(msg: String) {
        val b = buf ?: return
        val bytes = "${Thread.currentThread().threadId()} $msg\n".toByteArray(Charsets.UTF_8)
        for (x in bytes) { b.put(pos.toInt(), x); pos++; if (pos >= SIZE) pos = 8 }
        b.putLong(0, pos)
    }

    /** Combiner for foldArguments: logs [name] before the traced downcall runs. */
    @JvmStatic fun call(name: String) { t("CALL $name") }

    /** Reads the last [maxLines] lines of a trace file (used by the smoke driver after a crash). */
    fun tail(path: String, maxLines: Int): List<String> {
        val bytes = java.io.File(path).takeIf { it.exists() }?.readBytes() ?: return emptyList()
        if (bytes.size < 16) return emptyList()
        val p = java.nio.ByteBuffer.wrap(bytes).getLong(0).toInt().coerceIn(8, bytes.size)
        val ordered = bytes.copyOfRange(p, bytes.size) + bytes.copyOfRange(8, p)
        return String(ordered, Charsets.UTF_8).split('\n').filter { it.isNotBlank() && !it.all { c -> c == '\u0000' } }.map { it.trimStart('\u0000') }.takeLast(maxLines)
    }
}

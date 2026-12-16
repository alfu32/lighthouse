package lh.app.ui

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** Random-access, read-only bytes: an array in memory or a file that is only ever read in small windows. */
interface ByteSource : AutoCloseable {
    val size: Long

    /** Copies up to [len] bytes at [offset] into [dst]; returns the count (0 past the end). */
    fun read(offset: Long, dst: ByteArray, dstOff: Int = 0, len: Int = dst.size - dstOff): Int

    override fun close() {}

    fun byteAt(offset: Long): Int {
        val one = ByteArray(1)
        return if (read(offset, one, 0, 1) == 1) one[0].toInt() and 0xff else -1
    }

    fun readRange(offset: Long, len: Int): ByteArray {
        val out = ByteArray(minOf(len.toLong(), (size - offset).coerceAtLeast(0)).toInt())
        var got = 0
        while (got < out.size) { val n = read(offset + got, out, got, out.size - got); if (n <= 0) break; got += n }
        return if (got == out.size) out else out.copyOf(got)
    }
}

class ArrayByteSource(private val bytes: ByteArray, private val length: Int = bytes.size) : ByteSource {
    override val size: Long get() = length.toLong()
    override fun read(offset: Long, dst: ByteArray, dstOff: Int, len: Int): Int {
        if (offset < 0 || offset >= length) return 0
        val n = minOf(len.toLong(), length - offset).toInt()
        System.arraycopy(bytes, offset.toInt(), dst, dstOff, n)
        return n
    }
}

/**
 * A file read through a small cache of fixed-size blocks (the file is never loaded as a whole, so a 100 MB spilled body costs a few
 * hundred KB). [bytesRead] counts what actually came off the disk. The channel is closed by [close]: callers must do that before the file
 * is deleted (Windows refuses to delete an open file).
 */
class FileByteSource(path: Path, private val blockSize: Int = 64 * 1024, private val maxBlocks: Int = 64) : ByteSource {
    private val channel: FileChannel = FileChannel.open(path, StandardOpenOption.READ)
    override val size: Long = channel.size()
    @Volatile var bytesRead = 0L
        private set
    private val cache = object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?) = size > maxBlocks
    }

    private fun block(index: Long): ByteArray = synchronized(cache) {
        cache[index] ?: run {
            val start = index * blockSize
            val buf = ByteBuffer.allocate(minOf(blockSize.toLong(), size - start).toInt())
            var pos = start
            while (buf.hasRemaining()) { val n = channel.read(buf, pos); if (n < 0) break; pos += n }
            bytesRead += buf.position()
            val data = if (buf.hasRemaining()) buf.array().copyOf(buf.position()) else buf.array()
            cache[index] = data
            data
        }
    }

    override fun read(offset: Long, dst: ByteArray, dstOff: Int, len: Int): Int {
        if (offset < 0 || offset >= size || len <= 0) return 0
        var done = 0
        var pos = offset
        try {
            while (done < len && pos < size) {
                val b = block(pos / blockSize)
                val inBlock = (pos % blockSize).toInt()
                if (inBlock >= b.size) break
                val n = minOf(len - done, b.size - inBlock)
                System.arraycopy(b, inBlock, dst, dstOff + done, n)
                done += n; pos += n
            }
        } catch (_: IOException) { /* a file that vanished reads as the end */ }
        return done
    }

    override fun close() { runCatching { channel.close() } }
}

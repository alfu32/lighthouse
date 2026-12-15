package lh.net

import lh.exec.Direction

class NetException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Byte-exact record of everything sent and received: direction, time (ms since the exchange started) and the raw bytes. */
class Transcript {
    data class Entry(val direction: Direction, val atMs: Long, val bytes: ByteArray)

    private val list = java.util.concurrent.CopyOnWriteArrayList<Entry>()
    val entries: List<Entry> get() = list

    fun record(direction: Direction, atMs: Long, bytes: ByteArray, off: Int = 0, len: Int = bytes.size - off) {
        list += Entry(direction, atMs, bytes.copyOfRange(off, off + len))
    }

    fun bytes(direction: Direction): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for (e in list) if (e.direction == direction) out.write(e.bytes)
        return out.toByteArray()
    }

    /** `> t=0ms 5 bytes` / `< t=12ms 3 bytes` headers each followed by a [Hexdump]. */
    fun render(): String {
        val sb = StringBuilder()
        for (e in list) {
            sb.append(if (e.direction == Direction.OUT) "> " else "< ").append("t=").append(e.atMs).append("ms ").append(e.bytes.size).append(" byte(s)\n")
            sb.append(Hexdump.format(e.bytes))
        }
        return sb.toString()
    }
}

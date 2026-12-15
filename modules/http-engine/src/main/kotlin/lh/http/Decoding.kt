package lh.http

import org.brotli.dec.BrotliInputStream
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.PushbackInputStream
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/** Content-Encoding values we can decode; anything else is returned as-is and reported. */
internal val SUPPORTED_ENCODINGS = setOf("gzip", "x-gzip", "deflate", "br")

/** Wraps [raw] with decoders for [encodings] (as listed in the header, i.e. applied left to right by the server). */
internal fun decodeStream(raw: InputStream, encodings: List<String>): InputStream {
    var s = BufferedInputStream(raw)
    s.mark(1)
    if (s.read() == -1) return s // empty body (HEAD, 204, ...): nothing to decode
    s.reset()
    var cur: InputStream = s
    for (enc in encodings.asReversed()) {
        cur = when (enc) {
            "gzip", "x-gzip" -> GZIPInputStream(cur)
            "deflate" -> inflate(cur)
            "br" -> BrotliInputStream(cur)
            else -> cur
        }
    }
    return cur
}

/** HTTP "deflate" is zlib-wrapped by spec but raw deflate in the wild; sniff the zlib header. */
private fun inflate(input: InputStream): InputStream {
    val p = PushbackInputStream(input, 2)
    val b0 = p.read()
    if (b0 == -1) return p
    val b1 = p.read()
    if (b1 != -1) p.unread(b1)
    p.unread(b0)
    val zlib = b1 != -1 && (b0 and 0x0F) == 8 && ((b0 shl 8) or b1) % 31 == 0
    return InflaterInputStream(p, Inflater(!zlib))
}

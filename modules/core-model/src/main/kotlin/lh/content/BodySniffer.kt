package lh.content

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** Image formats the body sniffer recognises. [decodable] says whether the desktop viewer can draw it without external help. */
enum class ImageFormat(val label: String, val mime: String) {
    PNG("PNG", "image/png"), JPEG("JPEG", "image/jpeg"), GIF("GIF", "image/gif"), BMP("BMP", "image/bmp"),
    TIFF("TIFF", "image/tiff"), WBMP("WBMP", "image/vnd.wap.wbmp"), ICO("ICO", "image/x-icon"),
    WEBP("WebP", "image/webp"), AVIF("AVIF", "image/avif"), HEIC("HEIC", "image/heic"), SVG("SVG", "image/svg+xml"),
}

/** The ways a body can be looked at. */
enum class Viewer(val label: String) { PRETTY("Pretty"), RAW("Raw"), HEX("Hex"), IMAGE("Image") }

/**
 * What a body is, decided from the declared content type and the bytes together (the bytes win when they disagree).
 *
 * [binary] is true when the bytes are not text in [charset]; [image] is set for a recognised or declared image.
 */
data class BodyKind(val image: ImageFormat?, val binary: Boolean, val charset: Charset, val empty: Boolean = false) {
    /** The viewers that apply, in display order. */
    val available: List<Viewer>
        get() = buildList {
            add(Viewer.PRETTY); add(Viewer.RAW); add(Viewer.HEX)
            if (image != null) add(Viewer.IMAGE)
        }

    /** The viewer to show first. */
    val preferred: Viewer get() = when {
        image != null -> Viewer.IMAGE
        binary -> Viewer.HEX
        else -> Viewer.PRETTY
    }
}

/** Content sniffing for response and request bodies. Pure JVM, no AWT, so the CLI may use it too. */
object BodySniffer {
    /** How many leading bytes are inspected. */
    const val WINDOW = 8192

    fun sniff(contentType: String?, head: ByteArray, length: Int = head.size): BodyKind {
        val n = minOf(length, head.size, WINDOW)
        val ct = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        val declared = declaredCharset(contentType)
        if (n == 0) return BodyKind(declaredImage(ct), binary = false, charset = declared ?: Charsets.UTF_8, empty = true)

        val bom = bomCharset(head, n)
        val charset = bom ?: declared ?: guessWide(head, n) ?: Charsets.UTF_8
        val magic = imageByMagic(head, n)
        if (magic != null) return BodyKind(magic, binary = true, charset = charset)

        // a strongly binary declaration is believed; octet-stream, missing and unknown types are decided by the bytes
        val textual = isDecodableText(head, n, charset)
        val image = declaredImage(ct)
        if (image == SVG_TYPE && textual) return BodyKind(ImageFormat.SVG, binary = false, charset = charset)
        if (image == null && textual && looksLikeSvg(head, n, charset)) return BodyKind(ImageFormat.SVG, binary = false, charset = charset)
        val strongBinary = ct.startsWith("audio/") || ct.startsWith("video/") || ct.startsWith("font/") ||
            ct.contains("pdf") || ct.contains("zip") || ct.contains("protobuf") || ct.contains("wasm") || ct == "application/x-tar" || ct == "application/gzip"
        val binary = strongBinary || !textual
        // a declared raster image whose bytes carry no known signature stays an image attempt (the viewer reports the failure),
        // unless the bytes are plain text (an error page served as image/png is text)
        return BodyKind(if (image == SVG_TYPE || !binary) null else image, binary = binary, charset = charset)
    }

    private val SVG_TYPE = ImageFormat.SVG

    private fun declaredImage(ct: String): ImageFormat? = when (ct) {
        "image/png" -> ImageFormat.PNG
        "image/jpeg", "image/jpg", "image/pjpeg" -> ImageFormat.JPEG
        "image/gif" -> ImageFormat.GIF
        "image/bmp", "image/x-ms-bmp", "image/x-bmp" -> ImageFormat.BMP
        "image/tiff", "image/tif" -> ImageFormat.TIFF
        "image/vnd.wap.wbmp" -> ImageFormat.WBMP
        "image/x-icon", "image/vnd.microsoft.icon", "image/ico" -> ImageFormat.ICO
        "image/webp" -> ImageFormat.WEBP
        "image/avif" -> ImageFormat.AVIF
        "image/heic", "image/heif" -> ImageFormat.HEIC
        "image/svg+xml", "image/svg" -> ImageFormat.SVG
        else -> null
    }

    fun declaredCharset(contentType: String?): Charset? {
        val cs = contentType?.let { Regex("charset=\"?([A-Za-z0-9_.:-]+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1) } ?: return null
        return runCatching { Charset.forName(cs) }.getOrNull()
    }

    /** The charset a byte order mark announces, or null. */
    fun bomCharset(b: ByteArray, n: Int = b.size): Charset? {
        fun at(i: Int) = if (i < n) b[i].toInt() and 0xff else -1
        return when {
            at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF -> Charsets.UTF_8
            at(0) == 0xFF && at(1) == 0xFE && at(2) == 0 && at(3) == 0 -> Charset.forName("UTF-32LE")
            at(0) == 0 && at(1) == 0 && at(2) == 0xFE && at(3) == 0xFF -> Charset.forName("UTF-32BE")
            at(0) == 0xFF && at(1) == 0xFE -> Charsets.UTF_16LE
            at(0) == 0xFE && at(1) == 0xFF -> Charsets.UTF_16BE
            else -> null
        }
    }

    /** UTF-16 without a BOM: mostly-ASCII text has a zero in every other byte. */
    private fun guessWide(b: ByteArray, n: Int): Charset? {
        if (n < 4) return null
        var even = 0; var odd = 0
        for (i in 0 until n) if (b[i].toInt() == 0) { if (i % 2 == 0) even++ else odd++ }
        val pairs = n / 2
        return when {
            odd * 10 >= pairs * 8 && even == 0 -> Charsets.UTF_16LE
            even * 10 >= pairs * 8 && odd == 0 -> Charsets.UTF_16BE
            else -> null
        }
    }

    private fun u(b: ByteArray, i: Int) = b[i].toInt() and 0xff

    private fun startsWith(b: ByteArray, n: Int, vararg sig: Int): Boolean = n >= sig.size && sig.indices.all { sig[it] < 0 || u(b, it) == sig[it] }

    /** The image format the leading bytes announce, or null. */
    fun imageByMagic(b: ByteArray, n: Int = b.size): ImageFormat? = when {
        startsWith(b, n, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> ImageFormat.PNG
        startsWith(b, n, 0xFF, 0xD8, 0xFF) -> ImageFormat.JPEG
        startsWith(b, n, 0x47, 0x49, 0x46, 0x38, -1, 0x61) && (u(b, 4) == 0x37 || u(b, 4) == 0x39) -> ImageFormat.GIF
        isBmp(b, n) -> ImageFormat.BMP
        startsWith(b, n, 0x49, 0x49, 0x2A, 0x00) || startsWith(b, n, 0x4D, 0x4D, 0x00, 0x2A) -> ImageFormat.TIFF
        n >= 22 && startsWith(b, n, 0, 0, 1, 0) && u(b, 4) in 1..255 && u(b, 5) == 0 && u(b, 9) == 0 -> ImageFormat.ICO
        n >= 12 && startsWith(b, n, 0x52, 0x49, 0x46, 0x46) && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> ImageFormat.WEBP
        n >= 12 && String(b, 4, 4, Charsets.ISO_8859_1) == "ftyp" -> when (String(b, 8, 4, Charsets.ISO_8859_1)) {
            "avif", "avis" -> ImageFormat.AVIF
            "heic", "heix", "hevc", "mif1", "msf1" -> ImageFormat.HEIC
            else -> null
        }
        else -> null
    }

    private fun isBmp(b: ByteArray, n: Int): Boolean {
        if (n < 18 || u(b, 0) != 0x42 || u(b, 1) != 0x4D) return false
        // reserved fields are zero and the DIB header size is one of the known values; "BM" at the start of a text file is not a bitmap
        val dib = u(b, 14) or (u(b, 15) shl 8) or (u(b, 16) shl 16) or (u(b, 17) shl 24)
        return u(b, 6) == 0 && u(b, 7) == 0 && u(b, 8) == 0 && u(b, 9) == 0 && dib in setOf(12, 40, 52, 56, 64, 108, 124)
    }

    private fun looksLikeSvg(b: ByteArray, n: Int, cs: Charset): Boolean {
        val s = String(b, 0, minOf(n, 2048), cs).removePrefix("﻿")
        var t = s.trimStart()
        while (true) {
            t = when {
                t.startsWith("<?") -> t.substringAfter("?>", "").trimStart()
                t.startsWith("<!--") -> t.substringAfter("-->", "").trimStart()
                t.startsWith("<!DOCTYPE", true) -> t.substringAfter('>', "").trimStart()
                else -> break
            }
        }
        return t.startsWith("<svg") && (t.length == 4 || t[4].isWhitespace() || t[4] == '>')
    }

    /** True when the leading bytes decode cleanly in [charset] and hold no control characters other than whitespace. */
    private fun isDecodableText(b: ByteArray, n: Int, cs: Charset): Boolean {
        val dec = cs.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        // the window may end inside a multi-byte character: only a complete window must decode to the very end
        val out = java.nio.CharBuffer.allocate(n + 4)
        val res = dec.decode(ByteBuffer.wrap(b, 0, n), out, false)
        if (res.isError) return false
        out.flip()
        var bad = 0
        for (i in 0 until out.length) {
            val c = out[i]
            if (c == '﻿' && i == 0) continue
            if ((c.code < 32 && c != '\t' && c != '\n' && c != '\r' && c != '\u000c' && c != '\u001b') || c.code == 0x7f || c == '�') bad++
        }
        return bad == 0
    }
}

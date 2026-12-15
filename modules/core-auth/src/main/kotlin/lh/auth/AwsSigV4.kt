package lh.auth

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

data class AwsCredentials(val accessKeyId: String, val secretAccessKey: String, val sessionToken: String? = null)

/** AWS Signature Version 4 (header-based). Pure: all inputs explicit, including [now]. */
object AwsSigV4 {
    private val amzFmt = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

    fun uriEncode(s: String, encodeSlash: Boolean = true): String {
        val sb = StringBuilder()
        for (b in s.toByteArray(StandardCharsets.UTF_8)) {
            val c = b.toInt().toChar()
            if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_' || c == '.' || c == '~' || (c == '/' && !encodeSlash)) sb.append(c)
            else sb.append('%').append("%02X".format(b.toInt() and 0xff))
        }
        return sb.toString()
    }

    fun sign(
        req: AuthRequest, creds: AwsCredentials, region: String, service: String,
        now: Instant = Instant.now(), includeContentSha256: Boolean = false, s3: Boolean = service == "s3",
    ) {
        val amzDate = amzFmt.format(now)
        val dateStamp = amzDate.substring(0, 8)
        val uri = req.uri()
        val hostValue = req.header("Host") ?: buildString {
            append(uri.host)
            val defaultPort = if (uri.scheme.equals("https", true)) 443 else 80
            if (uri.port != -1 && uri.port != defaultPort) append(':').append(uri.port)
        }
        req.setHeader("X-Amz-Date", amzDate)
        creds.sessionToken?.let { req.setHeader("X-Amz-Security-Token", it) }
        val payloadHash = Codec.hex(Codec.digest("SHA-256", req.body ?: ByteArray(0)))
        if (includeContentSha256) req.setHeader("X-Amz-Content-Sha256", payloadHash)

        val signable = linkedMapOf<String, MutableList<String>>()
        signable.getOrPut("host") { mutableListOf() } += hostValue
        for ((k, v) in req.headers) {
            val n = k.lowercase()
            if (n == "host" || !(n == "content-type" || n == "content-md5" || n.startsWith("x-amz-"))) continue
            signable.getOrPut(n) { mutableListOf() } += v.trim().replace(Regex("\\s+"), " ")
        }
        val names = signable.keys.sorted()
        val canonicalHeaders = names.joinToString("") { "$it:${signable.getValue(it).joinToString(",")}\n" }
        val signedHeaders = names.joinToString(";")

        val canonicalRequest = listOf(
            req.method.uppercase(), canonicalPath(uri.rawPath, s3), canonicalQuery(uri.rawQuery),
            canonicalHeaders, signedHeaders, payloadHash,
        ).joinToString("\n")
        val scope = "$dateStamp/$region/$service/aws4_request"
        val stringToSign = "AWS4-HMAC-SHA256\n$amzDate\n$scope\n" +
            Codec.hex(Codec.digest("SHA-256", canonicalRequest.toByteArray(StandardCharsets.UTF_8)))
        var k = Codec.hmac("HmacSHA256", "AWS4${creds.secretAccessKey}".toByteArray(StandardCharsets.UTF_8), dateStamp.toByteArray())
        for (part in listOf(region, service, "aws4_request")) k = Codec.hmac("HmacSHA256", k, part.toByteArray())
        val signature = Codec.hex(Codec.hmac("HmacSHA256", k, stringToSign.toByteArray(StandardCharsets.UTF_8)))
        req.setHeader(
            "Authorization",
            "AWS4-HMAC-SHA256 Credential=${creds.accessKeyId}/$scope, SignedHeaders=$signedHeaders, Signature=$signature",
        )
    }

    private fun canonicalPath(rawPath: String?, s3: Boolean): String {
        val p = rawPath.orEmpty().ifEmpty { "/" }
        if (s3) return p
        val out = ArrayDeque<String>()
        for (seg in p.split('/')) when (seg) {
            "", "." -> {}
            ".." -> out.removeLastOrNull()
            else -> out.addLast(seg)
        }
        val trailing = if (p.endsWith("/") && out.isNotEmpty()) "/" else ""
        return "/" + out.joinToString("/") { uriEncode(it) } + trailing
    }

    private fun canonicalQuery(rawQuery: String?): String {
        if (rawQuery.isNullOrEmpty()) return ""
        return rawQuery.split('&').filter { it.isNotEmpty() }.map {
            val i = it.indexOf('=')
            val k = URLDecoder.decode(if (i < 0) it else it.substring(0, i), StandardCharsets.UTF_8)
            val v = if (i < 0) "" else URLDecoder.decode(it.substring(i + 1), StandardCharsets.UTF_8)
            uriEncode(k) to uriEncode(v)
        }.sortedWith(compareBy({ it.first }, { it.second })).joinToString("&") { "${it.first}=${it.second}" }
    }
}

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
        unsignedPayload: Boolean = false, regionSet: String? = null, signAllHeaders: Boolean = false,
    ) {
        val v4a = regionSet != null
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
        if (v4a) req.setHeader("X-Amz-Region-Set", regionSet!!)
        val payloadHash = if (unsignedPayload) UNSIGNED else Codec.hex(Codec.digest("SHA-256", req.body ?: ByteArray(0)))
        if (includeContentSha256 || unsignedPayload || s3) req.setHeader("X-Amz-Content-Sha256", payloadHash)

        val signable = linkedMapOf<String, MutableList<String>>()
        signable.getOrPut("host") { mutableListOf() } += hostValue
        for ((k, v) in req.headers) {
            val n = k.lowercase()
            if (n == "host" || n == "authorization" || (signAllHeaders && n in UNSIGNABLE) || (!signAllHeaders && !(n == "content-type" || n == "content-md5" || n.startsWith("x-amz-")))) continue
            signable.getOrPut(n) { mutableListOf() } += v.trim().replace(Regex("\\s+"), " ")
        }
        val names = signable.keys.sorted()
        val canonicalHeaders = names.joinToString("") { "$it:${signable.getValue(it).joinToString(",")}\n" }
        val signedHeaders = names.joinToString(";")

        val canonicalRequest = listOf(
            req.method.uppercase(), canonicalPath(uri.rawPath, s3), canonicalQuery(uri.rawQuery),
            canonicalHeaders, signedHeaders, payloadHash,
        ).joinToString("\n")
        val scope = if (v4a) "$dateStamp/$service/aws4_request" else "$dateStamp/$region/$service/aws4_request"
        val alg = if (v4a) ALG_V4A else "AWS4-HMAC-SHA256"
        val stringToSign = "$alg\n$amzDate\n$scope\n" +
            Codec.hex(Codec.digest("SHA-256", canonicalRequest.toByteArray(StandardCharsets.UTF_8)))
        val signature = signString(creds, dateStamp, region, service, stringToSign, v4a)
        req.setHeader(
            "Authorization",
            "$alg Credential=${creds.accessKeyId}/$scope, SignedHeaders=$signedHeaders, Signature=$signature",
        )
    }

    const val UNSIGNED = "UNSIGNED-PAYLOAD"
    const val ALG_V4A = "AWS4-ECDSA-P256-SHA256"

    /** Headers that proxies or the HTTP stack rewrite; never signed, even with "sign all headers". */
    private val UNSIGNABLE = setOf("user-agent", "x-amzn-trace-id", "expect", "connection", "transfer-encoding", "keep-alive", "upgrade", "proxy-authorization", "x-forwarded-for", "x-forwarded-port", "x-forwarded-proto")

    private fun signString(creds: AwsCredentials, dateStamp: String, region: String, service: String, stringToSign: String, v4a: Boolean): String {
        if (v4a) return Codec.hex(SigV4a.sign(SigV4a.deriveKey(creds.accessKeyId, creds.secretAccessKey), stringToSign.toByteArray(StandardCharsets.UTF_8)))
        var k = Codec.hmac("HmacSHA256", "AWS4${creds.secretAccessKey}".toByteArray(StandardCharsets.UTF_8), dateStamp.toByteArray())
        for (part in listOf(region, service, "aws4_request")) k = Codec.hmac("HmacSHA256", k, part.toByteArray())
        return Codec.hex(Codec.hmac("HmacSHA256", k, stringToSign.toByteArray(StandardCharsets.UTF_8)))
    }

    /**
     * Query-string signing ("presigned URL"): adds `X-Amz-*` query parameters to [req]'s URL, signs only `host`, and uses
     * `UNSIGNED-PAYLOAD` unless [signPayload] (S3 presigned URLs are always unsigned-payload).
     */
    fun presign(
        req: AuthRequest, creds: AwsCredentials, region: String, service: String,
        now: Instant = Instant.now(), expiresSeconds: Int = 900, s3: Boolean = service == "s3", signPayload: Boolean = false, regionSet: String? = null,
    ) {
        val v4a = regionSet != null
        val amzDate = amzFmt.format(now)
        val dateStamp = amzDate.substring(0, 8)
        val scope = if (v4a) "$dateStamp/$service/aws4_request" else "$dateStamp/$region/$service/aws4_request"
        val alg = if (v4a) ALG_V4A else "AWS4-HMAC-SHA256"
        val uri0 = req.uri()
        val hostValue = req.header("Host") ?: buildString {
            append(uri0.host)
            val defaultPort = if (uri0.scheme.equals("https", true)) 443 else 80
            if (uri0.port != -1 && uri0.port != defaultPort) append(':').append(uri0.port)
        }
        val extra = mutableListOf(
            "X-Amz-Algorithm" to alg, "X-Amz-Credential" to "${creds.accessKeyId}/$scope",
            "X-Amz-Date" to amzDate, "X-Amz-Expires" to expiresSeconds.toString(), "X-Amz-SignedHeaders" to "host",
        )
        if (v4a) extra += "X-Amz-Region-Set" to regionSet!!
        // S3 signs the session token as a query parameter; other services add it after signing.
        if (creds.sessionToken != null && s3) extra += "X-Amz-Security-Token" to creds.sessionToken
        fun append(k: String, v: String) {
            val frag = req.url.indexOf('#').takeIf { it >= 0 }
            val base = frag?.let { req.url.substring(0, it) } ?: req.url
            val tail = frag?.let { req.url.substring(it) } ?: ""
            req.url = base + (if (base.contains('?')) "&" else "?") + uriEncode(k) + "=" + uriEncode(v) + tail
        }
        extra.forEach { (k, v) -> append(k, v) }
        val uri = req.uri()
        val payloadHash = if (signPayload && !s3) Codec.hex(Codec.digest("SHA-256", req.body ?: ByteArray(0))) else UNSIGNED
        val canonicalRequest = listOf(
            req.method.uppercase(), canonicalPath(uri.rawPath, s3), canonicalQuery(uri.rawQuery), "host:$hostValue\n", "host", payloadHash,
        ).joinToString("\n")
        val stringToSign = "$alg\n$amzDate\n$scope\n" +
            Codec.hex(Codec.digest("SHA-256", canonicalRequest.toByteArray(StandardCharsets.UTF_8)))
        append("X-Amz-Signature", signString(creds, dateStamp, region, service, stringToSign, v4a))
        if (creds.sessionToken != null && !s3) append("X-Amz-Security-Token", creds.sessionToken)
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

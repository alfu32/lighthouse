package lh.http

import lh.model.Body
import lh.model.HttpSpec
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Builds OkHttp requests from the (already interpolated) model. Rebuilt for every redirect hop so bodies are re-readable. */
internal class RequestFactory(private val cfg: HttpEngineConfig, private val spec: HttpSpec) {
    private val warnings = mutableListOf<String>()
    fun warnings(): List<String> = warnings

    private val enabledHeaders = spec.headers.filter { it.enabled && it.key.isNotBlank() }
    private fun userHeader(name: String) = enabledHeaders.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    fun initialUrl(): HttpUrl {
        val raw = spec.url.trim()
        val withScheme = if (raw.contains("://")) raw else "http://$raw"
        val base = withScheme.toHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid URL: ${spec.url}")
        val q = spec.query.filter { it.enabled && it.key.isNotBlank() }
        if (q.isEmpty()) return base
        return base.newBuilder().apply { q.forEach { addQueryParameter(it.key, it.value) } }.build()
    }

    fun method(): String = spec.method.trim().uppercase().ifEmpty { "GET" }

    fun headers(url: HttpUrl, dropSensitive: Boolean): Headers {
        val b = Headers.Builder()
        for (h in enabledHeaders) {
            if (dropSensitive && (h.key.equals("Authorization", true) || h.key.equals("Cookie", true))) continue
            b.addUnsafeNonAscii(h.key.trim(), h.value)
        }
        if (userHeader("User-Agent") == null) b.add("User-Agent", cfg.userAgent)
        if (userHeader("Accept-Encoding") == null) b.add("Accept-Encoding", if (cfg.decompress) "gzip, deflate, br" else "identity")
        return b.build()
    }

    /** Returns null when [method] cannot carry a body (GET/HEAD). */
    fun body(method: String): RequestBody? {
        val built = buildBody()
        return when {
            method == "GET" || method == "HEAD" -> {
                if (built != null && spec.body !is Body.None) warnings += "$method request cannot carry a body; body ignored"
                null
            }
            built != null -> built
            method in BODY_REQUIRED -> ByteArray(0).toRequestBody(null)
            else -> null
        }
    }

    private fun mediaType(fallback: String?): MediaType? = (userHeader("Content-Type") ?: fallback)?.toMediaTypeOrNull()

    private fun buildBody(): RequestBody? = when (val b = spec.body) {
        Body.None -> null
        is Body.Text -> b.content.toRequestBody(mediaType(b.contentType))
        is Body.Form -> FormBody.Builder().apply { b.fields.filter { it.enabled }.forEach { add(it.key, it.value) } }.build()
        is Body.Multipart -> MultipartBody.Builder().setType(MultipartBody.FORM).apply {
            for (p in b.parts) {
                val ct = p.contentType?.toMediaTypeOrNull()
                if (p.filePath != null) {
                    val f = Path.of(p.filePath)
                    if (!Files.isRegularFile(f)) throw IOException("File not found: ${p.filePath}")
                    addPart(MultipartBody.Part.createFormData(p.name, f.fileName.toString(), FileBody(f.toFile().asRequestBody(ct ?: "application/octet-stream".toMediaTypeOrNull()), f.fileName.toString())))
                } else {
                    addPart(MultipartBody.Part.createFormData(p.name, null, (p.value ?: "").toRequestBody(ct)))
                }
            }
        }.build()
        is Body.File -> {
            val f = Path.of(b.path)
            if (!Files.isRegularFile(f)) throw IOException("File not found: ${b.path}")
            FileBody(f.toFile().asRequestBody(mediaType("application/octet-stream")), f.fileName.toString())
        }
    }

    fun build(url: HttpUrl, method: String, body: RequestBody?, headers: Headers, collector: TimingCollector, log: ExchangeLog, plan: HeaderPlan? = null): Request =
        Request.Builder().url(url).headers(headers).method(method, body)
            .tag(TimingCollector::class.java, collector).tag(ExchangeLog::class.java, log).tag(HeaderPlan::class.java, plan).build()
}

private val BODY_REQUIRED = setOf("POST", "PUT", "PATCH", "PROPPATCH", "REPORT")

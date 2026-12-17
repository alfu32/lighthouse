package lh.net

import kotlinx.serialization.Serializable

/**
 * The `proxy` block of `lighthouse.yaml` (FR-PROXY-07). [mode]: `inherit` (default: the app setting), `none`, `system`, `manual`, `pac`.
 * Credentials never live in collection files: [user] and [password] may only be `{{variable}}` references (environment or secret
 * variables); literal values are ignored. [pac] is an http(s) URL or a file inside the collection folder.
 */
@Serializable
data class ProxyOverride(
    val mode: String = "inherit",
    /** `http` (default), `socks5` or `socks4`. */
    val type: String = "http",
    val host: String = "",
    val port: Int = 0,
    val user: String? = null,
    val password: String? = null,
    val noProxy: List<String> = emptyList(),
    val pac: String? = null,
) {
    val inherits: Boolean get() = mode.equals("inherit", true)
}

/** What a collection's proxy block turned into for one request. [resolver] null = use the app setting; [note] is shown in the request log. */
data class ProxyOverrideOutcome(val resolver: ProxyResolver?, val note: String? = null)

/** Applies the trust and path rules to a collection's proxy block. Implemented where PAC support lives (module core-net). */
fun interface ProxyOverrideProvider {
    fun resolve(override: ProxyOverride, collectionRoot: java.nio.file.Path, trusted: Boolean, interpolate: (String) -> String): ProxyOverrideOutcome
}

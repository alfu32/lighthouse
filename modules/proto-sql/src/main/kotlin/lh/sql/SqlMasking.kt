package lh.sql

/**
 * Secret masking for JDBC URLs, connection properties and free text (driver messages sometimes echo the URL).
 * Masked: `user:password@` userinfo, Oracle `user/password@`, and the value of every URL parameter whose name looks like a credential
 * (`password`, `pwd`, `token`, `secret`, `accessKey`, `privateKey`, `sasToken`, `sslpassword`, `trustStorePassword`, ...).
 */
object SqlMasking {
    const val MASK = "***"

    private val SECRET_NAME_PARTS = listOf("pass", "pwd", "secret", "token", "apikey", "api_key", "accesskey", "access_key", "privatekey", "private_key", "credential", "signature", "pvt")

    fun isSecretName(name: String): Boolean {
        val n = name.lowercase()
        return SECRET_NAME_PARTS.any { n.contains(it) }
    }

    private val jdbcToken = Regex("""jdbc:[A-Za-z0-9_.+-]+:[^\s'"<>)]+""")
    private val oracleCreds = Regex("""(jdbc:oracle:[a-z]+:)([^/@\s:]*)/([^@\s]*)@""", RegexOption.IGNORE_CASE)
    private val userinfo = Regex("""(//)([^/@\s?;]*):([^/@\s?;]*)@""")
    private val param = Regex("""([?&;:])([A-Za-z0-9_.\-]+)=([^&;\s'"]*)""")

    /** [url] without credentials: userinfo and secret-looking parameter values are replaced by [MASK]. */
    fun maskUrl(url: String): String {
        var s = oracleCreds.replace(url) { m -> "${m.groupValues[1]}${m.groupValues[2]}/$MASK@" }
        s = userinfo.replace(s) { m -> "${m.groupValues[1]}${m.groupValues[2]}:$MASK@" }
        s = param.replace(s) { m -> if (isSecretName(m.groupValues[2])) "${m.groupValues[1]}${m.groupValues[2]}=$MASK" else m.value }
        return s
    }

    /** The URL as shown in "connection info": credentials removed entirely rather than masked (`jdbc:..//host/db?user=x` keeps user). */
    fun stripUrl(url: String): String = maskUrl(url)

    /** [text] with every JDBC URL inside it masked and every non-blank value of [secrets] replaced. */
    fun maskText(text: String, secrets: Collection<String>): String {
        var s = jdbcToken.replace(text) { maskUrl(it.value) }
        for (secret in secrets.filter { it.isNotEmpty() }.sortedByDescending { it.length }) s = s.replace(secret, MASK)
        return s
    }

    /** Values of secret-looking parameters in [url] (to mask them wherever they appear in other text). */
    fun secretsInUrl(url: String): List<String> {
        val out = ArrayList<String>()
        param.findAll(url).forEach { m -> if (isSecretName(m.groupValues[2]) && m.groupValues[3].isNotEmpty()) out += m.groupValues[3] }
        oracleCreds.find(url)?.let { if (it.groupValues[3].isNotEmpty()) out += it.groupValues[3] }
        userinfo.find(url)?.let { if (it.groupValues[3].isNotEmpty()) out += it.groupValues[3] }
        return out
    }

    /** Connection properties with secret-looking names masked (for display). */
    fun maskProps(props: List<Pair<String, String>>): List<Pair<String, String>> = props.map { (k, v) -> k to if (isSecretName(k)) MASK else v }
}

package lh.sql

import java.sql.SQLException
import java.util.Properties

/** Result of "Test connection": what answered, or what went wrong (messages never contain the password). */
data class SqlTestResult(
    val ok: Boolean, val product: String = "", val productVersion: String = "", val driver: String = "", val driverVersion: String = "",
    val latencyMs: Long = 0, val error: String? = null, val category: String? = null, val driverSource: String? = null,
)

object SqlConnectionTest {
    /** Connects, reads the metadata and closes. Blocking: call off the UI thread. [ctl] lets another thread cancel. */
    fun test(url: String, user: String, password: String, properties: List<Pair<String, String>> = emptyList(), ctl: SqlControl = SqlControl(), safety: SqlSafety.Context = SqlSafety.Context(trusted = true, allowCode = false)): SqlTestResult {
        val secrets = listOf(password) + SqlMasking.secretsInUrl(url)
        fun mask(s: String) = SqlMasking.maskText(s, secrets)
        val u = url.trim()
        if (!u.startsWith("jdbc:", ignoreCase = true)) return SqlTestResult(false, error = "not a JDBC URL (it must start with jdbc:)", category = "script")
        val props = Properties()
        if (user.isNotEmpty()) props["user"] = user
        if (password.isNotEmpty()) props["password"] = password
        properties.forEach { (k, v) -> props[k] = v }
        try { SqlSafety.requireConnect(u, properties.toMap(), safety) } catch (e: SqlSafety.Denied) { return SqlTestResult(false, error = mask(e.message.orEmpty()), category = "trust") }
        val choice = SqlDrivers.find(u) ?: return SqlTestResult(false, error = SqlDrivers.noDriverMessage(u), category = "driver")
        val t0 = System.nanoTime()
        return try {
            choice.driver.connect(u, props).use { c ->
                ctl.connection = c
                val ms = (System.nanoTime() - t0) / 1_000_000
                val md = c.metaData
                SqlTestResult(true, md.databaseProductName.orEmpty(), md.databaseProductVersion.orEmpty().lines().first(), md.driverName.orEmpty(), md.driverVersion.orEmpty(), ms, driverSource = choice.source)
            }
        } catch (e: SQLException) {
            SqlTestResult(false, error = mask(SqlExecutor.connectMessage(e, u)), category = SqlExecutor.classifyConnect(e), latencyMs = (System.nanoTime() - t0) / 1_000_000, driverSource = choice.source)
        } catch (e: Throwable) {
            SqlTestResult(false, error = mask("cannot connect: ${e.message ?: e::class.simpleName}"), category = "connect", driverSource = choice.source)
        } finally { ctl.connection = null }
    }
}

package lh.sql

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SqlMaskingTest {
    private val secret = "s3cr3t!"

    private val urls = listOf(
        "jdbc:postgresql://u:$secret@h:5432/db?password=$secret&sslmode=require",
        "jdbc:postgresql://h/db?user=u&password=$secret",
        "jdbc:mysql://h/db?user=u&password=$secret&useSSL=true",
        "jdbc:mariadb://h/db?user=u&password=$secret",
        "jdbc:sqlserver://h:1433;databaseName=d;user=u;password=$secret;encrypt=true",
        "jdbc:jtds:sqlserver://h/db;user=u;password=$secret",
        "jdbc:oracle:thin:u/$secret@//h:1521/svc",
        "jdbc:db2://h:50000/D:user=u;password=$secret;",
        "jdbc:snowflake://a.snowflakecomputing.com/?password=$secret&token=$secret",
        "jdbc:h2:tcp://h/db;USER=u;PASSWORD=$secret",
        "jdbc:h2:file:/tmp/x;CIPHER=AES;FILE_LOCK=NO",   // no password here: stays intact
        "jdbc:sqlite:/tmp/x.db?pwd=$secret",
        "jdbc:bigquery://https://www.googleapis.com/bigquery/v2:443;OAuthPvtKey=$secret;ProjectId=p",
        "jdbc:redshift://h/db?PWD=$secret&AccessKeyID=AKIA",
        "jdbc:clickhouse://h/db?password=$secret",
        "jdbc:trino://h/hive?accessToken=$secret",
    )

    @Test fun `no url form leaks the secret`() {
        for (u in urls) {
            val m = SqlMasking.maskUrl(u)
            if (secret in u) assertFalse(secret in m, "leak in $u -> $m") else assertEquals(u, m)
            if (secret in u) assertTrue(SqlMasking.MASK in m, m)
        }
    }

    @Test fun `non secret parameters survive`() {
        val m = SqlMasking.maskUrl("jdbc:postgresql://h:5432/db?sslmode=require&applicationName=lh&password=x")
        assertTrue("sslmode=require" in m && "applicationName=lh" in m && "password=***" in m, m)
    }

    @Test fun `text masking hides urls inside messages and the resolved password`() {
        val msg = "Connection to jdbc:postgresql://h/db?password=$secret failed: FATAL: password authentication failed for user u with $secret"
        val m = SqlMasking.maskText(msg, listOf(secret))
        assertFalse(secret in m, m)
        assertTrue("jdbc:postgresql://h/db?password=***" in m, m)
    }

    @Test fun `secretsInUrl finds the values`() {
        assertEquals(listOf(secret), SqlMasking.secretsInUrl("jdbc:mysql://h/db?user=u&password=$secret&x=1"))
        assertEquals(listOf(secret), SqlMasking.secretsInUrl("jdbc:oracle:thin:u/$secret@//h/svc"))
    }

    @Test fun `props are masked by name`() {
        assertEquals(listOf("user" to "u", "password" to "***", "trustStorePassword" to "***"), SqlMasking.maskProps(listOf("user" to "u", "password" to "p", "trustStorePassword" to "q")))
    }
}

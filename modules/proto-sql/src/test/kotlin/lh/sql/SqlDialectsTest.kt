package lh.sql

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SqlDialectsTest {
    private val samples = mapOf(
        "postgresql" to "jdbc:postgresql://db.example.com:5433/app?sslmode=require&weird_param=1&applicationName=x",
        "mysql" to "jdbc:mysql://localhost:3306/shop?useSSL=true&serverTimezone=UTC",
        "mariadb" to "jdbc:mariadb://h:3307/d?sslMode=verify-full",
        "sqlserver" to "jdbc:sqlserver://srv:1433;databaseName=mydb;encrypt=true;trustServerCertificate=false;custom=1",
        "oracle" to "jdbc:oracle:thin:@//ora.example.com:1521/ORCLPDB1",
        "sqlite" to "jdbc:sqlite:/tmp/data.db?busy_timeout=3000",
        "h2" to "jdbc:h2:tcp://localhost:9092/~/test;MODE=PostgreSQL;X=1",
        "db2" to "jdbc:db2://h:50000/SAMPLE:sslConnection=true;currentSchema=X;",
        "snowflake" to "jdbc:snowflake://acct.snowflakecomputing.com/?db=MYDB&warehouse=WH",
        "redshift" to "jdbc:redshift://c.us-east-1.redshift.amazonaws.com:5439/dev?ssl=true",
        "clickhouse" to "jdbc:clickhouse://h:8123/default?ssl=true",
        "trino" to "jdbc:trino://h:8080/hive/default?SSL=true",
        "presto" to "jdbc:presto://h:8080/hive/default",
        "jtds" to "jdbc:jtds:sqlserver://h:1433/db;ssl=require",
        "firebird" to "jdbc:firebirdsql://h:3050/employee?encoding=UTF8",
        "derby" to "jdbc:derby://h:1527/mydb;create=true",
        "hsqldb" to "jdbc:hsqldb:hsql://h:9001/mydb",
        "bigquery" to "jdbc:bigquery://https://www.googleapis.com/bigquery/v2:443;ProjectId=p;OAuthType=3",
    )

    @Test fun `every sample parses and rebuilds to the same url`() {
        for ((id, url) in samples) {
            val parts = assertNotNull(SqlDialects.parse(url), "$id: $url")
            assertEquals(url, SqlDialects.build(parts), "round trip of $id")
        }
    }

    @Test fun `oracle sid form and file forms round trip`() {
        for (u in listOf("jdbc:oracle:thin:@ora:1521:ORCL", "jdbc:h2:mem:test;DB_CLOSE_DELAY=-1", "jdbc:h2:file:/tmp/db;MODE=MySQL", "jdbc:sqlite::memory:", "jdbc:derby:memory:t;create=true", "jdbc:hsqldb:mem:x", "jdbc:hsqldb:file:/tmp/x;shutdown=true", "jdbc:derby:/tmp/dbdir;create=true")) {
            val parts = assertNotNull(SqlDialects.parse(u), u)
            assertEquals(u, SqlDialects.build(parts), u)
        }
        assertEquals("sid", SqlDialects.parse("jdbc:oracle:thin:@ora:1521:ORCL")!!.form)
        assertEquals("ORCL", SqlDialects.parse("jdbc:oracle:thin:@ora:1521:ORCL")!!.database)
    }

    @Test fun `parts from the form build a url and unknown parameters are preserved in order`() {
        val p = SqlDialects.parse(samples.getValue("postgresql"))!!
        assertEquals("db.example.com", p.host); assertEquals("5433", p.port); assertEquals("app", p.database)
        assertEquals(listOf("sslmode", "weird_param", "applicationName"), p.extras.map { it.first })
        val edited = p.copy(host = "other", extras = p.extras + ("extra" to "y"))
        assertEquals("jdbc:postgresql://other:5433/app?sslmode=require&weird_param=1&applicationName=x&extra=y", SqlDialects.build(edited))
    }

    @Test fun `every dialect builds a plausible url from empty parts`() {
        for (d in SqlDialects.all) for (f in d.forms) {
            val u = SqlDialects.build(JdbcParts(d.id, f.id, host = "h", port = "1", database = "db"))
            assertTrue(u.startsWith("jdbc:"), "${d.id}/${f.id}: $u")
        }
    }

    @Test fun `unknown urls do not parse and dialect lookup works`() {
        assertEquals(null, SqlDialects.parse("jdbc:vendor://x/y"))
        assertEquals("sqlserver", SqlDialects.forUrl("jdbc:sqlserver://x")?.id)
        assertEquals("postgresql", SqlDialects.forUrl("jdbc:postgresql://x/y")?.id)
        assertTrue(SqlDialects.all.size >= 19 && SqlDialects.all.map { it.id }.toSet().size == SqlDialects.all.size)
        for (id in listOf("postgresql", "mysql", "mariadb", "sqlserver", "oracle", "sqlite", "h2", "db2", "snowflake", "redshift", "clickhouse", "cockroachdb", "jtds", "firebird", "derby", "hsqldb", "trino", "presto", "bigquery", "other")) assertNotNull(SqlDialects.byId(id), id)
    }

    @Test fun `bundled flag matches what is on the classpath`() {
        for (d in SqlDialects.all.filter { it.bundled }) assertEquals("bundled", SqlDrivers.statusFor(d), d.id)
        for (d in SqlDialects.all.filter { !it.bundled && it.driverClass.isNotEmpty() }) assertEquals("missing", SqlDrivers.statusFor(d), d.id)
    }
}

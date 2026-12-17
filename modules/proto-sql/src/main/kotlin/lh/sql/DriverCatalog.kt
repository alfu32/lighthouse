package lh.sql

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * One file in the Maven Central repository: coordinates, size and SHA-256 are pinned here, in the source, and nowhere else. The download URL is
 * computed from these fields only ([DriverCatalog.urlOf]); no collection, variable, request or JDBC URL can influence it.
 */
data class DriverArtifact(
    val group: String,
    val artifact: String,
    val version: String,
    val fileName: String,
    val sizeBytes: Long,
    /** Lower-case hex SHA-256 of the file. */
    val sha256: String,
    val classifier: String? = null,
) {
    /** `group:artifact:version[:classifier]` */
    val coordinates: String get() = listOfNotNull(group, artifact, version, classifier).joinToString(":")
    /** Path below the repository root. */
    val repositoryPath: String get() = group.replace('.', '/') + "/$artifact/$version/$fileName"
}

/**
 * A driver Lighthouse knows how to fetch (or, with [manualUrl], only where to get it). [driverClasses] are the `java.sql.Driver` classes the JAR registers;
 * the downloaded JAR must contain at least one of them. [companions] are JARs the driver cannot work without; they are installed next to it and loaded in
 * the same class loader.
 */
data class CatalogEntry(
    val dialect: String,
    val name: String,
    val main: DriverArtifact?,
    val licenceName: String,
    val licenceUrl: String,
    val driverClasses: List<String>,
    val companions: List<DriverArtifact> = emptyList(),
    /** A vendor page for drivers that are not on Maven Central: nothing can be downloaded, the user adds the JAR. */
    val manualUrl: String? = null,
    val note: String = "",
) {
    val downloadable: Boolean get() = main != null
    val version: String get() = main?.version.orEmpty()
    /** The main file and its companions, in install order. */
    val files: List<DriverArtifact> get() = listOfNotNull(main) + companions
    val totalBytes: Long get() = files.sumOf { it.sizeBytes }
}

/** The pinned catalog of drivers that are not bundled. Verified against the repository's published checksums when the versions were chosen (docs/sql.md). */
object DriverCatalog {
    /** The only host a driver is downloaded from. */
    const val BASE_URL = "https://repo1.maven.org/maven2/"

    private const val APACHE = "https://www.apache.org/licenses/LICENSE-2.0"

    private fun art(group: String, artifact: String, version: String, size: Long, sha: String, classifier: String? = null) =
        DriverArtifact(group, artifact, version, "$artifact-$version" + (classifier?.let { "-$it" } ?: "") + ".jar", size, sha, classifier)

    @Volatile private var replaced: List<CatalogEntry>? = null

    /** The pinned catalog (tests may swap it, see [replaceForTests]). */
    val entries: List<CatalogEntry> get() = replaced ?: builtIn

    /** Tests only: serve [list] as the catalog (null restores the pinned one), so a fake repository can stand in for a real driver. */
    @InternalDriverTestApi fun replaceForTests(list: List<CatalogEntry>?) { replaced = list }

    val builtIn: List<CatalogEntry> = listOf(
        CatalogEntry("mysql", "MySQL Connector/J", art("com.mysql", "mysql-connector-j", "26.10.0", 2618793, "cef70caf532833c9ab8f41f74773ce22c08bf503fad215c9c2ee1e9db87e759e"),
            "GPL-2.0 with the Universal FOSS Exception", "https://oss.oracle.com/licenses/universal-foss-exception/", listOf("com.mysql.cj.jdbc.Driver")),
        CatalogEntry("mariadb", "MariaDB Connector/J", art("org.mariadb.jdbc", "mariadb-java-client", "4.0.0", 817345, "bb1211dac59ef4c54b7a8ad4755a913d36d2e81b34ca1d4cb9ffa9d5633df01f"),
            "LGPL-2.1-or-later", "https://spdx.org/licenses/LGPL-2.1-or-later.html", listOf("org.mariadb.jdbc.Driver")),
        CatalogEntry("oracle", "Oracle JDBC (ojdbc11)", art("com.oracle.database.jdbc", "ojdbc11", "23.26.4.0.0", 8828929, "df977e9291499cd4ceee7d577462c285987dd2ad0216637c0865eb98956a9e6e"),
            "Oracle Free Use Terms and Conditions (FUTC)", "https://www.oracle.com/downloads/licenses/oracle-free-license.html", listOf("oracle.jdbc.OracleDriver")),
        CatalogEntry("db2", "IBM Db2 (JCC)", art("com.ibm.db2", "jcc", "12.1.5.0", 6630167, "04150111a29370247d162c3f05b8e938bf1314f19a63ad9a5302d88dd478e8e8"),
            "IBM International Program License Agreement (IPLA)", "https://www.ibm.com/support/customer/csol/terms/?ref=L-HJHH-A2W6TH-01-06-2026-zz-en", listOf("com.ibm.db2.jcc.DB2Driver")),
        CatalogEntry("snowflake", "Snowflake JDBC", art("net.snowflake", "snowflake-jdbc", "4.4.2", 99370512, "8dcc192a7d5452f29c49a21d2f4e347ec3591fb138345ce9a00f15cafb67d2f8"),
            "Apache-2.0", APACHE, listOf("net.snowflake.client.api.driver.SnowflakeDriver", "net.snowflake.client.jdbc.SnowflakeDriver"),
            note = "The self-contained JAR (dependencies included), about 95 MiB."),
        CatalogEntry("clickhouse", "ClickHouse JDBC (all)", art("com.clickhouse", "clickhouse-jdbc", "0.11.3", 13767454, "23ec70e651d69b6e761a1a3fed2fcff749c99a97c39696087d7ca8177ef2a2a2", classifier = "all"),
            "Apache-2.0", APACHE, listOf("com.clickhouse.jdbc.ClickHouseDriver", "com.clickhouse.jdbc.Driver"), note = "The self-contained `all` JAR."),
        CatalogEntry("trino", "Trino JDBC", art("io.trino", "trino-jdbc", "484", 10586075, "46476af2968e6f3234e8b22d7e29c26e6d7213ce88ab546a29c4c318c921cd34"),
            "Apache-2.0", APACHE, listOf("io.trino.jdbc.TrinoDriver")),
        CatalogEntry("presto", "Presto JDBC", art("com.facebook.presto", "presto-jdbc", "0.300", 15546860, "f1341eef07b50a8933c8ba72232bf08ec237a8b47086ca2bce698eea3247ae14"),
            "Apache-2.0", APACHE, listOf("com.facebook.presto.jdbc.PrestoDriver")),
        CatalogEntry("redshift", "Amazon Redshift JDBC 4.2", art("com.amazon.redshift", "redshift-jdbc42", "2.3.0", 1144117, "133009e292b583654c45e37bce15947d4e17a60a5804f730cb8abd22320b4295"),
            "Apache-2.0", "https://github.com/aws/amazon-redshift-jdbc-driver/blob/master/LICENSE", listOf("com.amazon.redshift.Driver", "com.amazon.redshift.jdbc42.Driver"),
            note = "User and password authentication. IAM authentication needs the AWS SDK, which is not included."),
        CatalogEntry("firebird", "Jaybird (Firebird)", art("org.firebirdsql.jdbc", "jaybird", "6.0.7", 1603885, "c0186747e4d56c6083095b722a6da2ae513735c9e6f53c17e48a42f4c4a12158"),
            "LGPL-2.1 or modified BSD", "https://www.gnu.org/copyleft/lesser.html", listOf("org.firebirdsql.jdbc.FBDriver")),
        CatalogEntry("derby", "Apache Derby (embedded engine)", art("org.apache.derby", "derby", "10.17.1.0", 3544643, "764e4c133f860a8876e835ef2306efecad27a742d27f05bc4bce669432c6b397"),
            "Apache-2.0", APACHE, listOf("org.apache.derby.iapi.jdbc.AutoloadedDriver"),
            companions = listOf(art("org.apache.derby", "derbyshared", "10.17.1.0", 88762, "fb68bab30785375c1f8cb5e9583b349750f8904d6f7ee15ce8e1c30b6be30ef4")),
            note = "Embedded and in-memory databases. Connecting to a Derby network server needs derbyclient (add it yourself)."),
        CatalogEntry("hsqldb", "HSQLDB", art("org.hsqldb", "hsqldb", "2.7.4", 1662185, "5fab2bb4384ac06b762638c8fa2740c944b8d080e4796c0c6c2af8b90dd4e5ad"),
            "HSQLDB License (BSD)", "http://hsqldb.org/web/hsqlLicense.html", listOf("org.hsqldb.jdbc.JDBCDriver")),
        CatalogEntry("jtds", "jTDS (SQL Server, Sybase)", art("net.sourceforge.jtds", "jtds", "1.3.1", 317816, "aac05ebf5504c91b29420129b02dd878a86c52f8fa6eccf9235e0bfd7a60bef1"),
            "LGPL-2.1", "https://www.gnu.org/copyleft/lesser.html", listOf("net.sourceforge.jtds.jdbc.Driver")),
        // Not on Maven Central: the vendor's page, nothing is downloaded.
        CatalogEntry("bigquery", "Google BigQuery (Simba)", null, "Google terms", "https://cloud.google.com/bigquery/docs/reference/odbc-jdbc-drivers",
            listOf("com.simba.googlebigquery.jdbc.Driver"), manualUrl = "https://cloud.google.com/bigquery/docs/reference/odbc-jdbc-drivers"),
    )

    fun forDialect(id: String): CatalogEntry? = SqlDialects.byId(id)?.id?.let { canonical -> entries.firstOrNull { it.dialect == canonical } }

    /** The download URL of one file: base + repository path of the catalog artifact. Takes catalog data only. */
    fun urlOf(artifact: DriverArtifact, base: String = BASE_URL): String = base.trimEnd('/') + "/" + artifact.repositoryPath

    /** Entry whose main file has this name (used to find companions when a JAR is loaded). */
    internal fun byMainFile(fileName: String): CatalogEntry? = entries.firstOrNull { it.main?.fileName == fileName }

    /** `<home>/drivers`. */
    fun driversDir(home: Path): Path = home.resolve("drivers")

    /** Where the app's per-user state lives: `-Dlh.home`, else `LH_HOME`, else `~/.lighthouse` (the same rule as the TLS settings). */
    fun defaultHome(env: Map<String, String> = System.getenv()): Path =
        (System.getProperty("lh.home")?.takeIf { it.isNotBlank() } ?: env["LH_HOME"]?.takeIf { it.isNotBlank() })?.let(Path::of)
            ?: Path.of(System.getProperty("user.home"), ".lighthouse")

    fun sha256Of(file: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input -> val buf = ByteArray(64 * 1024); while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** True when [file] has the pinned size and hash of [artifact]. */
    fun matches(file: Path, artifact: DriverArtifact): Boolean =
        Files.isRegularFile(file) && runCatching { Files.size(file) == artifact.sizeBytes && sha256Of(file) == artifact.sha256 }.getOrDefault(false)

    /** Cheap check (size only) used for lists; [matches] is the real one. */
    fun looksInstalled(dir: Path, entry: CatalogEntry): Boolean =
        entry.files.isNotEmpty() && entry.files.all { runCatching { Files.size(dir.resolve(it.fileName)) == it.sizeBytes }.getOrDefault(false) }

    /**
     * The main JARs in [dir] that are exactly a catalog download (file name, size AND SHA-256 match, with every companion present): a stray file dropped
     * into the folder is ignored. This is what `lh run` and `lh sql test` load automatically.
     */
    fun scanInstalled(dir: Path, catalog: List<CatalogEntry> = entries): List<Path> {
        if (!Files.isDirectory(dir)) return emptyList()
        return catalog.filter { it.downloadable && looksInstalled(dir, it) && it.files.all { a -> matches(dir.resolve(a.fileName), a) } }
            .map { dir.resolve(it.main!!.fileName) }
    }
}

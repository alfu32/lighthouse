# SQL requests (JDBC)

A request with `protocol: sql` runs one or more SQL statements over JDBC and answers with the result sets. It has the same shape as an HTTP
request: an address (the JDBC URL), credentials, a body (the SQL), variables, scripts and assertions. The connection is usually kept in
variables (`{{db.url}}`, `{{db.user}}`, `{{db.password}}`) so the same request runs against local, test and staging by switching the environment.

![SQL request](../modules/app-desktop/docs/sql-request.png)

```yaml
name: Unpaid orders by country
protocol: sql
sql:
  connection: "{{shop.url}}"          # jdbc:postgresql://host:5432/shop, or a variable that holds it
  user: "{{shop.user}}"
  password: "{{shop.password}}"       # mark the variable secret; a literal here is saved in the file
  sql: |
    select c.name, o.total
    from orders o join customers c on c.id = o.customer_id
    where c.country = :country and o.status <> 'paid'
  params:
    - { name: country, type: string, value: "{{country}}" }
  maxRows: 1000                       # 0 = no limit
  timeoutSeconds: 30                  # 0 = none
  readOnly: false                     # true: refuse statements that change data
  allowCodeExecution: false           # true: allow H2 INIT / CREATE ALIAS, driver class-name properties ... (trusted collections only, see Safety)
  transaction: autocommit             # autocommit | commit | rollback (rollback = a dry run)
  stopOnError: true
  # fetchSize, schema, catalog, properties: [{key, value}] (driver properties) are optional
assertions:
  - { type: row-count, op: gt, value: "0" }
```

## Statements and parameters

The text is split into statements with a real tokenizer: quotes, quoted identifiers, `--`, `#` (MySQL) and block comments, PostgreSQL dollar
quoting, procedure and trigger bodies (`BEGIN ... END`), `DELIMITER //` / `-- delimiter: //` and a lone `/` line (Oracle) are respected.
Statements run in order on one connection. With `stopOnError: true` (default) the first failing statement stops the run; the rest are listed as skipped.

- `:name` is a bound parameter, `?` is a positional one (numbered in the order they appear in the whole script; the parameter is called `1`, `2`, ...). A statement
  cannot mix both. `::` casts and `??` (PostgreSQL) are not parameters. Values are always bound, never pasted into the text.
- `{{variables}}` in the SQL text are replaced BEFORE parsing, like everywhere else: use them for table names and fragments, `:name` for values.
- Parameter types: `string`, `int`, `long`, `decimal`, `double`, `bool`, `date`, `time`, `timestamp`, `uuid`, `json`, `bytes` (base64) and `null` (binds SQL NULL).

## Results

The response is JSON (`content-type: application/json`, header `lh-sql: 1`) with `ok`, `connection` (product, driver, masked URL), `timings`, `updateCount`, `resultSets` (columns with
type and kind, rows as arrays, `truncated`), per-statement `statements` (kind, line, elapsed, warnings, generated keys, error) and `error` (message, `sqlState`, vendor `code`,
`statement`, `line`, `category`). The status is 200, or 500 when a statement failed. Failures before any statement ran (no driver, bad credentials,
network, timeout) fail the request with a one-line message. A statement refused by the safety checks fails the request with category `trust`. A failed statement adds an implicit failing test "sql statements succeeded" unless the request asserts on `sql-state`.

Values: integers above 2^53 and wide decimals are strings (no precision loss), binary is base64 (cells over 1 MiB are cut), dates and times are ISO text, JSON columns are parsed, NULL is `null`.

Scripts: `lh.response.rows` (rows of the first result set as objects), `lh.response.columns`, `lh.response.resultSets`, `lh.response.updateCount`, `lh.response.error`, `lh.response.json()` for the whole document.
A pre-request script can replace the SQL with `lh.request.sql = "..."`; `lh.request.sent.body` shows the prepared statements and bound values (secret values masked).

Assertions: `row-count` (path = result set index, ops eq ne gt gte lt lte), `column` (path `index:name`; ops exists, notExists, eq with a value for the first row), `update-count`, `sql-state`
(ops eq, ne, startsWith; an empty value asserts no error). `message-count` counts rows.

## Desktop

- **Connection row:** a status dot (tooltip: masked URL and the driver in use; red when no driver matches), the URL or a `{{variable}}`, `{{ }}` lists variables that hold a `jdbc:` URL, `...` opens the helper.
- **Query:** Ctrl+Enter sends the whole script; "Run selection" (Ctrl+Shift+Enter) sends the selected text, or the statement under the caret, without touching the saved request.
  A failing statement is marked in the editor. "Refresh schema" reads tables and columns (one explicit connection) for completion: table names, `alias.` and `schema.` members. The schema is only read on that button or after a successful "Test connection" in the helper, never while typing, and is kept in memory.
- **Parameters:** one row per `:name` / `?` found in the SQL, created automatically; values keep when the SQL changes.
- **Results:** a grid per result set (a picker when there are several), sortable, filterable, NULL in italics, numbers right-aligned. Copy (selected rows, or all shown) as TSV, CSV, JSON, Markdown or SQL INSERTs; Export to a file.
  Double-clicking a cell opens it in the body viewer (JSON pretty, text, hex for binary, image for image bytes).
- **Docs:** the request's own notes (Markdown), like every other protocol.
- **Messages** (per statement: kind, line, time, rows affected, SQLSTATE, vendor code, warnings), **Sent** (prepared statements and bound values), **Response** (the usual status, headers, tests, console).

![Failing statement](../modules/app-desktop/docs/sql-error.png)

### Connection helper

The `...` button (also "New database connection..." in the `{{ }}` menu, the Variables tab, the context menus of the Variables sidebar tree and the command palette) opens a dialog that builds the JDBC URL from a form: pick the database and the URL form (for example Oracle service name or SID, H2 memory, file or
server), host, port, database or file (Browse), user, password, and options from a list of the driver's documented parameters. The URL text is live in both directions: edit the URL and the form follows when it parses;
parameters the form does not know are kept. The driver status shows whether the driver is bundled, added by you or missing ("Add driver JAR..."). "Test connection" connects off the UI thread (cancellable) and shows product, driver, version and time.
"Save as" writes `<name>.url`, `<name>.user` and `<name>.password` (secret) into the scope you pick (environment, collection, folder, global, this request) and, with "Use in this request", points the request at them.
Credentials stay out of the URL unless you tick "Put user and password in the URL"; a password in a URL is masked everywhere it is shown (logs, reports, errors, the Sent tab).

![Connection helper](../modules/app-desktop/docs/sql-connection.png)

## Drivers

| Database | Driver | Bundled | Licence |
|---|---|---|---|
| PostgreSQL (also CockroachDB, Redshift-compatible URLs) | pgjdbc 42.7 | yes | BSD-2-Clause |
| SQLite | sqlite-jdbc 3.55 | yes (native library for each platform inside the JAR) | Apache-2.0 |
| H2 | H2 2.5 | yes | MPL-2.0 or EPL-1.0 |
| SQL Server | Microsoft mssql-jdbc 13.6 | yes (no integrated Windows authentication) | MIT |
| MySQL, MariaDB, Oracle, Db2, Snowflake, ClickHouse, Trino, Presto, Redshift, Firebird, Derby, HSQLDB, jTDS | the vendor's JAR | no | the vendor's (see the table below) |
| BigQuery and others not on Maven Central | the vendor's JAR | no | the vendor's |

MariaDB Connector/J (LGPL-2.1) is not bundled because the fat jar merges classes instead of keeping each library in its own file; MySQL Connector/J (GPL with exceptions) and the Oracle, Db2 and Snowflake
drivers have licences that do not allow redistribution this way. You can add their JARs yourself, or let Lighthouse fetch them for you:

- **Download (desktop):** in the connection helper, when the driver is missing, **Download driver...** (next to the driver status), or Preferences > Database drivers > **Download...** (a list of the drivers below with installed / not installed; **Remove** deletes a downloaded one again).
  A confirmation shows the name and version, the size, the licence (with a link), the exact source address, the SHA-256 and the sentence "The driver is code from its publisher and runs inside Lighthouse with your privileges."; nothing is fetched until you click **Download**. A progress bar with Cancel follows, then the status reads "added (downloaded)" and the driver works without a restart.
  For a driver that is not on Maven Central (BigQuery) the helper offers **Get the driver...** (the vendor's page to copy) and **Add driver JAR...**.
- **Download (CLI):** `lh sql driver list`, `lh sql driver install <database> [--dir <folder>] [--yes]`, `lh sql driver remove <database>`. `install` prints the name, version, licence, source address and hash and asks on a terminal; without a terminal it refuses unless `--yes` is given.
- **By hand:** Preferences > Database drivers > Add JAR... (or "Add driver JAR..." in the helper); CLI `--driver FILE` (repeatable) or `LH_JDBC_DRIVERS` (a path list using the platform's separator). Lighthouse warns once that the JAR runs inside the app with your privileges.

### Downloaded drivers

| Database | Artifact (Maven Central) | Version | Size | Licence |
|---|---|---|---|---|
| MySQL | `com.mysql:mysql-connector-j` | 26.10.0 | 2.5 MiB | GPL-2.0 with the Universal FOSS Exception |
| MariaDB | `org.mariadb.jdbc:mariadb-java-client` | 4.0.0 | 0.8 MiB | LGPL-2.1-or-later |
| Oracle | `com.oracle.database.jdbc:ojdbc11` | 23.26.4.0.0 | 8.4 MiB | Oracle Free Use Terms and Conditions |
| Db2 | `com.ibm.db2:jcc` | 12.1.5.0 | 6.3 MiB | IBM International Program License Agreement |
| Snowflake | `net.snowflake:snowflake-jdbc (self-contained)` | 4.4.2 | 94.8 MiB | Apache-2.0 |
| ClickHouse | `com.clickhouse:clickhouse-jdbc:all` | 0.11.3 | 13.1 MiB | Apache-2.0 |
| Trino | `io.trino:trino-jdbc` | 484 | 10.1 MiB | Apache-2.0 |
| Presto | `com.facebook.presto:presto-jdbc` | 0.300 | 14.8 MiB | Apache-2.0 |
| Redshift | `com.amazon.redshift:redshift-jdbc42` | 2.3.0 | 1.1 MiB | Apache-2.0 (password authentication; IAM needs the AWS SDK, not included) |
| Firebird | `org.firebirdsql.jdbc:jaybird` | 6.0.7 | 1.5 MiB | LGPL-2.1 or modified BSD |
| Derby (embedded and in-memory) | `org.apache.derby:derby + derbyshared` | 10.17.1.0 | 3.4 MiB + 87 KiB | Apache-2.0 |
| HSQLDB | `org.hsqldb:hsqldb` | 2.7.4 | 1.6 MiB | HSQLDB License (BSD) |
| jTDS (SQL Server, Sybase) | `net.sourceforge.jtds:jtds` | 1.3.1 | 310 KiB | LGPL-2.1 |

The versions, sizes and SHA-256 hashes are pinned in Lighthouse (`DriverCatalog`) and were checked against Maven Central's published checksums; a newer driver release is not picked up until Lighthouse itself is updated. CockroachDB uses the bundled PostgreSQL driver. A Derby network server needs `derbyclient`: add it yourself.

**How a download is protected.** The address is built only from the catalog's coordinates (`https://repo1.maven.org/maven2/<group>/<artifact>/<version>/<file>`); nothing from a collection, an environment, a variable, a request or a JDBC URL can change the host, path, version or hash, and there is no setting for another repository.
Only HTTPS is used and a redirect is followed only to HTTPS (at most three). The file is streamed to a temporary file next to its destination, must have exactly the expected size (a longer or shorter download is aborted), and its SHA-256 must equal the pinned one; otherwise the temporary file is deleted and nothing is installed ("checksum mismatch: expected ..., got ... - nothing was installed").
It is then opened as a JAR (nothing is loaded or run) and must contain the driver class, and only then moved into place atomically. The same proxy (the system's) and certificate trust (Preferences > Security, `tls.yaml`) as for requests apply, so a company proxy or a private CA works the same way.
A driver that cannot work alone (Derby) is installed with its companion JAR, which is checked the same way; if one file fails, none is installed.

**Where files go.** `<config>/drivers/<file name>` where `<config>` is the app's per-user folder (`~/.lighthouse`; `LH_HOME` or `-Dlh.home` move it). The desktop adds the JAR to the driver list in your settings (`driverJars`) and loads it right away; Remove closes it, deletes the file and drops the entry. Installing a driver that is already there with the right hash does nothing ("already installed").
`lh run` and `lh sql test` also load drivers from `<config>/drivers` automatically, but only files that are exactly a catalog download (same file name, size and SHA-256, with their companions): a stray JAR dropped in that folder is ignored. With `--dir` the JAR goes to another folder and is not picked up automatically: pass it with `--driver`.

**What never starts a download.** Sending a request, Test connection, Refresh schema, opening a collection, a variable or a URL, starting the app: none of them fetches a driver. A missing driver fails with "no driver for jdbc:mysql: ... or download it from the connection helper." and the only ways to download are the explicit Download clicks above and `lh sql driver install`.
Licences: a downloaded driver keeps its own licence (shown before the download); Lighthouse does not bundle or redistribute it.

A collection cannot load a driver JAR: the JAR list lives in your settings, not in the request file. User drivers are loaded in their own class loader and take priority over a bundled
driver for the same URL.

## Command line

```
lh run ./collection                                   # sql requests run like any other
lh run ./collection --driver ~/jdbc/ojdbc11.jar       # an extra driver
lh sql dialects                                       # known databases, ports, driver status
lh sql driver list                                    # bundled and downloadable drivers, installed or not
lh sql driver install mysql                           # download, verify and install (asks first; --yes in scripts)
lh sql url postgres --host db.internal --db shop --opt sslmode=require
PGPASS=... lh sql test "jdbc:postgresql://db.internal/shop" -u app --password-env PGPASS
```

`lh sql test` never takes the password as an argument: use `--password-env`, `--password-stdin` or the prompt. `lh doctor` lists the drivers found. `lh run --report-bodies` adds the result document (rows, masked, capped at 256 KiB) as `resultBody` to the JSON report; without it the report only carries the statement summary.

## Safety

- Passwords, URL credentials and secret-looking driver properties (names containing pass, pwd, secret, token, key, credential, signature) are masked in the Sent tab, reports, logs and error messages.
- `readOnly: true` refuses statements that change data or schema before they reach the driver and asks the driver for a read-only connection. It is a guard, not a permission system: use a database account that can only read.
- `transaction: rollback` runs the script in a transaction and rolls it back at the end (a dry run); `commit` commits only if every statement succeeded.
- **A collection cannot run code in the app or open files by pressing Send.** Before connecting, the resolved URL, driver properties and every statement are checked (`SqlSafety`, shared by the desktop, `lh run` and the connection test); what is not allowed is refused with the reason and nothing is opened.
  - *Code features* need a trusted collection (the same trust as scripts: the desktop asks "Trust this collection?", `lh run --trust` or `LH_TRUST=1`) AND `allowCodeExecution: true` on the request (Options tab, with a warning; off by default). A request without a collection is your own: only the option is needed.
  - *Files:* an embedded database file (`jdbc:sqlite:`, `jdbc:h2:file:`/`zip:`/relative or `~` paths, HSQLDB `file:`, Derby directories) outside the collection folder, SQLite `ATTACH` and `VACUUM INTO`, and a SQLite `:resource:` URL need a trusted collection. In-memory databases, files inside the collection folder and server URLs (host:port) need no trust, like HTTP. Relative paths are relative to the process's working directory, not the collection.
  - The desktop asks for trust at Send time when something needs it; declining sends nothing and creates no file. The connection helper's "Test connection" and "Refresh schema" apply the same rules; `lh sql test` is your own command line: it refuses the code features unless `--allow-sql-code` is given.
  - Denied by default (names are compared case-insensitively, after URL-decoding, in the URL after `;`, `?` or `&` and in driver properties; a statement is judged from its tokens, so comments and string literals neither hide nor fake a match, in any statement of a script and in any case):
    - **H2** parameters `INIT`, `DATABASE_EVENT_LISTENER`, `JAVA_OBJECT_SERIALIZER`, `AUTHREALM`, `AUTHZPWD`. Statements: `CREATE ALIAS`, `CREATE AGGREGATE`, `CREATE TRIGGER`, `CREATE LINKED TABLE`, a table `ENGINE` clause, `RUNSCRIPT`, `SCRIPT ... TO`, `BACKUP TO`, `SET DATABASE_EVENT_LISTENER | JAVA_OBJECT_SERIALIZER | DEFAULT_TABLE_ENGINE`, the functions `CSVWRITE`, `CSVREAD`, `FILE_READ`, `FILE_WRITE`, `FILE_EXISTS`, `DATABASE_PATH`, `LINK_SCHEMA`, `FT_*` (also when quoted), and quoted Java class names such as `CALL "java.lang.System.getProperty"(...)`.
    - **SQLite** parameter `enable_load_extension`; statements using `load_extension` (also quoted); `ATTACH` and `VACUUM INTO` (file access, need trust only).
    - **PostgreSQL** (pgjdbc 42.7) parameters `socketFactory`, `socketFactoryArg`, `sslfactory`, `sslfactoryarg`, `sslhostnameverifier`, `sslpasswordcallback`, `authenticationPluginClassName`, `connectExecutor`, `connectExecutorArg`, `classLoaderStrategy`, `loggerFile`, `xmlFactoryFactory`, `jaasLogin`, `jaasApplicationName`, `sspiServiceClass`.
    - **SQL Server** (mssql-jdbc 13.6) parameters `socketFactoryClass`, `socketFactoryConstructorArg`, `trustManagerClass`, `trustManagerConstructorArg`, `accessTokenCallbackClass`, `accessTokenCallback`, `keyStoreAuthentication`, `keyStoreSecret`, `keyStoreLocation`, `jaasConfigurationName`, `useDefaultJaasConfig`.
    - **MySQL / MariaDB** (user-added drivers) `statementInterceptors`, `queryInterceptors`, `connectionLifecycleInterceptors`, `exceptionInterceptors`, `authenticationPlugins`, `defaultAuthenticationPlugin`, `disabledAuthenticationPlugins`, `socketFactory`, `sslFactory`, `logger`, `profilerEventHandler`, `autoDeserialize`, `allowLoadLocalInfile`, `allowUrlInLocalInfile`, `allowLoadLocalInfileInPath`, `serverRSAPublicKeyFile`.
    - **Every driver, including unknown ones:** any parameter whose name ends in `class`, `classname`, `factory`, `plugin(s)`, `callback`, `provider`, `handler`, `listener`, `serializer`, `loader`, `verifier`, `manager` or `interceptor(s)`.
  - Not covered: server-side features of a database you connect to (for example PostgreSQL `COPY ... PROGRAM` runs on the server, not in this app); PostgreSQL `sslcert`/`sslkey`/`sslrootcert` and SQL Server `trustStore`/`clientCertificate` read local files named in the URL (read-only, used as TLS material).
- A driver JAR can only come from your own settings, `--driver` or `LH_JDBC_DRIVERS`. A collection file, an environment, a variable or a URL parameter cannot add a JAR or class path entry (tested).
- TLS to the database is configured in the URL or the driver properties (`sslmode=require`, `encrypt=true`, ...) per the database's driver. The app's certificate trust settings (Preferences > Security) do not apply to JDBC connections.

## Limits

Verified against H2 and SQLite only; PostgreSQL, SQL Server, MySQL and Oracle behaviour (URL shapes, error mapping, value mapping) follows each driver's documentation but has not been run against real servers.
Streaming of very large results is not done: a result is read up to `maxRows` (default 1000) and then marked truncated. `lh.request.params` cannot be set from a pre-request script (use variables). Stored procedures with OUT parameters are not supported.

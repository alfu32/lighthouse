# Third-party notices

Lighthouse bundles the following third-party material in addition to the libraries listed in the build files
(each library keeps its own licence file inside the jars).

## JetBrains Mono

The default code font of the desktop app (editor, text areas, popups) is JetBrains Mono, packaged through
`com.formdev:flatlaf-fonts-jetbrains-mono`.

    Copyright 2020 The JetBrains Mono Project Authors (https://github.com/JetBrains/JetBrainsMono)

It is licensed under the SIL Open Font License, Version 1.1 (https://openfontlicense.org). The full licence text is bundled in the
fat jars as `com/formdev/flatlaf/fonts/jetbrains_mono/OFL.txt`. The font is not sold on its own and its name is not changed.

## JSVG

The response body Image viewer renders SVG with `com.github.weisj:jsvg` 2.2.0 (https://github.com/weisj/jsvg), always with external
resources denied (no files, no network, no scripts).

    Copyright (c) 2021-2025 Jannis Weis

It is licensed under the MIT License; the licence text ships inside the jar (`META-INF`) and in the fat jars.

## JDBC drivers (SQL requests)

The `sql` protocol bundles four JDBC drivers, all unmodified, all registered through `META-INF/services/java.sql.Driver` (merged in the fat jars).
Only permissively licensed, redistributable drivers are bundled. Each keeps its own licence files inside the jars.

| Driver | Version | Licence | Notes |
|---|---|---|---|
| PostgreSQL JDBC Driver (`org.postgresql:postgresql`), https://jdbc.postgresql.org | 42.7.15 | BSD-2-Clause | Copyright (c) 1997, PostgreSQL Global Development Group. Also used for CockroachDB. |
| SQLite JDBC (`org.xerial:sqlite-jdbc`), https://github.com/xerial/sqlite-jdbc | 3.55.0.0 | Apache-2.0 | SQLite itself is public domain. The JAR carries the SQLite engine as shared libraries for about 25 platforms (`org/sqlite/native/<OS>/<arch>/`); the driver extracts the one for the running system to the temp directory and loads it in-process (`System.load`). It starts no process. Per-platform Lighthouse jars keep only their own platform's libraries; the universal jar keeps all of them. |
| H2 Database Engine (`com.h2database:h2`), https://h2database.com | 2.5.252 | MPL-2.0 or EPL-1.0 (Lighthouse uses it under MPL-2.0) | Unmodified binary; its MPL-licensed source is available at https://github.com/h2database/h2database. MPL-2.0 is file-level copyleft: it applies to H2's own files only. |
| Microsoft JDBC Driver for SQL Server (`com.microsoft.sqlserver:mssql-jdbc`), https://github.com/microsoft/mssql-jdbc | 13.6.3 (jre11) | MIT | Copyright (c) Microsoft Corporation. The optional native authentication library `mssql-jdbc_auth` (integrated Windows authentication) is NOT bundled; the driver starts no process. |

Not bundled, on purpose (the user adds the JAR in Preferences > Database drivers, or with `lh run --driver`): MariaDB Connector/J (LGPL-2.1; the fat jars merge
library classes into one archive instead of keeping separate relinkable jars, so Lighthouse does not ship it), MySQL Connector/J (GPLv2 with FOSS exception),
Oracle, IBM Db2, Snowflake, Redshift and other drivers under vendor licences. Lighthouse never downloads a driver.

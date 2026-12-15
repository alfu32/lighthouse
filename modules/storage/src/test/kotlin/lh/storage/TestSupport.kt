package lh.storage

import lh.model.*
import java.nio.file.Files
import java.nio.file.Path

fun tempDir(prefix: String = "lh-test"): Path = Files.createTempDirectory(prefix).also { dir ->
    Runtime.getRuntime().addShutdownHook(Thread { runCatching { Files.walk(dir).sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } })
}

fun httpRequest(name: String, url: String = "http://x/$name", method: String = "GET", body: Body = Body.None, headers: List<KeyValue> = emptyList()) =
    Request(name = name, http = HttpSpec(method = method, url = url, headers = headers, body = body))

fun Path.listNames(): List<String> = Files.list(this).use { s -> s.map { it.fileName.toString() }.toList().sorted() }

package lh.mock

import lh.importers.ImportedFolder
import lh.importers.ImportedItem
import lh.importers.ImportedRequest
import lh.importers.Importers
import lh.storage.CollectionRepository
import lh.storage.Inheritance
import java.nio.file.Files
import java.nio.file.Path

/** [ExampleCollections.fromSource] could not read [source] as a collection or an importable document. */
class ExampleSourceException(message: String) : Exception(message)

/**
 * Reads the saved examples out of a source for [ExampleMocks]: shared by `lh mock generate` / `--from-examples` and the desktop
 * app's "Mock from examples" so both build the same mock.
 */
object ExampleCollections {
    /** [source] is a collection folder, or any importable document (OpenAPI, Postman, Insomnia, Bruno) that carries examples. */
    fun fromSource(source: Path): ExampleMocks.Result {
        val sources = ArrayList<ExampleSource>()
        val name: String
        if (Files.isDirectory(source) && CollectionRepository().isCollection(source)) {
            val c = CollectionRepository().load(source)
            name = c.config.name
            for (item in c.requests()) {
                val http = item.request.http ?: continue
                val eff = Inheritance.resolve(c, item.path)
                sources += ExampleSource(item.path.removeSuffix(".req.yaml"), http.method, eff.url, item.examples.map { e ->
                    val headers = e.headers.filter { it.enabled }.map { it.key to it.value }.toMutableList()
                    e.contentType?.let { ct -> if (headers.none { it.first.equals("content-type", true) }) headers += "Content-Type" to ct }
                    ExampleResponse(e.name, e.status, headers, e.body)
                })
            }
        } else {
            val result = Importers.import(source)
            val col = result.collection ?: throw ExampleSourceException(
                "$source is neither a Lighthouse collection nor an importable document" +
                    result.diagnostics.firstOrNull()?.let { " (${it.message})" }.orEmpty(),
            )
            name = col.name
            fun walk(prefix: String, items: List<ImportedItem>) {
                for (i in items) when (i) {
                    is ImportedFolder -> walk("$prefix${i.name}/", i.items)
                    is ImportedRequest -> {
                        val http = i.request.http ?: continue
                        sources += ExampleSource(prefix + i.name, http.method, http.url, i.examples.map { e -> ExampleResponse(e.name, e.status, e.headers.filter { it.enabled }.map { it.key to it.value }, e.body.orEmpty()) })
                    }
                }
            }
            walk("", col.root.items)
        }
        return ExampleMocks.build(name, sources)
    }

    /** Writes the mock built from [source] to [out] (parents created) and returns what was written; the result's `skipped` explains what was left out. */
    fun generate(source: Path, out: Path): Generated {
        val r = fromSource(source.toAbsolutePath().normalize())
        if (r.def.routes.isEmpty()) throw ExampleSourceException("no saved examples in $source: nothing to serve (save a response as an example, or import an OpenAPI document that documents responses)")
        out.toAbsolutePath().parent?.let(Files::createDirectories)
        Files.writeString(out, ExampleMocks.toYaml(r.def))
        return Generated(out, r.def.routes.size, r.skipped)
    }

    class Generated(val file: Path, val routes: Int, val skipped: List<String>)
}

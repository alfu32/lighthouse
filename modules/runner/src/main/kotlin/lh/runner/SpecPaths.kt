package lh.runner

import lh.model.Request
import java.nio.file.Path

/**
 * Makes the file references of a protocol spec independent of the process working directory: a collection must behave the same
 * whether `lh run` is started from the collection folder, from the repository root or from CI.
 *
 * - gRPC: `importPaths` are relative to the collection; the collection root is always the last import path, so a relative
 *   `protoFiles` entry (and its `import` statements) resolves inside the collection. Certificate and key files are relative to it too.
 * - raw TCP/TLS: `tls.caCertPem` files are relative to the collection.
 * Absolute paths are left alone.
 */
internal object SpecPaths {
    fun resolve(r: Request, root: Path): Request = when (r.protocol) {
        "grpc" -> r.grpc?.let { g ->
            val imports = g.importPaths.map { abs(root, it) }
            r.copy(grpc = g.copy(
                importPaths = if (g.protoFiles.isEmpty() && g.importPaths.isEmpty()) emptyList() else (imports + root.toString()).distinct(),
                caCertFile = g.caCertFile?.let { abs(root, it) },
                clientCertFile = g.clientCertFile?.let { abs(root, it) },
                clientKeyFile = g.clientKeyFile?.let { abs(root, it) },
            ))
        }
        "net" -> r.net?.let { n -> r.copy(net = n.copy(tls = n.tls.copy(caCertPem = n.tls.caCertPem.map { abs(root, it) }))) }
        "soap" -> r.soap?.let { sp -> r.copy(soap = sp.copy(attachments = sp.attachments.map { a -> a.copy(filePath = a.filePath?.let { abs(root, it) }) })) }
        "session" -> r.session?.let { n -> r.copy(session = n.copy(tls = n.tls.copy(caCertPem = n.tls.caCertPem.map { abs(root, it) }))) }
        "ai" -> r.ai?.let { a -> r.copy(ai = a.copy(messages = a.messages.map { m -> m.copy(parts = m.parts.map { p -> if (p.file.isBlank()) p else p.copy(file = abs(root, p.file)) }) })) }
        else -> null
    } ?: r

    private fun abs(root: Path, file: String): String = Path.of(file).let { if (it.isAbsolute) file else root.resolve(file).normalize().toString() }
}

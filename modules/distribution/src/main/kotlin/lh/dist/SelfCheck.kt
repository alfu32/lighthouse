package lh.dist

import java.io.PrintStream
import java.util.ServiceLoader

/**
 * Prints facts about the running jar that only hold if shading was done right (merged `META-INF/services`,
 * readable manifest version, native platform). One `key=value` per line so tests can parse it.
 */
object SelfCheck {
    const val FLAG = "--lh-selfcheck"

    /** ServiceLoader interfaces whose registrations come from several jars and must therefore be merged. */
    val MERGED_SERVICES = listOf(
        "lh.exec.ProtocolEngine",
        "io.grpc.ManagedChannelProvider",
        "io.grpc.NameResolverProvider",
        "io.grpc.LoadBalancerProvider",
        "io.grpc.ServerProvider",
    )

    fun run(out: PrintStream): Int {
        out.println("cli.version=${lh.cli.Versions.current()}")
        out.println("app.version=${lh.app.AppVersion.current()}")
        out.println("platform=${lh.nativebridge.PlatformKey.current()}")
        out.println("jar=${SelfCheck::class.java.protectionDomain?.codeSource?.location}")
        var failed = false
        for (name in MERGED_SERVICES) {
            val impls = try {
                ServiceLoader.load(Class.forName(name)).map { it.javaClass.name }.sorted()
            } catch (e: Throwable) {
                out.println("service.$name.error=${e.javaClass.simpleName}: ${e.message}")
                failed = true
                continue
            }
            out.println("service.$name=${impls.joinToString(",")}")
            if (impls.isEmpty()) failed = true
        }
        val ids = ServiceLoader.load(lh.exec.ProtocolEngine::class.java).map { it.id }.sorted()
        out.println("engines=${ids.joinToString(",")}")
        return if (failed) 1 else 0
    }
}

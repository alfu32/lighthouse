package lh.app.proto

import java.awt.Rectangle
import java.awt.Robot
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.system.exitProcess

/**
 * Manual tool: renders every protocol editor with a live result and writes proto-graphql.png, proto-grpc.png, proto-ws.png,
 * proto-sse.png and proto-net.png into the given directory. Needs a display:
 *   xvfb-run -a -s "-screen 0 1440x900x24" ./gradlew :app-desktop:protoShots
 */
fun main(args: Array<String>) {
    val dir = Path.of(args.getOrElse(0) { "." })
    val dark = args.getOrElse(1) { "light" } == "dark"
    Files.createDirectories(dir)
    var failed = false
    ProtoDemo(dark).use { demo ->
        for ((protocol, file) in listOf("graphql" to "proto-graphql", "grpc" to "proto-grpc", "websocket" to "proto-ws", "sse" to "proto-sse", "net" to "proto-net")) {
            try {
                demo.drive(protocol)
                demo.settle(700)
                demo.edt { demo.frame.repaint() }
                demo.settle(400)
                val f = demo.frame
                val shot = Robot().createScreenCapture(Rectangle(f.x, f.y, f.width, f.height))
                val out = dir.resolve("$file${if (dark) "-dark" else ""}.png")
                ImageIO.write(shot, "png", out.toFile())
                println("wrote $out ${shot.width}x${shot.height}")
            } catch (e: Throwable) { failed = true; System.err.println("$protocol: ${e.message}") }
        }
    }
    exitProcess(if (failed) 1 else 0)
}

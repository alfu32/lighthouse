package lh.dist.pkg

import java.io.File
import kotlin.system.exitProcess

/**
 * Small build-time tool called by the Gradle packaging tasks (never shipped inside the jars):
 *   version-msix <version>                      prints A.B.C.0
 *   version-jpackage <version>                  prints A.B.C
 *   appstream --template F --version V --out F [--date yyyy-MM-dd]
 *   msix-layout --app-image DIR --out DIR --version V --arch x64|arm64 --assets DIR --template F
 */
fun main(args: Array<String>) {
    fun opt(name: String): String? = args.indexOf("--$name").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }
    fun req(name: String) = opt(name) ?: run { System.err.println("missing --$name"); exitProcess(2) }
    try {
        when (args.firstOrNull()) {
            "version-msix" -> println(PackageVersion.msix(args[1]))
            "version-jpackage" -> println(PackageVersion.jpackage(args[1]))
            "appstream" -> {
                val text = Templates.appStream(Templates.read(req("template")), req("version"), opt("date") ?: java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString())
                File(req("out")).also { it.parentFile?.mkdirs() }.writeText(text)
            }
            "msix-layout" -> Msix.layout(File(req("app-image")), File(req("out")), req("version"), req("arch"), File(req("assets")), Templates.read(req("template")))
            else -> { System.err.println("usage: see PackagingTool.kt"); exitProcess(2) }
        }
    } catch (e: IllegalArgumentException) { System.err.println("error: ${e.message}"); exitProcess(1) }
}

package lh.dist

import java.awt.GraphicsEnvironment
import kotlin.system.exitProcess

/**
 * Entry point of the fat JAR (`java -jar lighthouse-<ver>-all.jar [args]`).
 *
 * - no arguments: opens the desktop app when a display is available, otherwise prints the CLI help;
 * - `gui [collection-folder]`: opens the desktop app (fails clearly on a headless machine);
 * - the system property `lh.launcher=cli` (set by the `lh` launcher of the native packages, see packaging/) makes "no arguments"
 *   print the CLI help even when a display exists: the `lh` command must never open a window;
 * - `--lh-selfcheck`: hidden; prints version, platform and the merged ServiceLoader registrations (used by the smoke test);
 * - anything else: exactly the `lh` command line (`run`, `doctor`, `import`, `mock`, `version`, ...).
 */
/** Set by the console launcher (`lh`) of the app image: that launcher is the command line, never the desktop. */
const val LAUNCHER_PROPERTY = "lh.launcher"

fun main(args: Array<String>) {
    when {
        args.firstOrNull() == SelfCheck.FLAG -> exitProcess(SelfCheck.run(System.out))
        args.isEmpty() ->
            if (GraphicsEnvironment.isHeadless() || System.getProperty(LAUNCHER_PROPERTY) == "cli") exitProcess(lh.cli.runCli(arrayOf("--help"))) else lh.app.main(emptyArray())
        args[0] == "gui" ->
            if (GraphicsEnvironment.isHeadless()) {
                System.err.println("error: no display available (headless); use the command line instead, e.g. `lh run <collection>`.")
                exitProcess(2)
            } else lh.app.main(args.drop(1).toTypedArray())
        else -> exitProcess(lh.cli.runCli(args))
    }
}

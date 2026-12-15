package lh.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.terminal
import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import java.nio.file.Files
import java.nio.file.Path

/**
 * `docs/cli.md` is generated from the real command tree (so it cannot drift): every command's `--help`, rendered at a
 * fixed width without colors. Regenerate with `./gradlew :cli:generateCliDocs`; `CliDocsTest` fails when it is stale.
 */
object CliDocs {
    private fun root(): CliktCommand = rootCommand().apply { context { terminal = Terminal(ansiLevel = AnsiLevel.NONE, width = 110, interactive = false) } }

    private fun paths(cmd: CliktCommand, prefix: List<String>): List<List<String>> =
        cmd.registeredSubcommands().flatMap { sub -> val p = prefix + sub.commandName; listOf(p) + paths(sub as CliktCommand, p) }

    fun help(path: List<String>): String = try {
        root().parse(path + "--help"); ""
    } catch (e: PrintHelpMessage) {
        e.context?.command?.getFormattedHelp().orEmpty()
    }

    fun render(): String = buildString {
        append("# `lh` command reference\n\n")
        append("<!-- Generated from the command definitions by `./gradlew :cli:generateCliDocs`. Do not edit by hand. -->\n\n")
        append("Exit codes: `0` success, `1` failed assertions or request errors, `2` usage or runtime error, `3` configuration error.\n\n")
        val all = listOf(emptyList<String>()) + paths(root(), emptyList())
        append("## Commands\n\n")
        all.drop(1).forEach { p -> append("  ".repeat(p.size - 1)).append("- [`lh ").append(p.joinToString(" ")).append("`](#lh-").append(p.joinToString("-")).append(")\n") }
        append('\n')
        for (p in all) {
            append("## `lh").append(if (p.isEmpty()) "" else " " + p.joinToString(" ")).append("`\n\n")
            append("```text\n").append(help(p).replace("\r\n", "\n").lines().joinToString("\n") { it.trimEnd() }.trim('\n')).append("\n```\n\n")
        }
    }.trimEnd() + "\n"

    @JvmStatic fun main(args: Array<String>) {
        val out = Path.of(args.firstOrNull() ?: "docs/cli.md")
        out.toAbsolutePath().parent?.let(Files::createDirectories)
        Files.writeString(out, render())
        println("wrote $out")
    }
}

package lh.cli

/** Bad input the user can fix (missing collection, unknown environment, unreadable data file): exit code 3. */
class ConfigError(message: String) : Exception(message)

/** Exit codes of the CLI contract (FR-RUN-02, NFR-11). */
object ExitCodes {
    const val OK = 0
    const val TEST_FAILURES = 1
    const val RUNTIME_OR_USAGE = 2
    const val CONFIG = 3
}

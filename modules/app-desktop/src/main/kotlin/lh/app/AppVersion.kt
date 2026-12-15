package lh.app

/**
 * The application version, read from the jar manifest (`Implementation-Version`, set from `-Plh.version` by the release
 * workflow). Runs from an IDE or `gradle run` without a manifest fall back to the development marker.
 */
object AppVersion {
    const val DEV = "0.1.0-dev"
    fun current(): String = AppVersion::class.java.`package`?.implementationVersion?.takeIf { it.isNotBlank() } ?: DEV
    /** Title of the main window: `Lighthouse <version>`. */
    fun windowTitle(): String = "Lighthouse ${current()}"
}

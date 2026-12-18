package lh.dist.pkg

/**
 * Maps Lighthouse versions (`0.1.0-alpha.16`, `1.2.3`, `0.0.0-dev.7`) to the numeric versions the package formats need.
 *
 * MSIX / Microsoft Store: four numbers `A.B.C.D`, each 0..65535, the Store requires D = 0 and every upload to be higher than the
 * last, and (to our knowledge, unverified until the first Partner Center submission) A must not be 0. jpackage on Windows and
 * macOS wants plain numbers too. So:
 *
 *   A = major + 1          (so 0.x.y is 1.x.y: A is never 0)
 *   B = minor
 *   C = patch * 1000 + stage * 100 + n      stage: dev 0, alpha 1, beta 2, rc 3, final 9; n = the number after the stage (0 when absent)
 *   D = 0
 *
 * Ordering is preserved: 0.1.0-alpha.9 < 0.1.0-alpha.16 < 0.1.0-beta.1 < 0.1.0-rc.1 < 0.1.0 < 0.1.1-alpha.1. Limits: n <= 99
 * (dev builds clamp to 99, they never go to a store), patch <= 65, minor <= 65535, major <= 65534.
 */
object PackageVersion {
    private val SEMVER = Regex("""^(\d+)\.(\d+)\.(\d+)(?:-([A-Za-z]+)(?:\.(\d+))?)?$""")
    private val STAGES = mapOf("dev" to 0, "local" to 0, "snapshot" to 0, "alpha" to 1, "beta" to 2, "rc" to 3)

    data class Parts(val a: Int, val b: Int, val c: Int)

    fun parts(version: String): Parts {
        val m = SEMVER.matchEntire(version.trim())
            ?: throw IllegalArgumentException("version '$version' is not <major>.<minor>.<patch>[-<alpha|beta|rc|dev>[.<n>]]")
        val major = m.groupValues[1].toInt()
        val minor = m.groupValues[2].toInt()
        val patch = m.groupValues[3].toInt()
        val stageName = m.groupValues[4]
        val stage = if (stageName.isEmpty()) 9 else STAGES[stageName.lowercase()]
            ?: throw IllegalArgumentException("unknown pre-release stage '$stageName' in '$version' (known: ${STAGES.keys.joinToString()})")
        var n = m.groupValues[5].ifEmpty { "0" }.toInt()
        if (n > 99) { require(stage == 0) { "pre-release number $n in '$version' exceeds 99" }; n = 99 }
        require(major + 1 <= 65535 && minor <= 65535) { "major/minor of '$version' exceed 65535" }
        require(patch <= 65) { "patch $patch in '$version' exceeds 65: the build part patch*1000+stage*100+n would pass 65535" }
        return Parts(major + 1, minor, patch * 1000 + stage * 100 + n)
    }

    /** `A.B.C.0`, for AppxManifest.xml Identity/@Version. */
    fun msix(version: String): String = parts(version).let { "${it.a}.${it.b}.${it.c}.0" }

    /** `A.B.C`, for jpackage --app-version. */
    fun jpackage(version: String): String = parts(version).let { "${it.a}.${it.b}.${it.c}" }

    /** Pre-releases are AppStream `development` releases. */
    fun isPreRelease(version: String): Boolean = version.contains('-')
}

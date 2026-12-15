package lh.nativebridge

/** Platform key used for resource folders `native/<os>-<arch>/` (03 §4.2). */
data class PlatformKey(val os: String, val arch: String) {
    override fun toString() = "$os-$arch"
    val isWindows get() = os == "windows"
    val isMac get() = os == "macos"

    /** `qjs` -> `libqjs.so` / `libqjs.dylib` / `libqjs.dll` (mingw naming keeps the `lib` prefix on Windows). */
    fun libraryFileName(base: String): String = when (os) {
        "windows" -> "lib$base.dll"
        "macos" -> "lib$base.dylib"
        else -> "lib$base.so"
    }

    companion object {
        fun parse(text: String): PlatformKey {
            val (os, arch) = text.split('-', limit = 2).also {
                require(it.size == 2) { "platform key must look like linux-x86_64, got '$text'" }
            }
            return PlatformKey(os, arch)
        }

        /** Honors `-Dlh.native.platform=linux-x86_64`. */
        fun current(): PlatformKey {
            System.getProperty("lh.native.platform")?.takeIf { it.isNotBlank() }?.let { return parse(it) }
            val osName = System.getProperty("os.name", "").lowercase()
            val os = when {
                osName.startsWith("windows") -> "windows"
                osName.startsWith("mac") || osName.contains("darwin") -> "macos"
                else -> "linux"
            }
            val arch = when (System.getProperty("os.arch", "").lowercase()) {
                "aarch64", "arm64" -> "aarch64"
                "amd64", "x86_64", "x64" -> "x86_64"
                else -> System.getProperty("os.arch", "unknown").lowercase()
            }
            return PlatformKey(os, arch)
        }
    }
}

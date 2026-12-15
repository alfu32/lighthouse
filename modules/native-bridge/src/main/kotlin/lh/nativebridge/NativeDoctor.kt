package lh.nativebridge

import java.nio.file.Files

data class DoctorCheck(val name: String, val ok: Boolean, val detail: String)

data class DoctorReport(val checks: List<DoctorCheck>) {
    val ok: Boolean get() = checks.all { it.ok }
    fun render(): String = buildString {
        appendLine("Lighthouse native doctor")
        checks.forEach { appendLine("  [${if (it.ok) " ok " else "FAIL"}] ${it.name}: ${it.detail}") }
        appendLine(if (ok) "Result: all checks passed" else "Result: PROBLEMS FOUND (see FAIL lines)")
    }
}

/** Backs `lh doctor` (FR-RUN-11). */
object NativeDoctor {
    fun run(loader: NativeLoader = NativeLoader.default, expectedLibraries: List<String>, abiProbe: ((String, java.lang.foreign.SymbolLookup) -> Unit)? = null): DoctorReport {
        val checks = mutableListOf<DoctorCheck>()
        checks += DoctorCheck("java", true, "${System.getProperty("java.version")} (${System.getProperty("java.vm.name")})")
        checks += DoctorCheck("java>=22 (FFM final)", Runtime.version().feature() >= 22, "feature release ${Runtime.version().feature()}")
        checks += DoctorCheck("platform", true, "${System.getProperty("os.name")} ${System.getProperty("os.arch")} -> ${loader.platform}")
        loader.bundledPlatforms().takeIf { it.isNotEmpty() }?.let { have ->
            checks += DoctorCheck("bundled natives", loader.platform.toString() in have, "this jar carries: ${have.joinToString(", ")}")
        }
        val nativeAccess = NativeLoader::class.java.module.isNativeAccessEnabled
        checks += DoctorCheck("native access", nativeAccess, if (nativeAccess) "enabled" else "not enabled; add --enable-native-access=ALL-UNNAMED or Enable-Native-Access manifest attribute")
        loader.cacheDirs.forEach { dir ->
            val writable = runCatching { Files.createDirectories(dir); Files.isWritable(dir) }.getOrDefault(false)
            checks += DoctorCheck("cache dir", writable, "$dir ${if (writable) "(writable)" else "(not writable)"}")
        }
        expectedLibraries.forEach { name ->
            if (!loader.isBundled(name)) {
                checks += DoctorCheck("library $name", false, "not bundled for ${loader.platform} (resource ${loader.resourcePath(name)}). ${loader.unsupportedPlatformHint()}")
                return@forEach
            }
            try {
                val lib = loader.load(name) { abiProbe?.invoke(name, it) }
                checks += DoctorCheck("library $name", true, "loaded from ${lib.path} (sha256 ${lib.sha256.take(12)}…)")
            } catch (e: Throwable) {
                checks += DoctorCheck("library $name", false, e.message ?: e.javaClass.name)
            }
        }
        return DoctorReport(checks)
    }
}

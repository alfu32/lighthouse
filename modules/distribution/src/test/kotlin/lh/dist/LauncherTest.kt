package lh.dist

import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals

class LauncherTest {
    @Test fun parsesJavaSpecificationVersions() {
        assertEquals(8, Launcher.javaFeature("1.8"))
        assertEquals(24, Launcher.javaFeature("24"))
        assertEquals(25, Launcher.javaFeature("25"))
        assertEquals(Int.MAX_VALUE, Launcher.javaFeature("not-a-version"))
    }

    private fun classMajor(resource: String): Int {
        val bytes = LauncherTest::class.java.classLoader.getResourceAsStream(resource)!!.use { it.readBytes() }
        return ByteBuffer.wrap(bytes).getShort(6).toInt()   // class file major version: Java N = N + 44
    }

    /** The launcher must load on Java 8, and the version it demands must be the bytecode level of the real entry point. */
    @Test fun launcherIsJava8BytecodeAndMinJavaMatchesTheEntryPoint() {
        assertEquals(52, classMajor("lh/dist/Launcher.class"), "Launcher must be Java 8 bytecode so every JVM can print the message")
        assertEquals(Launcher.MIN_JAVA, classMajor("lh/dist/MainKt.class") - 44, "MIN_JAVA must equal the Java level the Kotlin entry point is compiled for")
    }

    @Test fun lhHomeEnvironmentVariableBecomesTheSystemPropertyUnlessOneIsSet() {
        val saved = System.getProperty("lh.home")
        try {
            System.clearProperty("lh.home")
            Launcher.adoptLhHome(mapOf("LH_HOME" to "  "))
            assertEquals(null, System.getProperty("lh.home"))
            Launcher.adoptLhHome(mapOf("LH_HOME" to "/data/lh"))
            assertEquals("/data/lh", System.getProperty("lh.home"))
            Launcher.adoptLhHome(mapOf("LH_HOME" to "/other"))
            assertEquals("/data/lh", System.getProperty("lh.home"), "an explicit property wins")
        } finally { if (saved == null) System.clearProperty("lh.home") else System.setProperty("lh.home", saved) }
    }
}

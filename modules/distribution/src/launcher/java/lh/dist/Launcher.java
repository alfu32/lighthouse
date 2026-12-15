package lh.dist;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Main-Class of the fat JAR. Compiled for Java 8 (see build.gradle.kts) so that ANY JVM can load it and say why Lighthouse
 * will not start, instead of failing with a bare UnsupportedClassVersionError. It checks the Java version and then
 * hands over to the real entry point ({@code lh.dist.MainKt}) by reflection.
 */
public final class Launcher {
    /** Oldest Java that can run Lighthouse: the bytecode target of the Kotlin modules (JVM_24 in build-logic). LauncherTest keeps it honest. */
    static final int MIN_JAVA = 24;

    private Launcher() {}

    public static void main(String[] args) throws Throwable {
        int feature = javaFeature(System.getProperty("java.specification.version", ""));
        if (feature < MIN_JAVA) {
            System.err.println("Lighthouse needs Java " + MIN_JAVA + " or newer, but this is Java " + System.getProperty("java.version")
                    + " (" + System.getProperty("java.home") + ").");
            System.err.println("Install a current JDK (for example from https://adoptium.net) and start Lighthouse with it: java -jar <this jar> ...");
            System.exit(1);
            return;
        }
        try {
            Method main = Class.forName("lh.dist.MainKt").getMethod("main", String[].class);
            main.invoke(null, (Object) args);
        } catch (InvocationTargetException e) {
            throw e.getCause() != null ? e.getCause() : e;
        }
    }

    /** "1.8" -> 8, "24" -> 24; anything unrecognisable counts as new enough (let it try rather than refuse). */
    static int javaFeature(String specVersion) {
        try {
            return specVersion.startsWith("1.") ? Integer.parseInt(specVersion.substring(2)) : Integer.parseInt(specVersion);
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }
}

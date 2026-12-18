plugins { id("lighthouse.kotlin-library") }

// Proxy configuration that needs more than java.net: persisted settings (+ secret store), PAC evaluation (QuickJS sandbox), installation.
dependencies {
    api(projects.coreModel)
    api(projects.coreVars)
    implementation(projects.coreTls)
    api(projects.scriptQuickjs)
    api(libs.kotlinx.coroutines.core)
}
kotlin.sourceSets["test"].kotlin.srcDir("../core-model/src/testFixtures/kotlin")
tasks.withType<Test> { jvmArgs("--enable-native-access=ALL-UNNAMED") }

// The keyfile group is the schema PATH (/system/proxy/), not the schema id. The GNOME lookup is tested against GSettings' keyfile backend, which is chosen by environment variables that must exist when the
// test JVM starts. This task prepares the keyfile and runs only that test class (skipped on other systems or without libgio).
tasks.named<Test>("test") { exclude("**/GnomeSettingsPacTest*") }
val gsettingsTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Reads a PAC address through libgio from a GSettings keyfile prepared in the build directory (Linux only)."
    val unit = tasks.named<Test>("test").get()
    testClassesDirs = unit.testClassesDirs
    classpath = unit.classpath
    filter { includeTestsMatching("lh.netcfg.GnomeSettingsPacTest") }
    onlyIf { org.gradle.internal.os.OperatingSystem.current().isLinux }
    val configHome = layout.buildDirectory.dir("gsettings-config").get().asFile
    environment("GSETTINGS_BACKEND", "keyfile")
    environment("XDG_CONFIG_HOME", configHome.absolutePath)
    doFirst {
        val f = File(configHome, "glib-2.0/settings/keyfile")
        f.parentFile.mkdirs()
        f.writeText("[system/proxy]\nmode='auto'\nautoconfig-url='http://127.0.0.1:9/proxy.pac'\n")
    }
}
tasks.named("check") { dependsOn(gsettingsTest) }

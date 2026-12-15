// Convention for the module that assembles the release fat JARs (modules/distribution): the Kotlin/JUnit setup plus Shadow.
// Shadow is on build-logic's classpath (not the module's own plugins block) so it shares the Kotlin plugin's classloader.
plugins {
    id("lighthouse.kotlin-library")
    id("com.gradleup.shadow")
}

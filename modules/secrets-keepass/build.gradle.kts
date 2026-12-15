plugins { id("lighthouse.kotlin-library") }

dependencies {
    api(projects.coreModel)
    api(projects.coreVars)
    // Pure-Java Argon2, Twofish, Salsa20, ChaCha20 (MIT-style licence). No natives.
    // NOTE for fat-jar packaging: bcprov is a signed jar; exclude META-INF/*.SF, *.DSA, *.RSA when shading.
    implementation(libs.bouncycastle.bcprov)
}

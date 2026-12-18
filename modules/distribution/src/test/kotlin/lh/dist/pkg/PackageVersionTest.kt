package lh.dist.pkg

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PackageVersionTest {
    @Test fun mapsTheDocumentedExamples() {
        assertEquals("1.1.116.0", PackageVersion.msix("0.1.0-alpha.16"))
        assertEquals("1.1.116", PackageVersion.jpackage("0.1.0-alpha.16"))
        assertEquals("1.1.900.0", PackageVersion.msix("0.1.0"))
        assertEquals("1.1.1101.0", PackageVersion.msix("0.1.1-alpha.1"))
        assertEquals("3.2.9900.0", PackageVersion.msix("2.2.9"))
        assertEquals("1.0.0.0", PackageVersion.msix("0.0.0-dev"))
        assertEquals("1.0.99.0", PackageVersion.msix("0.0.0-dev.12345"), "dev builds clamp: they never go to a store")
    }

    @Test fun orderIsPreservedAcrossStagesPatchesMinorsAndMajors() {
        val inOrder = listOf(
            "0.0.0-dev.3", "0.1.0-alpha.1", "0.1.0-alpha.9", "0.1.0-alpha.16", "0.1.0-alpha.99", "0.1.0-beta.1", "0.1.0-beta.12", "0.1.0-rc.1", "0.1.0-rc.2",
            "0.1.0", "0.1.1-alpha.1", "0.1.1", "0.1.2-rc.1", "0.1.2", "0.2.0-alpha.1", "0.2.0", "0.10.0-alpha.1", "1.0.0-alpha.1", "1.0.0", "1.0.1", "2.0.0",
        )
        val numbers = inOrder.map { PackageVersion.parts(it) }
        val keys = numbers.map { Triple(it.a, it.b, it.c) }
        for (i in 1 until keys.size) {
            val (a, b) = keys[i - 1] to keys[i]
            val less = a.first < b.first || (a.first == b.first && (a.second < b.second || (a.second == b.second && a.third < b.third)))
            assertTrue(less, "${inOrder[i - 1]} -> $a must be below ${inOrder[i]} -> $b")
        }
        assertTrue(PackageVersion.msix("0.1.0").endsWith(".0"), "the Store wants the revision part to be 0")
    }

    @Test fun rejectsWhatCannotBeMapped() {
        assertFailsWith<IllegalArgumentException> { PackageVersion.msix("v0.1.0") }
        assertFailsWith<IllegalArgumentException> { PackageVersion.msix("0.1.0-banana.1") }
        assertFailsWith<IllegalArgumentException> { PackageVersion.msix("0.1.0-alpha.100") }
        assertFailsWith<IllegalArgumentException> { PackageVersion.msix("0.1.66") }
    }

    @Test fun preReleasesAreDevelopmentReleases() {
        assertTrue(PackageVersion.isPreRelease("0.1.0-alpha.16"))
        assertTrue(!PackageVersion.isPreRelease("1.0.0"))
    }
}

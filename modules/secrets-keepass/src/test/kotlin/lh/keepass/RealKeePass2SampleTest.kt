package lh.keepass

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Database created by the real KeePass 2.x application (KDBX 3.1), supplied by the project owner as a throwaway sample.
 * Master password: "1234". This is the only fixture here not produced by our own code or the reference writer.
 */
class RealKeePass2SampleTest {
    private fun copyOfSample(): Path {
        val tmp = Files.createTempFile("kp2-sample", ".kdbx")
        javaClass.getResourceAsStream("/fixtures/keepass2-sample.kdbx")!!.use { Files.copy(it, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
        return tmp
    }

    @Test fun `opens a database written by real KeePass 2 and reads the default sample content`() {
        KeePassDatabase.open(copyOfSample(), "1234".toCharArray()).use { db ->
            val root = db.root()
            assertEquals("Database", root.name)
            val titles = root.entries.map { it.field("Title") }
            assertEquals(listOf("Sample Entry", "Sample Entry #2"), titles)
            assertEquals("User Name", db.findEntry("Sample Entry")!!.field("UserName"))
            assertEquals("Michael321", db.findEntry("Sample Entry #2")!!.field("UserName"))
            assertEquals(8, db.findEntry("Sample Entry")!!.field("Password")!!.length)
            assertEquals(5, db.findEntry("Sample Entry #2")!!.field("Password")!!.length)
            val groups = root.groups.map { it.name }
            assertTrue(groups.containsAll(listOf("General", "Windows", "Network", "Internet", "eMail", "Homebanking")), "groups=$groups")
        }
    }

    @Test fun `wrong password is rejected for a real KeePass 2 database`() {
        val p = copyOfSample()
        val ex = runCatching { KeePassDatabase.open(p, "wrong".toCharArray()) }.exceptionOrNull()
        assertTrue(ex != null, "expected failure")
    }

    @Test fun `edit and save round-trips on a real KeePass 2 database without losing existing entries`() {
        val p = copyOfSample()
        KeePassDatabase.open(p, "1234".toCharArray()).use { db ->
            db.createEntry(db.root(), "Added by Lighthouse", "u", "p@ss".toCharArray())
            db.save()
        }
        KeePassDatabase.open(p, "1234".toCharArray()).use { db ->
            assertEquals(listOf("Sample Entry", "Sample Entry #2", "Added by Lighthouse"), db.root().entries.map { it.field("Title") })
            assertEquals("Michael321", db.findEntry("Sample Entry #2")!!.field("UserName"))
        }
    }
}

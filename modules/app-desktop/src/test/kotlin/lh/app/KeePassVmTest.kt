package lh.app

import kotlinx.coroutines.runBlocking
import lh.app.vm.ClipboardGuard
import lh.app.vm.KeePassSession
import lh.app.vm.KpEntryEditor
import lh.app.vm.KpFieldEdit
import lh.app.vm.KpSaveResult
import lh.app.vm.KpUnlockResult
import lh.app.vm.MemoryClipboard
import lh.app.vm.RefState
import lh.keepass.KdfSettings
import lh.keepass.KeePassDatabase
import lh.keepass.KdbxVersion
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val PW = "correct horse battery staple"

/** A tiny database: APIs/Stripe (token field, protected) and Web/Github. */
private fun makeDb(dir: Path): Path {
    val f = dir.resolve("secrets.kdbx")
    KeePassDatabase.create(f, PW.toCharArray(), name = "Test", version = KdbxVersion.V4_0, cipher = lh.keepass.KdbxCipher.AES256, kdf = KdfSettings.AesKdf(500)).use { db ->
        val apis = db.createGroup(db.root(), "APIs")
        val stripe = db.createEntry(apis, "Stripe", "billing", "sk_live_pw".toCharArray(), "https://stripe.com", "notes")
        stripe.set("api-token", "tok_abcdef", protect = true)
        val web = db.createGroup(db.root(), "Web")
        db.createEntry(web, "Github", "octo", "gh-pass".toCharArray())
        db.save()
    }
    return f
}

class KeePassSessionTest {

    @Test
    fun unlockWithWrongThenRightPasswordAndReferencesResolve() {
        val dir = tempDir(); val db = makeDb(dir)
        val s = KeePassSession(db, null, idleLockMillis = 0)
        assertTrue(s.isLocked)
        assertEquals(RefState.LOCKED, s.refState("kp:APIs/Stripe#api-token"))
        assertIs<KpUnlockResult.WrongCredentials>(s.unlock("nope".toCharArray()))
        assertTrue(s.isLocked)
        assertIs<KpUnlockResult.Ok>(s.unlock(PW.toCharArray()))
        assertFalse(s.isLocked)
        assertEquals(RefState.RESOLVED, s.refState("kp:APIs/Stripe#api-token"))
        assertEquals(RefState.RESOLVED, s.refState("kp:Web/Github"))
        assertEquals(RefState.MISSING, s.refState("kp:Web/Nope"))
        assertEquals(RefState.MISSING, s.refState("kp:APIs/Stripe#nofield"))
        s.close()
    }

    @Test
    fun lockNowAndIdleAutoLockForgetTheKeys() {
        val db = makeDb(tempDir())
        val s = KeePassSession(db, null, idleLockMillis = 0)
        s.unlock(PW.toCharArray())
        s.lock()
        assertTrue(s.isLocked)
        assertTrue(s.state.value.locked)
        assertEquals(RefState.LOCKED, s.refState("kp:Web/Github"))
        // idle: unlock again with a tiny timeout and wait for the background lock
        s.idleLockMillis = 120
        assertIs<KpUnlockResult.Ok>(s.unlock(PW.toCharArray()))
        val deadline = System.currentTimeMillis() + 5000
        while (!s.isLocked && System.currentTimeMillis() < deadline) Thread.sleep(40)
        assertTrue(s.isLocked, "idle auto-lock did not fire")
        assertTrue(s.state.value.locked)
        s.close()
    }

    @Test
    fun treeShowsGroupsAndEntriesAndProtectedValuesStayHiddenUntilRevealed() {
        val s = KeePassSession(makeDb(tempDir()), null, 0)
        s.unlock(PW.toCharArray())
        val tree = s.tree()
        assertEquals(listOf("APIs", "Web"), tree.groups.map { it.name })
        val stripe = tree.groups.first { it.name == "APIs" }.entries.single()
        assertEquals("Stripe", stripe.title)
        assertEquals("billing", stripe.userName)
        val d = assertNotNull(s.entry(stripe.uuid))
        assertNull2(d.field("api-token")!!.value)          // protected: no value in the snapshot
        assertTrue(d.field("api-token")!!.protected)
        assertEquals("billing", d.field("UserName")!!.value)
        assertEquals("tok_abcdef", s.reveal(stripe.uuid, "api-token"))
        assertEquals("{{kp:APIs/Stripe#api-token}}", d.reference("api-token"))
        assertEquals("{{kp:APIs/Stripe}}", d.reference())
        assertEquals(listOf("Github"), s.search("octo").map { it.title })
    }

    private fun assertNull2(v: Any?) = assertEquals(null, v)

    @Test
    fun createEditDeleteThenSaveAndReopen() {
        val file = makeDb(tempDir())
        val s = KeePassSession(file, null, 0)
        s.unlock(PW.toCharArray())
        val web = s.tree().groups.first { it.name == "Web" }

        // create through the editor buffer, with a custom protected field
        val ed = KpEntryEditor(s, null, web.uuid)
        ed.setValue("Title", "Jira"); ed.setValue("UserName", "me"); ed.setValue("Password", "jira-pw")
        assertTrue(ed.addField("token", protect = true)); ed.setValue("token", "jt-1")
        val id = ed.apply()
        assertTrue(s.state.value.dirty)

        // edit: protected row left blank keeps the stored value, a changed row is written
        val ed2 = KpEntryEditor(s, id)
        assertEquals(null, ed2.row("Password")!!.value)
        ed2.setValue("Password", "")
        assertFalse(ed2.dirty)
        ed2.setValue("URL", "https://jira.example")
        ed2.apply()
        assertEquals("jira-pw", s.reveal(id, "Password"))
        assertEquals("https://jira.example", s.entry(id)!!.field("URL")!!.value)

        // delete the Github entry
        val gh = web.entries.single { it.title == "Github" }
        s.deleteEntry(gh.uuid)

        assertIs<KpSaveResult.Saved>(s.save())
        assertFalse(s.state.value.dirty)
        assertTrue(Files.exists(file.resolveSibling("secrets.kdbx.bak")) || Files.list(file.parent).use { l -> l.anyMatch { it.fileName.toString().contains("bak") } })
        s.close()

        val again = KeePassSession(file, null, 0)
        again.unlock(PW.toCharArray())
        assertEquals(RefState.RESOLVED, again.refState("kp:Web/Jira#token"))
        assertEquals(RefState.MISSING, again.refState("kp:Web/Github"))
        again.close()
    }

    @Test
    fun saveRefusesWhenTheFileChangedOnDiskUntilForced() {
        val file = makeDb(tempDir())
        val s = KeePassSession(file, null, 0)
        s.unlock(PW.toCharArray())
        s.createEntry(null, "Late", "u", "p")
        // another program rewrites the file
        KeePassDatabase.open(file, PW.toCharArray()).use { other -> other.createEntry(other.root(), "Other", "x", "y".toCharArray()); other.save() }
        assertIs<KpSaveResult.ModifiedOnDisk>(s.save())
        assertTrue(s.state.value.dirty)
        assertIs<KpSaveResult.Saved>(s.save(force = true))
        s.close()
    }

    @Test
    fun addingAFieldNeedsAFreshNameAndStandardFieldsCannotBeRemoved() {
        val s = KeePassSession(makeDb(tempDir()), null, 0)
        s.unlock(PW.toCharArray())
        val id = s.tree().groups.first { it.name == "Web" }.entries.single().uuid
        val ed = KpEntryEditor(s, id)
        assertFalse(ed.addField("username"))  // case-insensitive clash with UserName
        assertTrue(ed.addField("note-2"))
        ed.removeField("Title")
        assertNotNull(ed.row("Title"))
        ed.removeField("note-2")
        assertEquals(null, ed.row("note-2"))
    }
}

class ClipboardGuardTest {
    @Test
    fun clearsTheSecretAfterTheDelayButNeverSomethingElse() {
        val cb = MemoryClipboard()
        val g = ClipboardGuard(cb, delayMs = 100)
        var cleared = 0
        g.onCleared = { cleared++ }
        g.copySecret("s3cret")
        assertEquals("s3cret", cb.get())
        Thread.sleep(500)
        assertEquals(null, cb.get())
        assertEquals(1, cleared)

        g.copySecret("another")
        cb.set("user copied this meanwhile")
        Thread.sleep(500)
        assertEquals("user copied this meanwhile", cb.get())
        g.close()
    }

    @Test
    fun aNewCopyRestartsTheTimerAndClearNowWorksOnDemand() {
        val cb = MemoryClipboard()
        val g = ClipboardGuard(cb, delayMs = 60_000)
        g.copySecret("a"); g.copySecret("b")
        assertEquals("b", cb.get())
        assertTrue(g.clearNow())
        assertEquals(null, cb.get())
        assertFalse(g.clearNow())
        g.close()
    }
}

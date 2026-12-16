package lh.app

import lh.app.vm.Collision
import lh.app.vm.EnvImports
import lh.model.Environment
import lh.model.KeyValue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EnvImportsTest {
    private fun file(dir: Path, name: String, text: String): Path = dir.resolve(name).also { Files.writeString(it, text) }

    private val postmanEnv = """{"id":"1","name":"Staging","values":[{"key":"host","value":"https://s.example","type":"default","enabled":true},{"key":"tok","value":"s3","type":"secret","enabled":true},{"key":"off","value":"x","type":"default","enabled":false}],"_postman_variable_scope":"environment"}"""
    private val postmanGlobals = """{"id":"2","name":"Workspace Globals","values":[{"key":"team","value":"pay","type":"default","enabled":true}],"_postman_variable_scope":"globals"}"""

    @Test
    fun readsPostmanEnvironmentGlobalsDotEnvAndLighthouseYaml() {
        val d = tempDir()
        val r = EnvImports.read(listOf(
            file(d, "staging.postman_environment.json", postmanEnv), file(d, "g.postman_globals.json", postmanGlobals),
            file(d, "local.env", "A=1\nB=two\n"), file(d, "dev.env.yaml", "name: Dev\nvars:\n  - key: k\n    value: v\n"), file(d, "junk.txt", "hello"),
        ))
        val byName = r.candidates.associateBy { it.env.name }
        assertEquals(setOf("Staging", "Workspace Globals", "local", "Dev"), byName.keys)
        assertEquals(1, byName.getValue("Staging").secrets)
        assertEquals(3, byName.getValue("Staging").env.vars.size)
        assertTrue(byName.getValue("Workspace Globals").globals)
        assertFalse(byName.getValue("Staging").globals)
        assertEquals(listOf("A", "B"), byName.getValue("local").env.vars.map { it.key })
        assertTrue(r.problems.single().startsWith("junk.txt"))
    }

    @Test
    fun collisionModes() {
        val ex = listOf(KeyValue("a", "old"), KeyValue("b", "keep"))
        val inc = listOf(KeyValue("a", "new"), KeyValue("c", "added"))
        assertEquals(inc, EnvImports.merge(ex, inc, Collision.REPLACE))
        assertEquals(listOf("b" to "keep", "a" to "new", "c" to "added"), EnvImports.merge(ex, inc, Collision.MERGE_FILE_WINS).map { it.key to it.value })
        assertEquals(listOf("a" to "old", "b" to "keep", "c" to "added"), EnvImports.merge(ex, inc, Collision.MERGE_EXISTING_WINS).map { it.key to it.value })
        assertEquals("Dev (3)", EnvImports.uniqueName("Dev", listOf("Dev", "dev (2)")))
        assertEquals("Fresh", EnvImports.uniqueName("Fresh", listOf("Dev")))
    }

    @Test
    fun importingIntoACollectionHandlesCollisionsAndGlobalsGoToTheGlobalsFile() {
        val c = newController(tempDir())
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Demo")
        c.workspace.envRepo.save(root, Environment("Staging", listOf(KeyValue("host", "old"), KeyValue("only", "mine"))))
        c.workspace.refreshEnvironments(root)
        val d = tempDir()
        val cand = EnvImports.read(listOf(file(d, "s.json", postmanEnv.replace("\"secret\"", "\"default\"")))).candidates.single()
        assertEquals("Staging (2)", EnvImports.importEnvironment(c, root, cand, Collision.KEEP_BOTH))
        assertEquals("Staging", EnvImports.importEnvironment(c, root, cand, Collision.MERGE_EXISTING_WINS))
        val merged = c.workspace.loadEnvironment(root, "Staging")!!.vars.associate { it.key to it.value }
        assertEquals("old", merged["host"]); assertEquals("mine", merged["only"]); assertEquals("s3", merged["tok"])
        assertEquals("Staging", EnvImports.importEnvironment(c, root, cand, Collision.REPLACE))
        assertFalse("only" in c.workspace.loadEnvironment(root, "Staging")!!.vars.map { it.key })
        assertTrue(c.workspace.collection(root)!!.environments.containsAll(listOf("Staging", "Staging (2)")))

        val g = EnvImports.read(listOf(file(d, "g.json", postmanGlobals))).candidates.single()
        c.globals.replaceAll(listOf(KeyValue("team", "ops"), KeyValue("x", "1")))
        assertNull(EnvImports.importGlobals(c, g, Collision.MERGE_EXISTING_WINS))
        assertEquals(mapOf("team" to "ops", "x" to "1"), c.sessionVars.globals())
        assertNull(EnvImports.importGlobals(c, g, Collision.MERGE_FILE_WINS))
        assertEquals("pay", c.sessionVars.globals()["team"])
        assertTrue(Files.readString(c.settingsStore.file.resolveSibling("globals.yaml")).contains("team"))
    }

    @Test
    fun exportLeavesSecretsOutUnlessAskedAndRoundTrips() {
        val env = Environment("E", listOf(KeyValue("a", "1"), KeyValue("s", "topsecret", secret = true)))
        val d = tempDir()
        val json = d.resolve("e.json"); val yaml = d.resolve("e.yaml"); val g = d.resolve("g.json")
        EnvImports.export(env, json, postman = true, globals = false, includeSecrets = false)
        assertFalse("topsecret" in Files.readString(json))
        EnvImports.export(env, yaml, postman = false, globals = false, includeSecrets = false)
        assertFalse("topsecret" in Files.readString(yaml))
        EnvImports.export(env, g, postman = true, globals = true, includeSecrets = true)
        assertTrue("\"globals\"" in Files.readString(g) && "topsecret" in Files.readString(g))
        val back = EnvImports.read(listOf(json, yaml, g)).candidates
        assertEquals(listOf(true, false, false).size, back.size)
        assertTrue(back.last().globals)
        assertEquals("", back[0].env.vars.first { it.key == "s" }.value)
    }
}

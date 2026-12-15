package lh.storage

import lh.model.Environment
import lh.model.KeyValue
import lh.vars.*
import java.nio.file.Files
import kotlin.test.*

class EnvironmentRepositoryTest {
    private fun cipher(pass: String = "pw") = SecretCipher(PassphraseKeyProvider(pass.toCharArray()), iterations = 1_000)
    private val env = Environment("Dev Local", listOf(
        KeyValue("baseUrl", "http://localhost"),
        KeyValue("apiKey", "sup3r-s3cret-value", secret = true),
        KeyValue("disabled", "x", enabled = false),
    ))

    @Test fun secretsNeverTouchTheTrackedFile() {
        val root = tempDir(); val repo = EnvironmentRepository(cipher = cipher())
        repo.save(root, env)
        val yaml = Files.readString(repo.envFile(root, env.name))
        assertFalse(yaml.contains("sup3r-s3cret-value"), yaml)
        assertTrue(yaml.contains("apiKey") && yaml.contains("secret: true"), "placeholder entry keeps the name: $yaml")
        val secretsText = Files.readString(repo.secretsFile(root, env.name))
        assertFalse(secretsText.contains("sup3r-s3cret-value"))
        assertEquals("dev-local.env.yaml", repo.envFile(root, env.name).fileName.toString())
        assertEquals("dev-local.secrets", repo.secretsFile(root, env.name).fileName.toString())
    }

    @Test fun loadMergesDecryptedSecrets() {
        val root = tempDir(); val repo = EnvironmentRepository(cipher = cipher())
        repo.save(root, env)
        val loaded = repo.load(root, env.name)
        assertEquals(env, loaded.environment)
        assertFalse(loaded.secretsLocked)
        assertEquals(listOf("Dev Local"), repo.list(root))
    }

    @Test fun lockedWithoutKeyOrWithWrongKey() {
        val root = tempDir(); EnvironmentRepository(cipher = cipher()).save(root, env)
        for (repo in listOf(EnvironmentRepository(), EnvironmentRepository(cipher = cipher("wrong")),
            EnvironmentRepository(cipher = SecretCipher(EnvKeyProvider(emptyMap()), 1_000)))) {
            val l = repo.load(root, env.name)
            assertTrue(l.secretsLocked)
            assertEquals("", l.environment.vars.first { it.key == "apiKey" }.value)
            assertEquals("http://localhost", l.environment.vars.first { it.key == "baseUrl" }.value, "non-secrets still load")
        }
    }

    @Test fun savingSecretsWithoutAKeyFailsAndWritesNothing() {
        val root = tempDir()
        assertFailsWith<SecretsException> { EnvironmentRepository().save(root, env) }
        assertFalse(Files.exists(root.resolve("environments")) && root.resolve("environments").listNames().isNotEmpty())
    }

    @Test fun envWithoutSecretValuesNeedsNoKeyAndRemovesStaleSecretsFile() {
        val root = tempDir(); val repo = EnvironmentRepository(cipher = cipher())
        repo.save(root, env)
        assertTrue(Files.exists(repo.secretsFile(root, env.name)))
        val plain = Environment(env.name, listOf(KeyValue("a", "1"), KeyValue("tok", "", secret = true)))
        EnvironmentRepository().save(root, plain)
        assertFalse(Files.exists(repo.secretsFile(root, env.name)))
        assertEquals(plain, EnvironmentRepository().load(root, env.name).environment)
    }

    @Test fun plaintextSecretsInTrackedFileAreFlagged() {
        val root = tempDir(); val repo = EnvironmentRepository(cipher = cipher())
        Files.createDirectories(root.resolve("environments"))
        Files.writeString(repo.envFile(root, "prod"), lh.model.LhYaml.encodeEnvironment(Environment("prod", listOf(KeyValue("tok", "oops", secret = true)))))
        val l = repo.load(root, "prod")
        assertEquals(listOf("tok"), l.plaintextSecrets)
        assertEquals("oops", l.environment.vars[0].value)
    }

    @Test fun listDeleteAndVariableContext() {
        val root = tempDir(); val repo = EnvironmentRepository(cipher = cipher())
        repo.save(root, Environment("b")); repo.save(root, Environment("A", listOf(KeyValue("x", "1"))))
        assertEquals(listOf("A", "b"), repo.list(root))
        repo.delete(root, "b"); assertEquals(listOf("A"), repo.list(root))
        val ctx = VariableContext().loadEnvironment(repo.load(root, "A").environment)
        assertEquals("1", ctx.interpolate("{{x}}").text)
        assertEquals(emptyList(), EnvironmentRepository().list(tempDir()))
    }

    @Test fun secretsFlowIntoRedactor() {
        val root = tempDir(); val repo = EnvironmentRepository(cipher = cipher()); repo.save(root, env)
        val ctx = VariableContext().loadEnvironment(repo.load(root, env.name).environment)
        val out = Redactor.from(ctx).redact("GET ?k=sup3r-s3cret-value")
        assertEquals("GET ?k=****", out)
    }
}

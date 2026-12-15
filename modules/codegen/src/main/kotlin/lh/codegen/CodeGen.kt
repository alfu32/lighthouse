package lh.codegen

import java.nio.file.Path

/**
 * Entry point for `lh gen client|server` (FR-GEN-O1..O8) and the GUI wizard.
 *
 * ```
 * val def = DefinitionExtractor.fromRequests("orders", requests).definition
 * CodeGen(generatorsDir).client(def, "python").writeTo(outDir)
 * ```
 */
class CodeGen(userGeneratorsDir: Path? = null) {
    private val generator = Generator(userGeneratorsDir)

    fun targets(kind: String? = null): List<String> = generator.targets(kind)

    fun client(def: OAuthDefinition, target: String, options: Map<String, String> = emptyMap()): FileTree = run("client", def, target, options)

    fun server(def: OAuthDefinition, target: String, options: Map<String, String> = emptyMap()): FileTree = run("server", def, target, options)

    /** Registration stubs for an identity provider (`keycloak`, `registration`). */
    fun idp(def: OAuthDefinition, target: String, options: Map<String, String> = emptyMap()): FileTree = run("idp", def, target, options)

    fun run(kind: String, def: OAuthDefinition, target: String, options: Map<String, String> = emptyMap()): FileTree {
        // target defaults (`options:` in target.yaml, for example the package) first, explicit options win
        val effective = generator.options(kind, target, options)
        val tree = generator.generate(kind, target, GenContext.build(def, effective), effective)
        tree.add(GenFile(OAuthDefinition.FILE_NAME, def.toYaml()))
        return tree
    }
}

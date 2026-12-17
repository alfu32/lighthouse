pluginManagement {
    includeBuild("build-logic")
    repositories { gradlePluginPortal(); mavenCentral() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { mavenCentral() }
}
rootProject.name = "lighthouse"
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

val modules = listOf(
    "core-model", "core-net", "core-tls", "core-vars", "storage", "native-bridge", "script-quickjs",
    "http-engine", "runner", "importers", "mock-engine", "cli",
    "core-auth", "reporters", "lh-editor", "app-desktop", "secrets-keepass",
    "proto-graphql", "proto-grpc", "proto-ws", "proto-sse", "proto-net", "net-session", "proto-socketio", "proto-soap", "proto-mqtt", "proto-mcp", "proto-ai", "proto-sql", "mock-idp", "codegen", "git", "e2e", "distribution",
)
modules.forEach { include(it); project(":$it").projectDir = file("modules/$it") }

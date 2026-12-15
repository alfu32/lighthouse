// Root: lifecycle tasks only. Logic lives in build-logic convention plugins.
tasks.register("check-all") { dependsOn(subprojects.map { "${it.path}:check" }) }

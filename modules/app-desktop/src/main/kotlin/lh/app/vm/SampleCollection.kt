package lh.app.vm

import lh.model.AuthSpec
import lh.model.Body
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.model.Scripts
import java.nio.file.Path

/** First-run sample (FR-UI-08): a few requests against a public echo service, with a `public` and a `local` environment. */
object SampleCollection {
    fun create(controller: AppController, dir: Path): OpenCollection {
        val ws = controller.workspace
        val oc = ws.createCollection(dir, "Getting started")
        val root = oc.root
        ws.repo.saveConfig(root, oc.loaded.config.copy(
            description = "Sample requests. Pick an environment, select a request and press Ctrl+Enter.",
            baseUrl = "{{baseUrl}}",
            headers = listOf(KeyValue("Accept", "application/json")),
        ))
        fun add(folder: String, name: String, spec: HttpSpec, auth: AuthSpec = AuthSpec.Inherit, scripts: Scripts = Scripts()) =
            ws.repo.createRequest(root, folder, Request(name = name, auth = auth, http = spec, scripts = scripts))
        add("", "Ping", HttpSpec("GET", "/get", query = listOf(KeyValue("hello", "{{greeting}}"))))
        val users = ws.createFolder(root, "", "Echo")
        add(users, "Post JSON", HttpSpec("POST", "/post", body = Body.Text("application/json", "{\n  \"name\": \"Lighthouse\",\n  \"greeting\": \"{{greeting}}\"\n}")))
        add(users, "Basic auth", HttpSpec("GET", "/basic-auth/user/pass"), auth = AuthSpec.Basic("user", "pass"))
        add(users, "Path variable", HttpSpec("GET", "/anything/:thing", pathParams = listOf(KeyValue("thing", "lamp"))))
        ws.envRepo.save(root, Environment("public", listOf(KeyValue("baseUrl", "https://httpbin.org"), KeyValue("greeting", "hello"))))
        ws.envRepo.save(root, Environment("local", listOf(KeyValue("baseUrl", "http://127.0.0.1:8080"), KeyValue("greeting", "hi from local"))))
        ws.refreshEnvironments(root)
        ws.reload(root)
        ws.setActiveEnvironment(root, "public")
        return ws.collection(root)!!
    }
}

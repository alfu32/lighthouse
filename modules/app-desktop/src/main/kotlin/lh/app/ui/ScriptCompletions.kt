package lh.app.ui

import lh.editor.Completion
import lh.editor.CompletionFilter
import lh.editor.CompletionKind
import lh.editor.CompletionMerge
import lh.editor.CompletionRequest

/** What the script editors offer outside `{{` and `require('`: the script API (`lh.`, `pm.`, `bru.`) and JavaScript words, merged into one list. */
object ScriptCompletions {
    private fun f(label: String, detail: String, kind: CompletionKind = CompletionKind.Function) = Completion(label, kind = kind, detail = detail)
    private fun k(label: String, detail: String = "keyword") = Completion(label, kind = CompletionKind.Keyword, detail = detail)

    val api: List<Completion> = listOf(
        f("lh.variables.get", "get a variable"), f("lh.variables.set", "set a variable"),
        f("lh.environment.get", "get an environment variable"), f("lh.environment.set", "set an environment variable"),
        f("lh.collectionVariables.get", "collection variable"), f("lh.globals.get", "global variable"),
        f("lh.request.url", "request URL", CompletionKind.Property), f("lh.request.headers", "request headers", CompletionKind.Property),
        f("lh.response.code", "status code", CompletionKind.Property), f("lh.response.json()", "parsed JSON body"), f("lh.response.text()", "body as text"),
        f("lh.test", "define a test: lh.test(name, fn)"), f("lh.expect", "assertion: lh.expect(value).to.equal(x)"),
        f("lh.sendRequest", "send another request"), f("lh.setNextRequest", "runner flow control"),
        f("pm.environment.get", "Postman-compatible"), f("pm.environment.set", "Postman-compatible"),
        f("pm.variables.get", "Postman-compatible"), f("pm.response.json()", "Postman-compatible"),
        f("pm.test", "Postman-compatible"), f("pm.expect", "Postman-compatible"),
        f("bru.getEnvVar", "Bruno-compatible"), f("bru.setVar", "Bruno-compatible"), f("res.getBody()", "Bruno-compatible"),
        f("console.log", "write to the console"),
    )

    val keywords: List<Completion> = listOf(
        k("const"), k("let"), k("var"), k("function"), k("async"), k("await"), k("return"), k("if"), k("else"), k("for"), k("while"),
        k("try"), k("catch"), k("throw"), k("new"), k("typeof"),
        f("JSON.parse()", "parse JSON text"), f("JSON.stringify()", "serialise to JSON text"), f("require('')", "load a library or bundled module"),
    )

    /** The merged list for [prefix]: API entries first among equals, then the JavaScript words. */
    fun complete(req: CompletionRequest): List<Completion> =
        CompletionMerge.merge(req.prefix, CompletionFilter.filter(api, req.prefix), CompletionFilter.filter(keywords, req.prefix))

    /** Typing `lh.`, `pm.`, `bru.`, `res.` or `console.` opens the list on its own. */
    private val MEMBER = Regex("""(?:^|[^\w$.])(lh|pm|bru|res|console)\.[\w.]*$""")
    fun autoTrigger(beforeCaret: String): Boolean = MEMBER.containsMatchIn(beforeCaret)
}

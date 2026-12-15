package lh.codegen

/**
 * Mustache context of the collection's requests (see [ApiModel]) for the typed clients, the test suites and the OpenAPI
 * output. Language neutral: templates build the concrete syntax from `pathSegments`, `args`, `queryParams`, ...
 */
internal object ApiContext {
    private val pathParam = Regex("""\{([^}/]+)}""")

    private fun param(p: ApiParam) = linkedMapOf<String, Any?>(
        "wire" to p.wire, "ident" to p.ident, "snake" to GenContext.snake(p.ident).let { ApiModel.safe(it) }, "pascal" to GenContext.pascal(p.ident),
        "hasDefault" to (p.default != null), "default" to p.default,
    )

    fun build(api: ApiModel): Map<String, Any?> {
        val ctx = LinkedHashMap<String, Any?>()
        val groups = LinkedHashMap<String, MutableList<ApiRequest>>()
        for (r in api.requests) groups.getOrPut(r.folder) { ArrayList() }.add(r)
        val flat = ArrayList<Map<String, Any?>>()
        val usedGroups = HashSet<String>()
        val folders = groups.entries.sortedBy { it.key }.map { (folder, reqs) ->
            var gIdent = if (folder.isEmpty()) "root" else ApiModel.ident(folder.replace('/', ' '))
            while (!usedGroups.add(gIdent)) gIdent += "_"
            val used = HashSet<String>()
            val list = reqs.map { r ->
                var fn = ApiModel.ident(r.name)
                val base = fn
                var n = 2
                while (!used.add(fn)) fn = base + n++
                val m = request(r, fn, gIdent)
                flat += m
                m
            }
            linkedMapOf<String, Any?>(
                "path" to folder, "ident" to gIdent, "snake" to ApiModel.safe(GenContext.snake(gIdent)), "pascal" to GenContext.pascal(gIdent),
                "className" to GenContext.pascal(gIdent) + "Api", "requests" to list, "isRoot" to folder.isEmpty(),
            )
        }
        ctx["baseUrl"] = api.baseUrl
        ctx["folders"] = folders
        ctx["apiRequests"] = flat
        ctx["hasApiRequests"] = flat.isNotEmpty()
        // the sample used by tests and READMEs: the request with the most parameters (the first one on a tie)
        ctx["sample"] = flat.maxByOrNull { (it["args"] as List<*>).size }
        ctx["hasSample"] = flat.isNotEmpty()
        return ctx
    }

    private fun request(r: ApiRequest, fn: String, group: String): Map<String, Any?> {
        val segs = ArrayList<Map<String, Any?>>()
        var last = 0
        val byWire = r.pathParams.associateBy { it.wire }
        for (m in pathParam.findAll(r.path)) {
            if (m.range.first > last) segs += mapOf("literal" to r.path.substring(last, m.range.first), "isParam" to false)
            val p = byWire[m.groupValues[1]]
            segs += mapOf("isParam" to true, "ident" to (p?.ident ?: m.groupValues[1]), "snake" to (p?.let { param(it)["snake"] } ?: m.groupValues[1]), "wire" to m.groupValues[1])
            last = m.range.last + 1
        }
        if (last < r.path.length) segs += mapOf("literal" to r.path.substring(last), "isParam" to false)
        val hasBody = r.bodyKind != "none"
        val sendsBody = hasBody && r.bodyKind in setOf("json", "text")
        val bodyIdent = if (r.pathParams.any { it.ident == "body" } || r.query.any { it.ident == "body" } || r.headers.any { it.ident == "body" }) "payload" else "body"
        // signature order: required path parameters, the body, then optional query and header parameters
        val args = ArrayList<Map<String, Any?>>()
        r.pathParams.forEach { p -> args += param(p) + mapOf("kind" to "path", "required" to true) }
        if (sendsBody) args += mapOf("ident" to bodyIdent, "snake" to bodyIdent, "pascal" to GenContext.pascal(bodyIdent), "kind" to "body", "required" to true, "wire" to "")
        r.query.forEach { p -> args += param(p) + mapOf("kind" to "query", "required" to false) }
        r.headers.forEach { p -> args += param(p) + mapOf("kind" to "header", "required" to false) }
        val json = if (r.bodyKind == "json") r.body?.let { ApiModel.compactJson(it) } else null
        val assertions = AssertionCodegen.Dialect.values().associate { d ->
            d.id to AssertionCodegen.lines(d, r.assertions).map { mapOf("line" to it, "isComment" to AssertionCodegen.isTodo(it)) }
        }
        return linkedMapOf(
            "name" to r.name, "folder" to r.folder, "group" to group, "groupPascal" to GenContext.pascal(group), "method" to r.method, "methodLower" to r.method.lowercase(),
            "methodPascal" to r.method.lowercase().replaceFirstChar(Char::uppercase), "path" to r.path,
            "fn" to fn, "fnSnake" to ApiModel.safe(GenContext.snake(fn)), "fnPascal" to fn.replaceFirstChar(Char::uppercase),
            "pathSegments" to segs, "pathParams" to r.pathParams.map(::param), "hasPathParams" to r.pathParams.isNotEmpty(),
            "queryParams" to r.query.map(::param), "hasQuery" to r.query.isNotEmpty(),
            "headerParams" to r.headers.map(::param), "hasHeaders" to r.headers.isNotEmpty(),
            "args" to args.map { it + mapOf("isBody" to (it["kind"] == "body")) }, "hasArgs" to args.isNotEmpty(), "requiredArgs" to args.filter { it["required"] == true }.map { it + mapOf("isBody" to (it["kind"] == "body")) }, "optionalArgs" to args.filter { it["required"] == false },
            "hasBody" to sendsBody, "bodyIdent" to bodyIdent, "bodyKind" to r.bodyKind, "bodyJson" to (r.bodyKind == "json"), "bodyText" to (r.bodyKind == "text"),
            "bodyUnsupported" to (hasBody && !sendsBody), "contentType" to r.contentType, "hasContentType" to (r.contentType != null && sendsBody),
            "bodyExample" to r.body, "hasBodyExample" to (r.body != null && sendsBody), "bodyExampleJson" to json, "hasBodyExampleJson" to (json != null),
            "useToken" to r.useToken, "isGet" to (r.method == "GET"), "docs" to r.docs, "hasDocs" to !r.docs.isNullOrBlank(),
            "assertions" to assertions,
            "assertionCount" to r.assertions.size,
        )
    }
}

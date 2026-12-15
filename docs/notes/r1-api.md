# R1 API notes (for the UI stream)

## Text codecs (`modules/core-vars`, package `lh.vars.text`) - stable surface
- `VarsText.parseProperties/formatProperties`, `VarsText.parseYaml/formatYaml`, `HeadersText.parse/format`.
- `ParseResult<T>(value, issues)` (`ok` = no issues), `TextIssue(line, column, message)`; lines are 1-based. Parsers never throw; `value` is best effort.
- Variables, `.properties`: `name=value`, `# comment`, `@secret name=value`, `#! name=value` (disabled), `#! @secret name=value`.
  Escapes in values: `\\ \n \r \t \uXXXX`; other backslashes stay literal.
- Variables, YAML: nested maps flatten to absolute dotted names; tags `!secret`, `!disabled`, `!disabled-secret` (a tag on a map applies to its
  children); `{{expr}}` values need no quotes; block scalars (`|`, `>`) work. A name that is both a value and a scope (`a`, `a.b`) is written as a flat quoted key.
- Headers: `Name: value`; `# Name: value` or `// Name: value` = disabled row; any other `#` line = comment (dropped on format); indented line = continuation.
  The secret flag is NOT representable: when applying parsed headers back to a table, keep the `secret` flag of a row with the same key.

## Variable context and evaluation (FR-ENV-13)
- `VariableStack.build(...)` (core-vars): the ONE builder. `EffectiveRequest.variableContext(...)` and `Runner` use it.
- `VariableContext.freeze(): ResolvedVariables` - eager, memoized evaluation. `ResolvedVariables`: `variables`, `get(name)`, `broken`, `lookup(name)`,
  `interpolate(text)`, `snapshot()`, `secretValues()`. `ResolvedVariable(name, raw, value, scope, secret, unresolved, cyclic, secretsUsed, deferred)` + `.ok`.
- `AppController` (vm):
  - `variableContext(tab, withSecrets=false)` / `frozenVariables(tab)` - for a request tab (environment, globals, runtime, script overlays, `.env`/process.env).
  - `scopeVariableContext(root, folderPath?)` / `frozenScopeVariables(root, folderPath?)` - for the collection (`null`) or a folder (saved state).
    `ScopeVariables(controller, model)` (your class) does the same plus the DRAFT; both use `VariableStack`.
  - `activeEnvironmentName(root)`.
- `ui/VariableSupport` - `{{var}}` highlight + hover for any editor: `VariableSupport({ frozen }, { session })` or `VariableSupport.forScope(controller, root, folderPath)`;
  `.hook`, `.hover`, `.invalidate()`. The hover also flags a variable whose own definition is broken (definition-site diagnostic).

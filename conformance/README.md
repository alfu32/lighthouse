# Import conformance corpus

Hand-written, representative fixtures (no third-party content) for the importers in `modules/importers`.

Layout: `conformance/<category>/<case>/input*` (file, or the directory `input/` for Bruno) + `expected.json`
(the serialized `ImportResult`: imported model **and** diagnostics).

| Category | Importer | Cases |
|---|---|---|
| `postman` | Postman Collection v2.0/v2.1 | rest-api-v21, legacy-v20, edge-cases |
| `postman-env` | Postman environment / globals | environment, globals |
| `bruno` | Bruno `.bru` directory | petstore (incl. a deliberately broken file) |
| `insomnia` | Insomnia v4 JSON / v5 YAML | v4-export, v5-yaml |
| `har` | HAR 1.2 captures | chrome-capture, firefox-capture, minimal-malformed |
| `curl` | cURL commands | simple-get, json-post, multipart-form, chrome-copy, multi-with-vars, urlencode-get, options |

`ConformanceTest` auto-detects the importer, checks it is the expected one, and compares with `expected.json`.
Regenerate after an intentional change, then **review the diff**: `UPDATE_GOLDEN=1 ./gradlew :importers:test`.
`RoundTripTest` additionally checks export → import identity (Postman, cURL, Bruno).

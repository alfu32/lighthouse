# lh-editor

Swing code editor for Lighthouse, extracted and generalized from the owner's Threadwork project
(`~/Development/orchestra`, class `com.threadwork.app.editor.GridCodeEditorAdapter`). ADR-004 / task T0.4.

## License

**MIT.** The owner (author of the Threadwork editor) relicenses this extracted module under the MIT
license. Add the standard MIT `LICENSE` file at module/repo level when this module is split out;
until then every source file in this module is offered under MIT. The Threadwork repository itself
had no LICENSE file when this was extracted.

## Dependencies

Kotlin stdlib, Swing/AWT (JDK) and FlatLaf (used only by `EditorDemo`). No Threadwork, tree-sitter
or completion-core dependency.

## What is here

| Piece | File | Notes |
|---|---|---|
| Component | `CodeEditor.kt` | Custom-painted grid editor: multi-cursor, folding, completion popup, hover, diagnostics, pinned header, undo/redo, find/replace, bracket matching, scrollbar. Ported from `GridCodeEditorAdapter`; large-document paths rewritten (see below). |
| Contract | `CodeEditorAdapter.kt` | Toolkit-neutral interface + `CompletionFilter` (pure). |
| Generic types | `EditorTypes.kt` | `EditorContext`, `Diagnostic`, `Completion`, `CompletionRequest`, `DeclarationSymbol`, `HoverRequest/Info`, `VariableHook`, `EditorSettings`. Replace `NodeId`, `NodeTextSection`, `TechnologyMetadata`, etc. |
| Folding | `Folding.kt` | Pure `FoldingEngine`: brackets (string/comment aware), indentation (YAML, Python), XML/HTML tags + multi-line comments. Linear time. |
| Languages | `LanguageProfile.kt` | `LanguageProfiles` registry. Profiles: **json, xml, html, yaml, javascript, typescript, graphql, protobuf, python, plain** plus ported c, cpp, csharp, go, java, kotlin, rust, css, sql, shellscript, markdown. Hosts add more with `LanguageProfiles.register`. |
| Highlighter | `SyntaxHighlighter.kt` | Pure per-line tokenizer (`RegexSyntaxHighlighter.highlightLine`). One-pass comment/string scan (so `"http://x"` is not a comment), profile rules, numbers, semantic identifier colors. |
| Palettes/fonts | `EditorPalette.kt`, `EditorFonts.kt` | Dark/light palettes; `EditorFonts.provider` replaces `ThreadworkFonts`. |
| Demo | `EditorDemo.kt` | `lh.editor.EditorDemoKt` window for manual checks; needs a display, not run in CI. |

### `{{variable}}` hook (FR-ENV-05)

`editor.setVariableHook(VariableHook(resolver = { name -> VariableState.Resolved/Unresolved/Unknown }))`.
References are highlighted by state (unresolved uses `variableUnresolved`), reserved first so they
split surrounding string tokens, and hovering one calls `onHoverInfoRequested` with
`HoverRequest.isVariable = true` and `symbol = name`. `null` disables the feature.

### Differences from the Threadwork original

- `setTechnology`/`setCompletionContext` -> `setContext(EditorContext)`; completion and hover are no longer gated on a node id.
- Folding is now language-profile driven and extracted from the component (original: braces + Python only).
- Pebble template highlighting (`{% %}`, `{# #}`) dropped; `{{ }}` handled by `VariableHook`.
- Added JSON key/value roles, YAML keys, XML tag/attribute roles, GraphQL, protobuf; indentation setting no longer uses `java.util.prefs`.
- Strings are split around variable tokens instead of being dropped.

## Large documents (Stream L)

A 20 MB / 370k-line JSON now opens, scrolls, folds, searches and edits within a frame. What changed
(all `CodeEditor` public API from Stream E is unchanged; everything below is additive):

| Problem (Stream E README) | Fix |
|---|---|
| `visualRows` rebuilt for **every** line on every paint | `RowIndex`: one `IntArray` of "first visual row per line" + binary search; rows are computed on demand. Cached until text/folds/wrap width change, and **kept across same-shape edits** (typing inside a line no longer rebuilds it). |
| `getText()` joined the whole buffer on each change | `TextBuffer.text()` is lazy and cached per `version`. `onTextChanged` fires synchronously up to `limits.syncNotifyMaxChars` (200k chars) and is debounced above it; `onChanged(version)` is always immediate; `flushChanges()` forces delivery. `setText` equality check streams (`contentEquals`). |
| Undo copied the full line list per edit | `UndoLog`: line-splice edit log (stores only touched lines), typing/deleting coalescing (merged splice keeps first old + last new, flat memory), bounded by 500 steps / 64M chars. |
| Fold ranges recomputed synchronously after every edit (188 ms) | Folds above `syncFoldMaxChars` (1M chars) are computed on a background thread; edits remap collapsed folds and fold ranges by line delta and schedule a debounced recompute; `foldAll()`/`setFolded` are linear. |
| Whole-line tokenization on every paint | Per-viewport tokenization + bounded LRU token cache; lines longer than `maxHighlightLineLength` (20k) tokenize only the visible row segment; plain mode above `highlightMaxChars`. |
| No find/replace, bracket matching, pretty-print, scrollbar | `TextSearch`/`FindBar`/`EditorPane`, `BracketMatcher`, `Formatters`, painted draggable scrollbar, `openReadOnly`/`openReadOnlyFile`. |

New files: `TextBuffer.kt` (line-indexed buffer, offset cache invalidated only from the edit line down),
`UndoLog.kt`, `RowIndex.kt`, `EditorLimits.kt`, `TextSearch.kt`, `BracketMatcher.kt`, `Formatters.kt`,
`FindBar.kt` (`FindBar` + `EditorPane`), `LargeDocumentCheck.kt` (manual check).

### New API (on `CodeEditor`)

`limits: EditorLimits`, `version`, `onChanged`, `flushChanges()`, `lineCount`, `visualRowCount`,
`firstVisibleLine/Row`, `scrollToLine/VisualRow`, `goToLine`, `setCaret`, `selectRange`, `insertText`,
`setFindQuery/findNext/findPrevious/replaceCurrent/replaceAll/countMatches/findQueryError/selectedText`,
`onFindRequested` (Ctrl+F/Ctrl+H; F3/Shift+F3 built in), `setFolded/foldAll/unfoldAll/foldCount`,
`prettyPrint()` (JSON/XML/HTML, one undo step), `openReadOnly(text, lang)`, `openReadOnlyFile(path, lang)`
(`isLargeTextMode`: no undo, completion or symbol analysis). Pure helpers: `Formatters.prettyJson/minifyJson/prettyXml`,
`TextSearch`, `BracketMatcher`.

Find is **per line** (a regex never spans a line break); plain case-sensitive search uses `indexOf`.
Bracket matching counts one bracket type, ignores strings/comments and scans at most 50k chars.

## Tests

`./gradlew :lh-editor:test` - 80 tests, 1 skipped (the opt-in benchmark below), run headless
(`java.awt.headless=true`): the original 24 plus `TextBufferTest` (incl. randomized edits vs a string
model), `UndoLogTest`, `RowIndexTest` (randomized, vs the old eager row list), `TextSearchTest`,
`BracketMatcherTest`, `FormattersTest`, and `CodeEditorComponentTest` (18: caching, coalesced undo,
multi-cursor, debounce, folds incl. 20k bulk folds, fold remapping on edits, find/replace/regex,
pretty-print undo, read-only mode, 100k-char wrapped line, background folds on a 2.5 MB doc, typing in a
large doc). Painting is exercised by painting into a `BufferedImage`; mouse/keyboard focus handling is not
covered automatically.

## Benchmarks

### Headless logic (`LH_BENCH=1 LH_BENCH_MB=20 ./gradlew :lh-editor:test --tests '*Benchmark*' -i`)

197,273 lines / 20 MB, 16-core Linux box, JDK 25: split 33 ms, folds 188 ms, tokenize all 1.8 s,
tokenize one 60-line viewport 0.63 ms.

### Real frame under xvfb (`xvfb-run -a ./gradlew :lh-editor:largeDocCheck -PlargeDocMb=20 [-PlargeDocOut=dir]`)

Frame 1400x900 (clipped by the 1280 px xvfb screen), FlatLaf dark, JDK 25, 16 cores, 3 GB heap, software
rendering. Times include the paint (`paintImmediately`) unless noted. Three documents:
**pretty** = 20 MB, 370,332 lines, 92,583 fold ranges; **dense** = 20 MB, 197,273 lines (one object per
line, 2 folds); **minified** = the pretty document with whitespace removed: one 16 MB line, 103,824 wrapped rows.

| Operation | pretty | dense | minified |
|---|---|---|---|
| open (`setText`) | 75 ms | 29 ms | 4.5 ms |
| first paint | 14 ms | 2.6 ms | 3.6 ms |
| folds available (background) | 129 ms | 105 ms | none (no folds) |
| scroll jump + paint, avg / p95 | 1.3 / 3.1 ms | 1.9 / 2.7 ms | 2.8 / 3.9 ms |
| scroll +3 rows + paint, avg / p95 | 1.2 / 1.7 ms | 1.9 / 2.9 ms | 2.9 / 4.0 ms |
| real Robot wheel input, 200 notches | 446 ms, scrolled to row 1800, text rendered | 672 ms | 514 ms |
| fold one region + paint | 2.7 ms | 1.6 ms | n/a |
| fold 20k regions (bulk) / fold all 92k | 22 ms / 40 ms | n/a | n/a |
| find: count / next from top | 24 / 19 ms | 8.7 / 1.7 ms | 3.1 / 0.3 ms |
| find: regex count (`"id": (\d+)5,`) | 176 ms | 148 ms | 102 ms |
| type 1 char + paint, avg / p95 | 1.6 / 2.3 ms | 1.9 / 2.4 ms | 11.3 / 13.6 ms |
| type Enter + paint, avg / p95 | 11.8 / 29.8 ms | 6.4 / 7.3 ms | 10.9 / 12.7 ms |
| undo + paint, avg | 9.0 ms | 5.9 ms | 2.7 ms |
| `getText()` after an edit (once) / cached | 29 / 0.01 ms | 16 / 0 ms | 5.0 / 0 ms |
| replace all (one pattern) | 27 ms | 26 ms | 13 ms |
| heap after run | 129 MB | 92 MB | 127 MB |

Pure helpers on the whole document: `minifyJson` 63-94 ms, `prettyJson` 127-195 ms.
Screenshots of the Robot capture (syntax colors, `{{baseUrl}}` variable highlighting, fold markers) were
inspected manually and saved as `check-<doc>.png` when `-PlargeDocOut` is set.

## Remaining limits (honest list)

- **Enter in a very fold-heavy document is above one 60 Hz frame at p95** (pretty: 11.8 ms avg, 29.8 ms p95,
  36 ms max). Cause: every line-count change remaps 92k fold ranges and rebuilds the fold start map and the
  row index. Same-line typing is 1.6 ms. Undo of a multi-line edit has the same cost (9 ms).
- **Editing inside one huge line copies it** (3 copies of 16 MB per keystroke, 11 ms) and the undo step keeps
  old+new copies (bounded by the 64M-char undo budget).
- Highlighting of a line longer than 20k chars is per visible row segment, so a string that spans a wrap
  boundary can be colored as code until scrolled/segmented differently.
- Folding is disabled above 30M chars and highlighting above 30M chars by default (`EditorLimits`).
- Soft-wrap only (no horizontal scrolling); no multi-line regex; bracket matching ignores strings/comments.
- `onTextChanged` above 200k chars is debounced (150 ms): hosts that need the exact text immediately must call
  `flushChanges()` or use `getText()`.
- Not measured: HiDPI scaling, macOS/Windows rendering, IME input, accessibility (no display variety here).

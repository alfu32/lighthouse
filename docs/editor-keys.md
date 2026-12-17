# Editor keyboard shortcuts

<!-- Generated from the editor keymap by `./gradlew :lh-editor:generateEditorKeysDocs`. Do not edit by hand. -->

The code editors (request bodies, scripts, response viewer, settings) share one keymap. VS Code bindings are the reference; IntelliJ ones are added as aliases where they do not collide. The same table is shown in **Help > Keyboard shortcuts** and supplies the accelerators of the right-click menu. Several keys on one row are alternatives. Read-only viewers support movement, selection, copy, find, folding, zoom and the context menu; editing keys do nothing there. App-wide shortcuts (Ctrl+S, Ctrl+Enter, Ctrl+K, Ctrl+W, Ctrl+N, Ctrl+O, Ctrl+Shift+G, Ctrl+Shift+I, Ctrl+,) are not consumed by the editor.

## Caret movement and scrolling

| Action | Windows / Linux | macOS | Status |
|---|---|---|---|
| Move caret left | Left | Left | Implemented |
| Extend selection left | Shift+Left | Shift+Left | Implemented |
| Move caret right | Right | Right | Implemented |
| Extend selection right | Shift+Right | Shift+Right | Implemented |
| Move caret up one row | Up | Up | Implemented |
| Extend selection up | Shift+Up | Shift+Up | Implemented |
| Move caret down one row | Down | Down | Implemented |
| Extend selection down | Shift+Down | Shift+Down | Implemented |
| Move to previous word | Ctrl+Left | Alt+Left | Implemented |
| Extend selection to previous word | Ctrl+Shift+Left | Alt+Shift+Left | Implemented |
| Move to next word | Ctrl+Right | Alt+Right | Implemented |
| Extend selection to next word | Ctrl+Shift+Right | Alt+Shift+Right | Implemented |
| Line start (first non-blank, then column 0) | Home | Cmd+Left, Home | Implemented |
| Select to line start | Shift+Home | Shift+Cmd+Left, Shift+Home | Implemented |
| Line end | End | Cmd+Right, End | Implemented |
| Select to line end | Shift+End | Shift+Cmd+Right, Shift+End | Implemented |
| Document start | Ctrl+Home | Cmd+Up | Implemented |
| Select to document start | Ctrl+Shift+Home | Shift+Cmd+Up | Implemented |
| Document end | Ctrl+End | Cmd+Down | Implemented |
| Select to document end | Ctrl+Shift+End | Shift+Cmd+Down | Implemented |
| Page up | PageUp | PageUp | Implemented |
| Select page up | Shift+PageUp | Shift+PageUp | Implemented |
| Page down | PageDown | PageDown | Implemented |
| Select page down | Shift+PageDown | Shift+PageDown | Implemented |
| Scroll up one line (caret stays) | Ctrl+Up | Ctrl+Up | Implemented |
| Scroll down one line (caret stays) | Ctrl+Down | Ctrl+Down | Implemented |
| Go to matching bracket | Ctrl+Shift+\, Ctrl+Shift+M | Shift+Cmd+\, Ctrl+M | Implemented |
| Go to line (line or line:column) | Ctrl+G | Ctrl+G | Implemented |

## Selection and multiple carets

| Action | Windows / Linux | macOS | Status |
|---|---|---|---|
| Select all | Ctrl+A | Cmd+A | Implemented |
| Select line (repeat to extend) | Ctrl+L | Cmd+L | Implemented |
| Expand selection (word, line, document) | Alt+Shift+Right | Ctrl+Shift+Cmd+Right | Implemented |
| Shrink selection | Alt+Shift+Left | Ctrl+Shift+Cmd+Left | Implemented |
| Add caret above | Ctrl+Alt+Up, Ctrl+Alt+Shift+Up | Alt+Cmd+Up | Implemented |
| Add caret below | Ctrl+Alt+Down, Ctrl+Alt+Shift+Down | Alt+Cmd+Down | Implemented |
| Add next occurrence of the selection (the word when empty) | Ctrl+D, Alt+J | Cmd+D | Implemented |
| Select all occurrences | Ctrl+Shift+L | Shift+Cmd+L | Implemented |
| Close popup / find bar, then drop extra carets, then the selection | Esc | Esc | Implemented |

## Deleting

| Action | Windows / Linux | macOS | Status |
|---|---|---|---|
| Delete character left | Backspace, Shift+Backspace | Backspace, Shift+Backspace | Implemented |
| Delete character right | Delete | Delete | Implemented |
| Delete word left | Ctrl+Backspace | Alt+Backspace | Implemented |
| Delete word right | Ctrl+Delete | Alt+Delete | Implemented |
| Delete to line start | Ctrl+Shift+Backspace | Cmd+Backspace | Implemented |
| Delete to line end | Ctrl+Shift+Delete | Cmd+Delete | Implemented |
| Delete line | Ctrl+Shift+K | Shift+Cmd+K | Implemented |

## Lines, indentation and comments

| Action | Windows / Linux | macOS | Status |
|---|---|---|---|
| New line (keeps indentation) | Enter | Enter | Implemented |
| Insert line below | Shift+Enter | Shift+Enter | Implemented |
| Insert line above | Ctrl+Shift+Enter, Ctrl+Alt+Enter | Shift+Cmd+Enter, Alt+Cmd+Enter | Implemented |
| Move line(s) up | Alt+Up | Alt+Up | Implemented |
| Move line(s) down | Alt+Down | Alt+Down | Implemented |
| Copy line(s) up | Alt+Shift+Up | Alt+Shift+Up | Implemented |
| Copy line(s) down (duplicate) | Alt+Shift+Down, Ctrl+Shift+D | Alt+Shift+Down, Shift+Cmd+D | Implemented |
| Join lines | Ctrl+J, Ctrl+Shift+J | Ctrl+J, Shift+Cmd+J | Implemented |
| Indent selection / insert indentation | Tab | Tab | Implemented |
| Outdent | Shift+Tab | Shift+Tab | Implemented |
| Indent line(s) | Ctrl+] | Cmd+] | Implemented |
| Outdent line(s) | Ctrl+[ | Cmd+[ | Implemented |
| Toggle line comment | Ctrl+/ | Cmd+/ | Implemented |
| Toggle block comment | Alt+Shift+A, Ctrl+Shift+/ | Alt+Shift+A, Shift+Cmd+/ | Implemented |
| Toggle upper / lower case of the selection (word when empty) | Ctrl+Shift+U | Shift+Cmd+U | Implemented |

## Clipboard and history

| Action | Windows / Linux | macOS | Status |
|---|---|---|---|
| Copy (line when nothing is selected) | Ctrl+C, Ctrl+Insert | Cmd+C, Cmd+Insert | Implemented |
| Cut (line when nothing is selected) | Ctrl+X, Shift+Delete | Cmd+X, Shift+Delete | Implemented |
| Paste | Ctrl+V, Shift+Insert | Cmd+V, Shift+Insert | Implemented |
| Undo | Ctrl+Z | Cmd+Z | Implemented |
| Redo | Ctrl+Y, Ctrl+Shift+Z | Shift+Cmd+Z, Cmd+Y | Implemented |

## Find and replace

| Action | Windows / Linux | macOS | Status |
|---|---|---|---|
| Find | Ctrl+F | Cmd+F | Implemented |
| Replace | Ctrl+H, Ctrl+R | Alt+Cmd+F | Implemented |
| Find next | F3 | Cmd+G, F3 | Implemented |
| Find previous | Shift+F3 | Shift+Cmd+G, Shift+F3 | Implemented |
| Use selection (or word) for find | Ctrl+E, Ctrl+F3 | Cmd+E, Cmd+F3 | Implemented |

## Folding

| Action | Windows / Linux | macOS | Status |
|---|---|---|---|
| Fold region at caret | Ctrl+Shift+[ | Alt+Cmd+[ | Implemented |
| Unfold region at caret | Ctrl+Shift+] | Alt+Cmd+] | Implemented |
| Fold all | Ctrl+Shift+Num-, Ctrl+Alt+Shift+[ | Shift+Cmd+Num-, Alt+Shift+Cmd+[ | Implemented |
| Unfold all | Ctrl+Shift+Num+, Ctrl+Alt+Shift+] | Shift+Cmd+Num+, Alt+Shift+Cmd+] | Implemented |

## Completion, view and other

| Action | Windows / Linux | macOS | Status |
|---|---|---|---|
| Trigger completion | Ctrl+Space, Alt+/, Ctrl+I | Ctrl+Space, Cmd+I, Alt+/ | Implemented |
| Format document (where a formatter exists) | Alt+Shift+F | Alt+Shift+F | Implemented |
| Inspect the {{variable}} at the caret | Ctrl+Shift+Space, Alt+Enter | Shift+Cmd+Space, Ctrl+Shift+Space, Alt+Enter | Implemented |
| Larger text | Ctrl+=, Ctrl++, Ctrl+Shift+=, Ctrl+Num+ | Cmd+=, Cmd++, Shift+Cmd+= | Implemented |
| Smaller text | Ctrl+-, Ctrl+Num- | Cmd+- | Implemented |
| Reset text size | Ctrl+0, Ctrl+Num0 | Cmd+0 | Implemented |
| Open the context menu at the caret | Menu, Shift+F10 | Menu, Shift+F10 | Implemented |
| Toggle insert / overwrite | Insert | Insert | Implemented |

## Completion popup (while it is open)

| Action | Windows / Linux | macOS | Status |
|---|---|---|---|
| Previous suggestion | Up | Up | Implemented |
| Next suggestion | Down | Down | Implemented |
| Previous page of suggestions | PageUp | PageUp | Implemented |
| Next page of suggestions | PageDown | PageDown | Implemented |
| Insert the selected suggestion | Enter, Tab | Enter, Tab | Implemented |
| Close the popup | Esc | Esc | Implemented |

## Deliberately not bound

| Action | Windows / Linux | macOS | Status |
|---|---|---|---|
| Insert line below (VS Code) | Ctrl+Enter | Cmd+Enter | Not bound: sends the request (app shortcut); use Shift+Enter |
| Expand selection (IntelliJ) | Ctrl+W | Cmd+W | Not bound: closes the tab (app shortcut); use Shift+Alt+Right |
| Duplicate line (IntelliJ) | Ctrl+D | Cmd+D | Not bound: Ctrl+D adds the next occurrence as in VS Code; use Shift+Alt+Down or Ctrl+Shift+D |
| Redo with Ctrl+Shift+Z and delete line with Ctrl+Y (IntelliJ) | Ctrl+Y | Cmd+Y | Not bound: Ctrl+Y is redo; delete line is Ctrl+Shift+K |
| Chords (VS Code Ctrl+K Ctrl+...) | Ctrl+K ... | Cmd+K ... | Not bound: Ctrl+K opens the command palette (app shortcut); fold/unfold all have single-key bindings |
| Find in the whole workspace | Ctrl+Shift+F | Cmd+Shift+F | Not bound: no workspace search in the editor |
| Go to definition / rename symbol / peek | F12 / F2 / Alt+F12 | F12 / F2 / Alt+F12 | Not bound: no language server |
| Column (box) selection with the keyboard (left/right) | Ctrl+Shift+Alt+Left/Right | - | Not bound: use Shift+Alt+drag, or add carets above/below |
| Toggle word wrap | Alt+Z | Alt+Z | Not bound: the editor always wraps long lines |
| Soft undo of the last caret operation | Ctrl+U | Cmd+U | Not bound: not implemented |
| Backspace deleting to the previous tab stop | Backspace | Backspace | Not bound: Backspace removes one character, also in indentation |
| Auto-closing brackets and quotes | (typing) | (typing) | Not bound: deliberately not done: the editor never inserts text you did not type |
| Save, new request, open, close tab, send, palette, generate code, preferences, import | Ctrl+S/N/O/W/Enter/K/Shift+G/,/Shift+I | same with Ctrl | Not bound: app shortcuts: the editor does not consume them, they work while it has focus |

## Mouse

| Action | Windows / Linux | macOS | Status |
|---|---|---|---|
| Place the caret / drag to select | Click, drag | Click, drag | Implemented |
| Select word (drag extends by word) | Double-click | Double-click | Implemented |
| Select line (drag extends by line) | Triple-click | Triple-click | Implemented |
| Extend the selection | Shift+click | Shift+click | Implemented |
| Add or remove a caret | Alt+click | Alt+click | Implemented |
| Column (box) selection | Shift+Alt+drag | Shift+Alt+drag | Implemented |
| Inspect the {{variable}} under the pointer | Hover, Ctrl+click | Hover, Cmd+click | Implemented |
| Zoom text | Ctrl+wheel | Cmd+wheel | Implemented |
| Context menu (inside a selection keeps it, outside moves the caret) | Right-click | Right-click | Implemented |

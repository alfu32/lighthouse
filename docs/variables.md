# Variables in the desktop app

`{{name}}` references work in every value: the URL bar, parameters, headers, form fields, bodies, auth fields, protocol editors,
collection and folder settings. Names may contain dots (`scope.sub.var`) and spaces inside the braces (`{{ name }}`).

## Highlighting

Every reference is coloured by what it resolves to, in the light and the dark theme:

| State | Meaning |
|---|---|
| resolved (accent) | defined in a scope that applies to this request |
| unresolved (red) | defined nowhere: the send would leave it as written |
| secret | defined, flagged secret: the value is masked everywhere |
| dynamic | `{{$guid}}`, `{{$timestamp}}`, `{{$randomInt}}`...: generated for each request |
| external | `{{kp:...}}` (KeePass), `{{process.env.X}}`, `.env` entries: read when a request is sent |

Single-line fields and table cells draw a tinted chip behind the reference; code editors colour the text. The state is
re-evaluated whenever a variable changes, so a value you add in the popover turns the reference from red to resolved in every
open editor at once.

## The value popover

Hover a reference for a moment, Ctrl/Cmd+click it, or put the caret inside it and press Ctrl+Shift+Space (or Alt+Enter).

* The popover shows the name, the resolved value (with every `{{ref}}` expanded; the expression as written is shown underneath
  when it differs), the scope it comes from, and the scopes it shadows.
* Secrets are masked; the eye button reveals them, Copy copies the value.
* Edit the value and press Save (or Enter): it is written to the scope that defines it, exactly as the variable editors do:
  the environment file, the collection or folder settings, the request's variables. Global and runtime values live in the
  session only and are never written to a file. If the scope's settings tab is open with unsaved edits, the change goes into
  that tab's draft and waits for its Save.
* Choose another scope in "Save to" to define the name there instead: the new definition shadows the original.
* An undefined name shows "not defined" and "Add to": pick the scope (the active environment is preselected), enter a value, Add.
* Process environment, `.env`, iteration data and dynamic values are read-only: they have no editor.
* KeePass references are never opened by hovering. The popover says "KeePass entry, click to resolve"; Resolve reads that one
  entry when the database is unlocked.

The popover stays open while the pointer is inside it or a field in it has focus. Escape, a click elsewhere or typing in the
editor closes it. It never takes the keyboard focus on its own and does not open while you drag-select.

## Completion

Typing `{{` (or Ctrl+Space inside an open `{{`) lists the variables in scope with a preview of the value (secrets masked) and the
scope; Enter or Tab inserts the name and the closing braces.

![Variable popover](../modules/app-desktop/docs/var-hover.png)

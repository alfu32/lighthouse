# Variables in the desktop app

`{{name}}` references work in every value: the URL bar, parameters, headers, form fields, bodies, auth fields, protocol editors,
collection and folder settings. Names may contain dots (`scope.sub.var`) and spaces inside the braces (`{{ name }}`).

## Scopes, lifetime and precedence

A variable can be defined in seven scopes. When the same name is defined in several, the scope higher in this table wins and
the others are *shadowed* (still there, not used). The order is fixed; the desktop app, `lh run` and the scripts all use it.

<!-- scope-table:start -->
| Precedence | Scope | Stored in | Changed by | Lifetime |
|---|---|---|---|---|
| 1 (wins) | **iteration data** | the data file of a runner or `lh run --data` run | the data file | one iteration of a run (collection runner and `lh run` only) |
| 2 | **runtime** | memory only | scripts (`variables.set`, `pm.variables.set`, `bru.setVar`), negotiation session exports, the popover | until the app closes (a CLI run: until it ends) |
| 3 | **request** | the request file | you (request Variables tab), the variable popover | saved with the request |
| 4 | **folder** | `_folder.yaml` of each folder | you (folder settings), the variable popover | saved with the collection; the innermost folder wins |
| 5 | **environment** | `environments/<name>.env.yaml` (secrets encrypted next to it) | you (environment editor), the variable popover, scripts for the running session only | saved with the collection; the active one applies |
| 6 | **collection** | `lighthouse.yaml` of the collection | you (collection settings), the variable popover, scripts for the running session only | saved with the collection |
| 7 (loses) | **global** | the globals file in the application configuration folder | you (Variables tab), the variable popover, scripts (`lh.globals.set`, `pm.globals.set`, `bru.setGlobalEnvVar`) unless switched off in Preferences | saved; every collection, every start |
<!-- scope-table:end -->

**Worked example.** `host` is `https://api.example.com` in the collection, `https://staging.example.com` in the active
environment `staging`, and a script runs `variables.set("host", "http://127.0.0.1:8080")`. A request that sends
`{{host}}/orders` uses `http://127.0.0.1:8080`: runtime beats environment beats collection. Clear the runtime value (Variables
tab, "Clear runtime", or restart the app) and the request uses `https://staging.example.com`. Choose another environment and
the collection value shows through when that environment does not define `host`.

What "session" means: *runtime* values live in memory until the app closes (a `lh run`: until the run ends); nothing about
them is saved. *Globals* are saved: they are a file in the application configuration folder (its path is shown in the
Variables tab and in Preferences), so they survive a restart and apply to every collection. Environment, collection, folder and
request variables are saved in their collection's files.

### The Variables tree (left panel)

The **Variables** tab of the left panel lists *Global* first, then one node per open collection with *Collection variables*,
*Environments* (each environment a child; the active one in bold with a dot) and the folders that define variables ("All folders"
lists the rest). It has the shape of the Collections tree: a click opens the Variables tab on that scope (an environment other
than the active one is shown too, without activating it), a double click on an environment (or "Set active") activates it and the
top row's environment selector follows. The context menu has New, Duplicate, Rename (F2), Delete, Import… and Export…. Closing a
collection removes its nodes. History and script libraries have trees of the same shape (see [scripts.md](scripts.md)).

![Variables tree](../modules/app-desktop/docs/sidebar-variables.png)

### The Variables tab

Variables of the active collection and of the request that was active (or a folder) in one place: View > Variables, the
command palette ("Variables: show all scopes"), the Variables tab of the left panel, or "Show all
scopes" in the value popover. It opens as an editor tab, like the collection settings.

* Left: the scopes in precedence order, highest first, with a count of the variables each one defines and where it is stored.
* **By scope**: the selected scope's variables in the same table / raw-text editor used everywhere else. Edits take the same
  road as the owning editor: collection and folder variables go into that settings tab's draft when it is open (and wait for its
  Save), request variables into the request tab's draft, an environment into its file, globals into the globals file, runtime
  into memory.
* **Resolved**: every name visible from the chosen context with its effective value (`{{refs}}` expanded), the scope that
  wins, and the scopes it shadows. Names the request uses but nothing defines are listed in red. Secrets are masked until
  revealed. Filter by name, copy a value, or copy / move a definition into another scope.
* Runtime values show where they came from (script of a request, session export, popover) and when. Remove one, "Clear
  runtime", or "Promote to..." an environment, the collection or the globals.
* Globals: add, edit, delete, raw text, import and export of the YAML file.

![Variables tab, runtime scope](../modules/app-desktop/docs/variables-manager.png)

![Variables tab, resolved view](../modules/app-desktop/docs/variables-resolved.png)

### Globals

The globals file has the shape of an environment file (name, value, secret, enabled, description) and is read at start-up and
written whenever you edit it. Secrets follow the environment rules: the YAML holds an empty placeholder, the value is
encrypted into a `.secrets` file beside it, and saving a secret without a master key fails with a message instead of writing
it in plain text. A file that cannot be read produces a warning, the app starts with no globals, and the file is not touched
until you edit the globals.

Scripts that call `lh.globals.set`, `pm.globals.set` or `bru.setGlobalEnvVar` change the saved global (Postman semantics). The
setting "Scripts may change saved globals" in Preferences (on by default) controls that: when off, the change lives in memory
only, like a runtime value, and the saved file stays as it is. Scripts still never write collection, folder or request files.

The CLI does not read the desktop globals file implicitly: headless runs must be reproducible. Pass `lh run --globals file.yaml`
(same YAML) to use one, together with `--var name=value` for single values.

### Importing and exporting environments

**Import…** is in the Variables tab (Environment scope and Global scope), the Environments sidebar panel and the Environments
dialog. Choose one or more files; Lighthouse recognises, with the existing importers:

* Postman environment and globals exports (`*.postman_environment.json`, `*.postman_globals.json`),
* Insomnia exports (the base environment and every sub-environment),
* Bruno environment files (`environments/*.bru`),
* `.env` files (`KEY=VALUE`) and Lighthouse environment YAML (`*.env.yaml`, or the globals file).

A review dialog lists what will be created (name, number of variables, number of secrets, source file). For each one pick the
target (a Postman globals export may go to the **Globals** or become an environment) and what to do when the name already
exists: replace, merge with the file's values winning, merge with the existing values winning, or keep both (the new one is
renamed `Name (2)`). Globals use the same merge choices. Secret values are written the way environment secrets always are
(encrypted next to the environment file; refused without a master key).

**Export…** writes the selected environment, or the globals, as Postman JSON (a globals export carries
`_postman_variable_scope: globals`) or as Lighthouse YAML, by the extension you choose. Secret values are left empty unless you
answer yes to the question about including them.

On the command line `lh import file.json -o <collection>` writes Postman, Insomnia and Bruno environments into a collection;
there is no command-line import into the desktop globals file.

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
  the environment file, the collection or folder settings, the request's variables. Global values go to the globals file (saved,
  all collections); runtime values stay in memory until the app closes. If the scope's settings tab is open with unsaved edits, the change goes into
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

Ctrl+Space is often taken by the desktop's input-method switcher (IBus, fcitx, some Windows IME setups) and never reaches the app. The same
completion opens with **Alt+/** or **Ctrl+I** (**Cmd+I** on macOS) in every editor, single-line field and table cell. In the value popover
the scope drop-down stays usable with the mouse (the popover stays open while you move to an option outside it) and with the keyboard
(Tab to it, Alt+Down, arrows, Enter); once you change the scope or type, the popover stays until Save/Add, Escape or a click elsewhere,
and an unsaved draft is restored if you reopen the same variable in the same editor.

![Variable popover](../modules/app-desktop/docs/var-hover.png)

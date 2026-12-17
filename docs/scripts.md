# Script libraries

Scripts can share code. A **library** is a `*.js` (CommonJS) or `*.json` file that any script able to see it loads with `require()`.
Libraries live at three levels, like variables:

| Level | Where | Visible to |
|---|---|---|
| Folder | `<folder>/_scripts/` | scripts of the folder, its subfolders and their requests |
| Collection | `<collection>/_scripts/` | every script of the collection |
| Global | `scripts/` in the application configuration folder (next to `settings.yaml`, `globals.yaml`) | every collection of the desktop app |

The directory is called `_scripts`, not `scripts`, because a request folder called `scripts` is perfectly normal and must keep
working. `_scripts` is never listed as a request folder. Sub directories are fine: `_scripts/lib/auth.js` is `require('lib/auth')`.
Library files are plain files in the collection, so they are committed with it; the global folder is yours alone.

## Resolution order

`require(spec)` from a script of the request `orders/list.req.yaml` (`orders` is a folder), checked in this order:

1. **Bundled modules** by their exact name (`lodash`, `uuid`, `dayjs`, `moment`, `crypto-js`, `ajv`, `tv4`, `xml2js`, `csv-parse`,
   `csv-parse/sync`, `querystring`, `url`, `buffer`, `chai`, `assert`, `assert/strict`, `util`, `path`, `path/posix`, `events`,
   `crypto`). A library with one of these names is *shadowed*; the Scripts tree says so.
2. `./x`, `../x`, `/x` (relative to the directory of the item that defines the script, confined to the collection): as before.
3. Otherwise the **libraries**, innermost first, first hit wins: `orders/_scripts/`, then each parent folder, then the collection's
   `_scripts/`, then the global `scripts/`.
4. Explicit prefixes search one level only: `global:x`, `collection:x`, `folder:x` (the nearest folder).

For each name the candidates are `x`, `x.js`, `x.json`, `x/index.js`.

```js
// <collection>/_scripts/lib/auth.js
exports.header = () => 'Bearer ' + lh.variables.get('token');

// <collection>/orders/_scripts/paging.js         (folder library, requires a collection library)
const auth = require('lib/auth');
exports.page = n => ({ 'X-Page': String(n), Authorization: auth.header() });

// pre-request script of orders/list.req.yaml
const { page } = require('paging');                 // folder library
lh.request.headers.add({ key: 'X-Page', value: page(2)['X-Page'] });
const stamp = require('global:dates');              // exactly the global one, even if a collection library is called dates
```

A library searches from **its own place**: `orders/_scripts/paging.js` looks in `orders/_scripts`, the collection, then global;
`lib/auth.js` of the collection looks in the collection, then global. A **global library can only reach other global libraries**
(bare names and `./x` stay in the global folder; `collection:x` and `folder:x` fail), so a collection can never change what a
global library does. A collection library cannot shadow a `global:`-prefixed require.

Safety is the same as for local modules: no `..` out of the library folder, no symlink escape, 1 MB per file, 200 modules per run,
cycles are fine (the usual CommonJS partial exports), `require` is resolved by a static scan of string literals (also transitively).
A name that is not found fails with the places that were searched, for example
`Cannot find module 'nope'. Searched libraries: folder:/…/orders/_scripts, collection:/…/_scripts, global:/…/scripts. Bundled modules: …`.
ES module syntax (`import x from`) is **not** supported; use `require` and `module.exports`.

## Trust

Collection and folder libraries only run as part of a script of that collection, so they need the same "trust this collection"
approval as the scripts themselves. The global folder is the user's own code and is trusted.

## The desktop app

The **Scripts** tab of the left panel lists *Global* (its library files and folders), then per collection *Libraries*, *Collection
scripts* (pre-request, post-response, tests; greyed "add…" when empty) and the folders that have libraries or scripts ("All folders"
shows the rest, "Request scripts" adds requests that have scripts).

* A click opens the row: a library opens an editor tab "Script: auth.js" (JavaScript, Save, Revert, Ctrl+S) with a line showing the
  call that reaches it (`require('lib/auth')`, or `require('global:auth')` when something else hides the plain name) and a Copy
  button; a script row opens the collection / folder / request on its Scripts sub-tab and the right phase.
* Context menu and keys: New library…, New folder…, Rename… (F2), Duplicate, Delete (Delete), **Find usages** (every script of the
  open collections and every library whose `require` resolves to this file; double-click a result to open it).
* A library that hides a farther one says "shadows global library"; a library hidden by a bundled module says "hidden by bundled module".
* In every script editor: `require('` opens a list of the visible libraries (with their origin) and the bundled modules;
  Ctrl/Cmd+click or F12 on the name opens the file; a name that resolves to nothing is marked, the tooltip lists the search path.
* In every script editor (request, collection/folder settings, protocol requests, library files) typing `lh.`, `pm.`, `bru.` or `require('`
  opens the completion list on its own, and Ctrl+Space (or Alt+/, Ctrl+I; Cmd+I on macOS) opens it anywhere: the script API and JavaScript
  words are merged into one list ordered by how well they match what is typed. Ctrl+Space is often taken by the input-method switcher.
* Closing a collection removes its node from the Scripts tree and closes its library tabs.

## Headless runs

`lh run` uses the `_scripts/` folders of the collection automatically (they are part of it). The global folder is **never** read
implicitly, so a run does not depend on the machine it runs on:

```
lh run ./shop --trust --scripts ~/.lighthouse/scripts     # explicit global libraries
```

Without `--scripts`, `require('global:x')` and bare names that only exist globally fail with "Cannot find module".

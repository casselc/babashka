# bb_mcp.clj: an MCP server for babashka

A prototype [Model Context Protocol](https://modelcontextprotocol.io) server,
written as a plain babashka script, that lets an agent discover what the `bb`
binary offers from the docstrings, arglists and classes already compiled into
it, and then run code with it.

It speaks newline-delimited JSON-RPC 2.0 over stdio and needs nothing but `bb`.

## Use it

Register it as a stdio server in your MCP client, for example in Claude Code:

```sh
claude mcp add babashka -- bb /path/to/babashka/examples/mcp/bb_mcp.clj
```

or in a JSON config:

```json
{"mcpServers": {"babashka": {"command": "bb", "args": ["/path/to/examples/mcp/bb_mcp.clj"]}}}
```

Run it from a project directory with a `bb.edn` and that project's
dependencies are on the classpath too, so `doc`, `ns_publics` and `eval` can
reach them.

## Tools

| Tool | What it does |
|---|---|
| `search` | Catch-all: namespaces, var names, var docstrings and Java classes matching a regex |
| `apropos` | Vars whose name matches a regex, optionally in one namespace or by docstring |
| `find_doc` | Full docs of vars whose docstring matches, like `clojure.repl/find-doc` |
| `doc` | Docs for a var, macro, special form, namespace or Java class (members by reflection) |
| `source` | Source of a var |
| `list_namespaces` | Loaded namespaces with their first docstring line |
| `ns_publics` | Public vars of a namespace with arglists and a one-line doc |
| `list_classes` | Java classes bb supports (`babashka.classes/all-classes`) |
| `complete` | nREPL-style completions for a prefix |
| `eval` | Evaluate code; returns value, stdout, stderr; state persists between calls |

Queries are case-insensitive regexes; text that is not a valid regex is
matched literally.

## What it builds on

- `orchard.apropos/find-symbols` (bundled with bb) for apropos and find-doc
- `babashka.nrepl.impl.sci/lookup` and `completions`, the same code bb's nREPL server uses
- `babashka.classes/all-classes` and Java reflection for classes
- `clojure.repl/source-fn`, `rewrite-clj` and `cheshire`

## Limits

- `source` for built-in vars (clojure.core, babashka.fs, ...) needs network:
  bb does not ship their sources and fetches the matching jars from Maven into
  `~/.m2` on first use. Offline, the tool returns the file and line instead.
  Sources of bundled namespaces (orchard.\*, nrepl.\*, ...) and of files on
  disk work offline.
- `list_namespaces` shows loaded namespaces. Bundled ones that load on demand
  (clojure.spec.alpha, clojure.tools.deps, nrepl.\*, cider.nrepl.\*, orchard.\*)
  are required when you name them in `doc` or `ns_publics`.
- `eval` captures `*out*` and `*err*`, but code that writes straight to the
  process's stdout (for example `babashka.process/shell` with inherited IO)
  would corrupt the protocol stream. A timed-out eval is cancelled, but a busy
  loop that ignores interruption keeps running.
- Requests are handled one at a time.
- Class member lists come from reflection and may list methods that bb's
  reflection config does not allow calling.

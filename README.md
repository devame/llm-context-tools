# llm-context

`llm-context` builds a persistent code graph and turns the relevant parts of that
graph into compact context for developers and AI coding assistants.

It supports Clojure, ClojureScript, CLJC, Janet, and selected EDN project
configuration. Analysis and search run locally; source code is not sent to a
remote service.

## What it gives you

- Exact callers, callees, ownership, protocol, event, and state relationships.
- Local hybrid search combining Datalevin FTS and LateOn-Code semantic retrieval.
- Bounded context packets for a symbol or natural-language question.
- A user-level multi-worktree global daemon with shared base snapshots and
  per-workspace overlays, plus `--no-service` one-shot CLI execution.
- EDN, JSON, JSONL, and Markdown exports for tools and agents.

Semantic retrieval helps find relevant starting points. Graph traversal still
uses only analyzer-proven, in-project relationships; ambiguous, dynamic, and
external references cannot silently become graph edges.

## Requirements

- JDK 23 or newer.
- Clojure CLI 1.12+ when running or building from source.
- Optional NextPlaid (`next-plaid-api`) for semantic indexing and hybrid search
  (exact graph analysis and FTS work without it).

## Install

Linux and macOS:

```bash
curl -fsSL https://raw.githubusercontent.com/devame/llm-context-tools/main/install.sh | sh
```

Windows PowerShell:

```powershell
irm https://raw.githubusercontent.com/devame/llm-context-tools/main/install.ps1 | iex
```

The installer verifies SHA-256 checksums for `llm-context.jar` and
`USER-GUIDE.md` before installing the launcher script into `~/.local/bin` (or
`$LLM_CONTEXT_INSTALL_DIR`).

Set `LLM_CONTEXT_VERSION=0.12.13` to pin the current release, or
`LLM_CONTEXT_RELEASE_URL=file:///path/to/dist` for offline installs. See the
[user guide](docs/user-guide.md#installation-and-troubleshooting) for all
installer options and accelerator configuration.

## Index your first project

Run these commands from the repository root:

```bash
llm-context init
llm-context doctor
llm-context analyze
```

`init` confirms the project root and creates `llm-context.edn`. `analyze`
routes through the user-level global daemon (autostarting it unless
`--no-autostart` / `--no-service` is set), building a shared base snapshot for
the repository and lightweight overlays per worktree. Use
`llm-context analyze --no-service` for a project-local one-shot run without the
daemon.

Target any project without changing directories:

```bash
llm-context -C /path/to/project query stats
```

### Check semantic indexing progress

```bash
llm-context semantic status
llm-context semantic status --watch
llm-context semantic status --verbose
```

Semantic indexing is complete when verbose status shows `:completeness :complete`,
`:coverage-percent 100.0`, and `:pending`, `:leased`, `:failed`, and `:dirty` all
zero. Graph queries work immediately after `analyze`; hybrid search falls back to
Datalevin FTS when semantic retrieval is unavailable or catching up.

## Find and understand code

Search by name or question:

```bash
llm-context query find-symbol authenticate
llm-context query search "where is authentication handled?"
llm-context query search "where is authentication handled?" --explain
```

Inspect exact relationships after choosing a symbol ID:

```bash
llm-context query callers symbol:...
llm-context query callees symbol:...
llm-context query trace symbol:... --depth 3
```

Build a bounded context packet or export deterministic graph data:

```bash
llm-context context authenticate --max-tokens 4000
llm-context context --intent "where is authentication failure handled?"
llm-context export --format jsonl --output graph.jsonl
llm-context summary --output graph-summary.md
```

Run `llm-context --help` or `llm-context help <command>` for the full CLI
surface. See [Query the project](docs/user-guide.md#query-the-project) and
[Build bounded context](docs/user-guide.md#build-bounded-context) for options.

## Service & maintenance

The global daemon serves all repositories and git worktrees for the current user:

```bash
llm-context service status --all
llm-context service restart
llm-context service stop
llm-context maintenance repos
llm-context maintenance gc --dry-run
```

## Configuration

`llm-context.edn` configures included/excluded paths, store path, global daemon
retention, semantic provider settings, and context budgets. See defaults in
[`resources/llm_context/default-config.edn`](resources/llm_context/default-config.edn)
and the [user guide](docs/user-guide.md).

## Supported files and upgrades

Source analysis recognizes `.clj`, `.cljs`, `.cljc`, and `.janet` files, plus
selected `deps.edn`, `bb.edn`, `shadow-cljs.edn`, and `.clj-kondo/config.edn`
files. Unsupported extensions are ignored. If an upgrade bumps the graph format,
`analyze` (or `analyze --full`) rebuilds the derived database cleanly without
modifying source files or `llm-context.edn`.

## Run from source

```bash
clojure -M -m llm-context.main doctor
clojure -M -m llm-context.main init
clojure -M -m llm-context.main analyze --full --no-service
clojure -M -m llm-context.main query stats --no-service
```

Build and run the distribution JAR:

```bash
clojure -T:build dist
java --enable-native-access=ALL-UNNAMED -jar dist/llm-context.jar help
```

## Development

```bash
clojure -M scripts/verify-dependencies.clj
clojure -M:test
clojure -T:build dist
gcc -O2 -Wall -Wextra -o dist/llm-context-fast src-c/llm_context_fast.c
scripts/verify-release-quality.sh dist/llm-context.jar
sh test/install-unix.sh
```

## Documentation

- [User guide](docs/user-guide.md) — workflows, CLI commands, configuration, and troubleshooting.
- [Dependency registry](docs/dependencies.md) — authoritative versions, artifacts, and drift checks.
- [Architecture and tradeoffs](docs/architecture.md) — runtime, global daemon, and storage design.
- [Semantic graph model](docs/semantic-graph.md) — entities, relationships, provenance, and graph format 5.
- [Performance benchmarks](docs/benchmarks.md) — benchmark suites and methodology.

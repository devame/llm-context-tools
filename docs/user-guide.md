# User guide

`llm-context` builds a local semantic code graph for Clojure, ClojureScript,
CLJC, Janet, and selected EDN project configuration. Datalevin and clj-kondo
run embedded inside the JVM; no external database server is required.

## Initialize and analyze

Run these commands from a repository root:

```bash
llm-context init
llm-context doctor
llm-context analyze
```

`init` confirms the canonical project root before writing `llm-context.edn`.
Default analysis scans `"."` while respecting Git ignores and configured
exclusions (`:analysis :exclude`), recognizing `.clj`, `.cljs`, `.cljc`,
`.janet`, `deps.edn`, `bb.edn`, `shadow-cljs.edn`, and `.clj-kondo/config.edn`.

- Clojure-family sources use the embedded clj-kondo API and `tools.reader` (with
  evaluation disabled). Project code and macros are never executed.
- Janet sources use the packaged Tree-sitter grammar and a static module-aware
  resolver pinned to Janet 1.41.2.
- Analysis never invokes `clojure`, `lein`, `npm`, `janet`, or build tools.

By default, commands talk to the single user-level global daemon (autostarted
over a Unix domain socket on Linux/macOS or loopback TCP on Windows). The daemon
maintains shared base snapshots per repository ID (`:repo-id` or Git remote /
root commit / directory hash) and lightweight delta overlays per workspace or
git worktree:

```bash
llm-context analyze                 # update active base or workspace overlay
llm-context analyze --promote-base  # build/advance shared base snapshot for HEAD
llm-context analyze --overlay-only  # refresh only this workspace's delta overlay
llm-context analyze --full          # rebuild base snapshot from scratch
llm-context analyze --check         # validate sources without opening any DB
llm-context analyze --no-service    # run in-process on local .llm-context/db
```

## What the graph guarantees

Traversable edges always have `:resolution/exact`, confidence `1.0`, analyzer
evidence, and an in-project target. External library calls, dynamic calls,
ambiguous definitions, and unresolved symbols are stored as diagnostic
`reference` records—searchable, never traversed by `callers`, `callees`,
`trace`, or `context`.

Malformed or conflicting snapshots fail before persistence so the last complete
graph remains intact. ClojureScript adapters emit typed topics for re-frame
events, subscriptions, effects, coeffects, and statically recoverable state keys.

## Query the project

```bash
llm-context query --help
llm-context query search --help
llm-context query stats --format compact
llm-context query files [pattern] --format compact --limit 50
llm-context query outline evaluator.janet --kind function --format compact
llm-context query find-symbol authenticate --format compact --limit 10
llm-context query search "where is authentication handled?" --format compact --limit 5
llm-context query search "where is authentication handled?" --explain
llm-context query search "where is authentication handled?" --source-preference production --explain
llm-context query callers symbol:...
llm-context query callees symbol:... --include-external
llm-context query trace symbol:... --depth 3 --limit 100
llm-context query entry-points
llm-context query effects
llm-context query unresolved --classification dynamic
llm-context query topics
llm-context query dispatchers event-key
llm-context query state-readers saved-programs
```

Topic subcommands include `topics`, `registrations`, `dispatchers`,
`subscribers`, `state-readers`, and `state-writers`. Top-level shortcuts
`stats`, `entry-points`, and `side-effects` delegate directly to `query`.

`query search` supports:
- `--mode hybrid` (default: RRF + multi-signal fusion over LateOn and Datalevin FTS)
- `--mode fts-only` (Datalevin FTS only)
- `--mode lateon-only` (LateOn semantic embeddings only)
- `--source-preference auto|production|test|none`
- `--intent-rerank` (apply structural qualification / shape awareness)
- `--semantic-timeout-ms N`
- `--explain` (return retrieval telemetry, query plan, and feature scores)

If semantic retrieval times out or NextPlaid is unavailable in hybrid mode,
`query search` degrades gracefully to Datalevin FTS results with an explicit
stderr warning.

## Build bounded context

```bash
llm-context context authenticate --depth 3 --max-tokens 4000
llm-context context --intent "where is authentication failure handled?"
llm-context context --intent "where are authentication tests?" --source-preference auto
llm-context context authenticate --direction outgoing --edge-kind calls --format edn
```

`context` traverses exact calls, macro invocations, protocol implementations,
and event/state topic bridges under a shared token budget (`--max-tokens`) and
depth limit (`--depth`).

With `--intent`, `context` runs hybrid retrieval and structural seed
qualification (`llm-context.intent`):
- Lookup requests keep a focused primary seed.
- Complete aggregate ownership enables bounded multi-root set expansion.
- Connected call flows expand across qualified multi-root paths.
- Intent queries default to `--source-preference auto`, preferring production
  code for implementation questions and tests when tests are explicitly asked
  about. Paths can be reclassified via `:context :source-role-overrides` in
  `llm-context.edn` using `*`, `**`, and `?` globs.

## Semantic indexing & maintenance

Inspect or synchronize LateOn indexing when running the global daemon:

```bash
llm-context semantic status
llm-context semantic status --watch --interval-ms 1000
llm-context semantic status --verbose
llm-context semantic sync --wait --timeout-ms 60000
llm-context semantic failures
llm-context semantic dirty
llm-context semantic retry --failed --wait
```

Manage the user-level global daemon and storage retention:

```bash
llm-context service start
llm-context service status --all
llm-context service restart
llm-context service stop
llm-context service foreground [--systemd-socket]

llm-context maintenance repos
llm-context maintenance gc --dry-run
llm-context maintenance gc --overlay-ttl-days 7 --keep-bases 2
```

Export deterministic snapshots:

```bash
llm-context export --format edn --output graph.edn
llm-context export --format json --output graph.json
llm-context export --format jsonl --output graph.jsonl
llm-context summary --output graph-summary.md
```

## Graph format 5

Graph format 5 uses Datalevin `1.2.11` `:db/noindex true` storage on wide text
attributes and replaces legacy character trigram datoms with the native
`symbol-names` FTS domain for fast prefix and fuzzy symbol matching. Semantic
documents are versioned at v5 (`llm-context-v5` index name), embedding
owner aggregates, production callers, and callee summaries with exact base/overlay
document-hash parity so untouched symbols in edited files reuse base embeddings.

## Installation and troubleshooting

Installers (`install.sh` and `install.ps1`) support:
- `LLM_CONTEXT_VERSION`: pin a release tag (default: `latest`)
- `LLM_CONTEXT_INSTALL_DIR`: install target (default: `~/.local/bin` on Unix,
  `%LOCALAPPDATA%\llm-context` on Windows)
- `LLM_CONTEXT_RELEASE_URL`: override base URL (supports `file://`)
- `LLM_CONTEXT_SKIP_PATH_UPDATE=1`: skip shell profile updates (`install.sh`)

Run `llm-context doctor` to inspect Java version, project root, native Janet
parser loading, NextPlaid (`next-plaid-api`) availability, CUDA device/provider
readiness, and active daemon reachability.

### CPU and CUDA configuration

Configure accelerator and precision in `llm-context.edn`:

```edn
{:semantic
 {:lateon-code
  {:accelerator :auto       ; :auto, :cpu, or :cuda
   :quantization :auto      ; :auto, :int8, or :fp32
   :cuda-library-paths []   ; extra shared-library directories
   :cuda-encoding-sessions 1
   :cuda-encoding-batch-size 8
   :cuda-update-concurrency 1}}}
```

`:auto` chooses CUDA + FP32 only when a CUDA device, ONNX Runtime CUDA provider
libraries, and `model.onnx` are present; otherwise it selects CPU + INT8 and
surfaces explicit fallback reasons in `doctor` and `semantic status`. Explicit
`:cuda` fails closed if CUDA prerequisites are missing or if combined with
`:int8`. HTTP 429/503 backpressure reduces worker upload concurrency to `1` during
cooldown without exhausting per-document retry attempts.

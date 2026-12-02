# Dependency registry

The authoritative dependency and artifact inventory is
[`resources/llm_context/dependencies.edn`](../resources/llm_context/dependencies.edn).
It serves as the single source of truth for JVM dependencies, toolchain pins,
Janet native parser builds, NextPlaid/ONNX Runtime releases, GitHub Actions, and
the pinned LateOn-Code semantic model contract.

Verify repository-wide consistency with:

```sh
clojure -M scripts/verify-dependencies.clj
```

`scripts/build-release.sh` runs this check automatically before building the
distribution JAR and running the release corpus quality gate.

## Current dependency groups

| Group | Pinned contract |
| --- | --- |
| JVM runtime | Clojure 1.12.5, clj-kondo 2026.08.04, data.json 2.5.2, tools.reader 1.6.0, Datalevin Embedded 1.2.11, JTreeSitter 0.26.1, Tree-sitter 0.26.6 |
| JVM test/build | Cognitect test-runner tag `v0.5.1` (`dfb30dd`), tools.build 0.10.14 |
| Toolchain | Java 23 minimum and compile target (CI runs Java 25 and Node 24 for action scripts) |
| Janet/native parser | Janet catalog 1.41.2; Tree-sitter 0.26.12 (ABI 14); `sogaiu/tree-sitter-janet-simple` verified archive SHA-256; Zig 0.15.1 minimum |
| Semantic runtime | NextPlaid `1.7.0` (`v1.7.0`); ONNX Runtime `1.29.0` (CPU/CUDA Linux x64, macOS arm64, Windows x64) |
| Semantic model | `lightonai/LateOn-Code` at immutable commit `ace431824f35db231178fc602e33296784762a2e` (FP32 `model.onnx` + INT8 `model_int8.onnx` SHA-256 pinned) |
| Host tools | `clojure`, `java`, `curl`/`wget`, `tar`, `sha256sum`/`shasum`, `zig` (when building native grammar), `gcc` (optional C fast launcher) |

Build the local Linux native Janet grammar library when needed with:

```sh
scripts/build-janet-grammar.sh
```

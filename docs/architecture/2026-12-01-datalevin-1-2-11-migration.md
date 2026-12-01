# Architecture Decision: Upgrade Datalevin Embedded `1.0.2` -> `1.2.11`

- Date: 2026-12-01
- Status: Accepted
- Scope: `deps.edn`, dependency manifest, provider qualification, and existing LMDB database migration

## Context

`llm-context` pinned `org.datalevin/datalevin-embedded` at `1.0.2` (`resources/llm_context/dependencies.edn`, `deps.edn`). Upstream Datalevin `1.2.11` accumulates major engine, memory-safety, concurrency, and storage format improvements across `1.1.0` and `1.2.0–1.2.11`:

- **Storage format v2 & compact AVE indexes:** `dtlvnative 1.2.2` introduces DLMDB data format version 2, prepared-copy, and projected EAV native bindings (`1.2.0` / `1.2.11`), while `1.1.0` switches AVE indexes to `DUPFIXED` format (smaller on-disk footprint and faster scans).
- **Concurrency & resource leak fixes:** Fixes native KV cursor memory leaks (`1.2.4`), resolves a concurrent scan sorting race (`1.2.11`), reuses zstd contexts for giant datoms (`1.2.0`), and allocates/releases large (`> 1 MiB`) direct memory buffers on demand instead of pinning peak RSS permanently (`1.2.8`).
- **Query & write throughput:** Adds templated compiled transaction paths, selective EAV native materialization, per-scan short-string dictionaries, and faster query planning (`1.2.10`–`1.2.11`).
- **WAL / dependency alignment:** Keeps standard single-writer embedded semantics (`:wal-shared?` removed in `1.2.0`, unused in `llm-context`).

## Decision

1. **Upgrade the dependency pin** from `1.0.2` to `1.2.11` in `deps.edn`, `resources/llm_context/dependencies.edn`, `docs/dependencies.md`, and `test/llm_context/provider_qualification_test.clj` without changing the `llm-context` canonical graph format (`graph-format-version 4`).
2. **Use Datalevin's automatic stream migration for existing stores:** Because `1.0.x -> 1.2.11` crosses DLMDB v1 -> v2 and `DUPFIXED` AVE, opening an existing `1.0.x` database triggers `datalevin.migrate/perform-migration`, which downloads the source-version standalone jar (`1.0.0`/`1.0.2`), streams all Datalog datoms and KV DBIs into a staged v2 database (rebuilding AVE and full-text indexes), verifies exact entry counts, backs up the source directory to `<dir>.bak-<timestamp>`, and atomically swaps the migrated database into place. Stop `llm-context.service` before running migration so no process holds `lock.mdb`.
3. **Defer opt-in `1.2.x` API adoption to focused follow-up changes:**
   - `:db/noindex` schema updates require empty attributes unless existing indexes are rebuilt, so non-essential attribute AVE pruning is deferred to a future schema migration.
   - `prepare-q` / `prepare-pull` / `execute-prepared` (for hot repeated Datalog queries) and native `fulltext` `:fuzzy`/`:prefix` leaves remain opt-in enhancements to evaluate cleanly on top of the verified storage baseline.

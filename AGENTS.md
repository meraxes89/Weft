# AGENTS.md — Weft agent entry point

This is the cross-agent entry point for AI coding agents working in this
repository. Keep it short; the project documents are the authority.

## Read first

- **Ask early on any doubt:** Whenever you have even slight doubt about scope,
  diagnosis, or design choices, ask the user before guessing.

1. [CONTRIBUTING.md](CONTRIBUTING.md) — workflow, tests, docs, review rules.
2. [docs/README.md](docs/README.md) — the four document types and the
   decision table for what to update.
3. [docs/SYSTEMS.md](docs/SYSTEMS.md) — the subsystem index (`S01`–`S05`).
   Read the `Sxx` page before changing a subsystem.

Respond in English.

## Non-negotiables

- Make minimal, focused changes. One problem per PR.
- **Zero-allocation hot path:** `publish()`, `claim()`, and Compose draw-phase
  reads must never allocate, lock, or spin.
- **No new dependency without a documented rationale** in the PR description.
- **Tests and docs ship with the code:**
  - Behaviour changes update the matching `Sxx` page in `docs/systems/` in the same PR.
  - Irreversible choices (ABI, memory model, FFI boundary) get a new ADR in `docs/adr/`.
  - Proposals get an RFC in `docs/rfc/`.
  - User-facing shipped changes get a `CHANGELOG.md` entry.
- **Run lightweight checks locally:** Run `python3 scripts/verify_docs.py` after
  doc edits, and `make test` for C11 kernel changes. Leave full Android NDK/Gradle
  and TSan matrix runs to CI when running on Termux/Android.
- **Honesty is a feature:** Only report commands, tests, and measurements you
  directly observed. Never fabricate benchmarks or status.

# Contributing to Weft

Weft is a minimal, wait-free C11 triple-buffer kernel (**Triad Protocol**) with
Android JNI and Jetpack Compose bindings for zero-allocation, lock-free
high-frequency UI state. See [docs/PHILOSOPHY.md](docs/PHILOSOPHY.md) for the
design principles and this document for the workflow.

**Security issues are not public issues.** Report vulnerabilities privately
per [SECURITY.md](SECURITY.md).

## Project layout

```text
core/c/      C11 Triad Protocol kernel, fan-out ring, SIMD claim-copy, litmus & unit tests
android/     Android NDK/JNI bridge (weft-core), Compose adapter (weft-compose), BOM, sample-app
docs/        Authoritative engineering documentation (systems, ADRs, RFCs, playbooks)
scripts/     Lightweight repo verification scripts (verify_docs.py)
.github/     CI workflow (C11 gcc/clang + ASan/UBSan + TSan + Android Gradle/NDK)
```

## Development environment

- **C11 Kernel:** `gcc` or `clang` with C11 support, `make`, POSIX threads (`-pthread`).
- **Android:** JDK 17, Android SDK (compileSdk 35, minSdk 24), NDK `27.0.12077973`, CMake `3.22.1`.

See [docs/playbooks/BUILD_AND_TEST.md](docs/playbooks/BUILD_AND_TEST.md) for exact commands.

## Workflow

1. **Branch from `main`:** `<type>/<slug>` (e.g., `fix/jni-buffer-bounds`, `feat/compose-cursor`).
   Types: `fix`, `feat`, `perf`, `refactor`, `docs`, `chore`.
2. **Small, single-purpose PRs:** One concern per PR. Performance PRs must include
   before/after measurements on target hardware.
3. **Tests are part of the change:** C11 changes must pass `make test` and
   `make test-asan` (and `make test-tsan` on Linux glibc / CI).
4. **Docs update in the same PR:** Follow the [documentation decision table](docs/README.md#which-document-do-i-update).
5. **CI green → merge:** `main` is protected; `C11 Kernel (gcc)`, `C11 Kernel (clang)`,
   and `Android NDK & Gradle` must pass before merging.

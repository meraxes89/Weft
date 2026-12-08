# S05 — CI & Verification

## Purpose
3-tier Hub-and-Spoke unified CI pipeline (`.github/workflows/ci.yml`) with reusable spokes (`_ci-c-kernel.yml`, `_ci-android.yml`) and local verification entry points (`Makefile`, `core/c/Makefile`, `scripts/verify_docs.py`).

## Pipeline Tiers
1. **Tier 1 — `Preflight` (`ci.yml`):**
   - Runs `python3 scripts/verify_docs.py` (links, `Sxx` coverage, source paths).
   - Uses `dorny/paths-filter@v3` on `pull_request` to skip untouched spokes (`push`/`merge_group` run the full matrix).
2. **Tier 2 — Parallel Spokes (`workflow_call`):**
   - **`_ci-c-kernel.yml` (`gcc` + `clang`):** `make test`, `make test-asan`, `make test-tsan` with `-std=c11 -Wall -Wextra -Werror`.
   - **`_ci-android.yml`:** JDK 17, NDK `27.0.12077973`, CMake `3.22.1`, host-JVM `libweft_core.so` build from `android/weft-core/src/androidMain/cpp/weft_jni.c`, KMP JVM/Android tests + WasmJS compile, `assembleRelease`, `publishToMavenLocal`, and `python3 scripts/verify_maven_metadata.py`.
3. **Tier 3 — `CI gate (blocking)` (`ci.yml`):**
   - The single required status check registered in Branch Protection on `main`.
   - Passes when every Tier 1/2 job is `success` or `skipped`; fails on `failure` or `cancelled`.
4. **Emulator (`emulator.yml`):**
   - Triggered on `pull_request` (`core/c/**`, `android/**`), `workflow_dispatch`, or nightly (`0 2 * * *`): runs `:sample-app:connectedDebugAndroidTest` (`SampleAppEndToEndTest`, `LmkReattachTest`) on an API 35 x86_64 emulator with KVM.
5. **Release (`release.yml`):**
   - Triggered on `v*` tags (or `workflow_dispatch`): gates on `_ci-c-kernel.yml` + `_ci-android.yml`, runs on `macos-15` to publish all 5 KMP targets (`android`, `jvm`, `iosArm64`, `iosSimulatorArm64`, `wasmJs`) atomically to GitHub Packages (`dev.weft:weft-bom`, `weft-core`, `weft-compose`), verifies `.module` metadata via `scripts/verify_maven_metadata.py`, and uploads C11 kernel tarball, release AARs, `sample-app` APK, and `SHA256SUMS.txt` to GitHub Releases.

# S05 — CI & Verification

## Purpose
Single, fast, reproducible CI pipeline (`.github/workflows/ci.yml`) and local build entry points (`Makefile`, `core/c/Makefile`, `scripts/verify_docs.py`).

## Jobs
1. **`C11 Kernel (gcc)` & `C11 Kernel (clang)`** (`ubuntu-latest`):
   - `make test`: `-std=c11 -Wall -Wextra -Werror` unit + `L1`–`L16` litmus tests.
   - `make test-asan`: AddressSanitizer + UndefinedBehaviorSanitizer.
   - `make test-tsan`: ThreadSanitizer on concurrent litmus tests.
2. **`Android NDK & Gradle`** (`ubuntu-latest`):
   - JDK 17, NDK `27.0.12077973`, CMake `3.22.1`.
   - `./gradlew test assembleRelease --stacktrace` in `android/`.
3. **Documentation integrity:**
   - `python3 scripts/verify_docs.py` validates markdown links, `Sxx` coverage, and source paths.

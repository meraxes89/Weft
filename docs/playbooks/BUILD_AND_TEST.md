# Playbook: Build, Test, and Reproducibility

## 1. C11 Kernel & Litmus Suite

```sh
# Build and run fanout_test, fanout_simd_test, and L1-L16 litmus tests
make test

# Specify compiler explicitly (CI tests both gcc and clang)
make test CC=clang

# Run AddressSanitizer + UndefinedBehaviorSanitizer
make test-asan CC=clang

# Run ThreadSanitizer (Linux glibc / CI; Termux Bionic does not support TSan pthread_create)
make test-tsan CC=clang

# Run C11 publish/claim latency & throughput benchmark
make bench CC=clang

# Remove build artifacts
make clean
```

## 2. Documentation Verification

```sh
python3 scripts/verify_docs.py
```

## 3. Android NDK & Gradle

Requires JDK 17, Android SDK (`platforms;android-35`, `build-tools;35.0.0`), NDK `27.0.12077973`, and CMake `3.22.1`.

```sh
cd android
./gradlew test assembleRelease --stacktrace
```

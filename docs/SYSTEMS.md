# Subsystem Index

Every code area in Weft belongs to one of these subsystems (`S01`–`S05`).
Read the corresponding page before modifying a subsystem.

| ID | Subsystem | Owner Surface | Key Sources | Spec |
|---|---|---|---|---|
| **S01** | Triad Protocol Kernel | 1W1R wait-free 3-buffer C11 exchange & revocation | `core/c/include/weft/weft.h`, `core/c/src/triad/weft.c`, `core/c/tests/litmus_runner.c` | [S01](systems/S01-triad-kernel.md) |
| **S02** | Fan-out Ring & SIMD | Multi-slot ring buffer, frame cursor, NEON/scalar copy | `core/c/include/weft/fanout*.h`, `core/c/src/fanout/*.c` | [S02](systems/S02-fanout-ring.md) |
| **S03** | Android JNI Bridge | NDK CMake build, `weft_jni.c`, Kotlin `weft-core` bindings, `dev.weft.playhead` media channel | `android/weft-core/src/main/cpp/weft_jni.c`, `android/weft-core/src/main/cpp/CMakeLists.txt`, `android/weft-core/src/main/kotlin/dev/weft/TriadNative.kt`, `android/weft-core/src/main/kotlin/dev/weft/playhead/` | [S03](systems/S03-android-jni.md) |
| **S04** | Compose Heddle | Jetpack Compose draw-phase modifiers & frame-loop hooks | `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftHeddle.kt`, `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftModifiers.kt`, `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftCanvasNode.kt`, `android/weft-compose/src/main/kotlin/dev/weft/compose/BaseWeftDrawNode.kt`, `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftCanvasScopeModifier.kt`, `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftPlayheadCanvasModifier.kt`, `android/weft-compose/src/main/kotlin/dev/weft/compose/shader/`, `android/weft-compose/src/main/kotlin/dev/weft/compose/texture/`, `android/weft-compose/src/main/kotlin/dev/weft/compose/pacer/`, `android/sample-app/src/main/kotlin/dev/weft/sample/MainActivity.kt` | [S04](systems/S04-compose-heddle.md) |
| **S05** | CI & Verification | GitHub Actions matrix, sanitizers, doc integrity gate | `.github/workflows/ci.yml`, `Makefile`, `core/c/Makefile`, `scripts/verify_docs.py` | [S05](systems/S05-ci-verification.md) |

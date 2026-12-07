# S04 — Compose Heddle

## Purpose
Jetpack Compose draw-phase integration (`android/weft-compose/src/main/kotlin/dev/weft/compose/`) that claims the latest frame during `DrawScope` without triggering Compose recomposition, plus `android/sample-app/` as the standalone showcase.

## Sources
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftHeddle.kt`
- `android/weft-compose/src/main/kotlin/dev/weft/compose/WeftModifiers.kt`
- `android/sample-app/src/main/kotlin/dev/weft/sample/MainActivity.kt`
- `android/sample-app/src/test/kotlin/dev/weft/sample/SampleFrameAllocTest.kt`
- `android/sample-app/src/androidTest/kotlin/dev/weft/sample/SampleAppEndToEndTest.kt`
- `android/sample-app/src/androidTest/kotlin/dev/weft/sample/LmkReattachTest.kt`

## Boundary Rules
- `claim()` runs inside the draw phase only (`weftDraw` / `weftDrawWords`), never during composition or layout.
- No per-frame object allocations inside draw modifiers.

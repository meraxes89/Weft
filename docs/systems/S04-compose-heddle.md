# S04 — Compose Heddle

## Purpose
Jetpack Compose draw-phase integration (`android/weft-compose/src/main/kotlin/dev/weft/compose/`) that claims the latest frame during `DrawScope` without triggering Compose recomposition.

## Sources
- `WeftHeddle.kt`
- `WeftModifiers.kt`
- `WeftGovernedDraw.kt`

## Boundary Rules
- `claim()` runs inside the draw phase only, never during composition or layout.
- No per-frame object allocations inside draw modifiers.

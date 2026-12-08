---
name: weft-lyrics
description: >-
  Eliminate 50 ms playback recomposition storms and nested AnimatedWord Composables
  using WeftTimestampIndex, WeftDiscreteIntEffect, rememberWeftDiscreteInt,
  Modifier.weftTextSweep, WeftSweepSegments, and WeftGlowPalette. Use when
  wiring synced lyrics, auto-scroll effects, karaoke word sweep, or Indic/RTL text.
---

# Weft Lyrics: Discrete State Bridge & Draw-Phase Karaoke Sweep

Load `weft` for Gradle setup, `weft-playhead` for `WeftPlayheadChannel` layout, and `weft-compose` for `WeftFrameHub`. Use **one** `WeftFrameHub` bound to a single `WeftSlotReader` from `playheadChannel` to drive scrolling, line highlighting, and per-row word sweeps with 0 allocations and 1 hazard pin.

## 1. Kill 50 ms Recomposition Storms (`WeftTimestampIndex` + Discrete Bridge)

Never pass changing `positionMs` `State<Long>` into `LyricsView` or `NowPlayingScreen`.

1. Remember primitive timestamp arrays and resolver once per track:
```kotlin
val lineStartsMs = remember(lines) { LongArray(lines.size) { lines[it].startMs } }
val lineEndsMs = remember(lines) { LongArray(lines.size) { lines[it].endMs } } // optional: NO_INDEX on gaps
val timestampIndex = remember(lineStartsMs, lineEndsMs) {
    WeftTimestampIndex(
        lineStartsMs = lineStartsMs,
        lineEndsMs = lineEndsMs,
        tieBreak = WeftTieBreak.LAST, // use WeftTieBreak.FIRST for overlapping duet lines
    )
}
```
2. Remember **one** `WeftFrameHub` from one `playheadChannel.createReader()` (with `DisposableEffect` close + `WeftIdlePolicy.AutoPark(12, playheadChannel)`):
```kotlin
var hintIndex = WeftTimestampIndex.NO_INDEX
val indexExtractor = remember(timestampIndex) {
    hintIndex = WeftTimestampIndex.NO_INDEX
    WeftIndexExtractor { _, ints, _, _ ->
        val posMs = (ints.get(0).toLong() and 0xFFFF_FFFFL) or (ints.get(1).toLong() shl 32)
        hintIndex = timestampIndex.resolve(posMs, hintIndex)
        hintIndex
    }
}
```
- Tracking `hintIndex` in a plain closure var (UI thread only, never `mutableIntStateOf`) keeps 99.9% of linear ticks at **O(1)** and seeks at O(log N).
3. Trigger auto-scroll with **0 recompositions** (not even on line change) via `WeftDiscreteIntEffect` (exact **1-parameter** `suspend (newIndex: Int) -> Unit`):
```kotlin
WeftDiscreteIntEffect(
    hub = playheadHub,
    extractor = indexExtractor,
) { newLineIndex ->
    if (newLineIndex >= 0) {
        listState.animateScrollAndCentralizeItem(newLineIndex)
    }
}
```
4. If a UI badge or formatted clock (`01:24`) genuinely needs Compose state, use `val activeSeconds by rememberWeftDiscreteInt(playheadHub, extractor = secondsExtractor)` — emits at most 1 Snapshot write/sec.

## 2. Draw-Phase Word Sweep (`Modifier.weftTextSweep`)

Replace 40–110 `AnimatedWord` Composables per line with **1** whole-paragraph layout + draw modifier. Whole-paragraph shaping keeps Indic Devanagari matras, shirorekha, Arabic ligatures, and BiDi/RTL intact, while `ClipOp.Difference` punches lifted words out cleanly with zero ghosting.

1. Pre-allocate shared styling objects per screen/theme (never allocate inside draw):
```kotlin
val verticalPadPx = with(density) { 8.dp.toPx() }
val glowPalette = remember(sungColor, verticalPadPx) {
    // Holds blurRadiusPx constant across 32 alpha buckets -> 100% Skia glyph-blur cache hit
    WeftGlowPalette(glowColor = sungColor, blurRadiusPx = verticalPadPx)
}
val sweepStyle = remember(unsungColor, sungColor, glowPalette, verticalPadPx) {
    WeftTextSweepStyle(
        unsungColor = unsungColor,
        sungColor = sungColor,
        glowPalette = glowPalette,
        enableWordLift = true,
        maxLiftPx = with(density) { -3.5.dp.toPx() },
        maxScale = 1.045f,
        verticalClipPadPx = verticalPadPx, // protects Indic matras, ascenders, glow halos
    )
}
```
2. Build `WeftSweepSegments(startChars, endChars, startMs, endMs, emphasis)` once per lyric line (or `WeftSweepSegments.wholeLine(text.length, lineStartMs, lineEndMs)` for unsyllabled lines). Chronological `startMs` is required.
3. Capture `TextLayoutResult` from a laid-out paragraph (once per font/width change) and attach `Modifier.weftTextSweep`:
```kotlin
val playheadExtractor = remember {
    WeftPlayheadExtractor { _, ints, out ->
        val posMs = (ints.get(0).toLong() and 0xFFFF_FFFFL) or (ints.get(1).toLong() shl 32)
        val flags = ints.get(5)
        val speed = Float.fromBits(ints.get(4))
        out.positionMs = posMs
        out.playbackRate = if (WeftPlayheadLayout.isPlaying(flags)) speed else 0f
    }
}

Spacer(
    modifier = Modifier
        .size(
            width = with(density) { layoutResult.size.width.toDp() },
            height = with(density) { layoutResult.size.height.toDp() },
        )
        .weftTextSweep(
            hub = playheadHub, // attaches row to the single hub (0 extra hazard pins)
            layoutResult = layoutResult,
            segments = rowSegments,
            style = sweepStyle,
            extractPlayhead = playheadExtractor,
        )
)
```
4. For an isolated single-row marquee (`AppleMusicLyricStrip`) without a hub, use the standalone overload `Modifier.weftTextSweep(reader = standaloneReader, layoutResult = ..., segments = ..., style = ..., idlePolicy = WeftIdlePolicy.AutoPark(12, playheadChannel), extractPlayhead = playheadExtractor)` and dispose `standaloneReader` in `DisposableEffect`.

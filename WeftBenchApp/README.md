# WeftBenchApp

Temporary standalone A/B profiling app comparing standard Jetpack Compose (`StateFlow` + `collectAsState()`) against Weft (`weftDrawWords`, `weftDraw`, and `WeftFanoutBroadcaster`/`WeftFanoutReader`) using the exact same producer math and `Canvas` draw workload.

Consumes `../android` via Gradle composite build (`includeBuild("../android")`), keeping the core library modules clean.

## Build & Install

```sh
./gradlew :app:assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

## Automated `adb` Profiling Sweep

```sh
./profile_adb.sh --hz 240 --floats 256 --duration 12 --gc-noise true
```

## Manual `adb` Controls

Launch any mode directly:

```sh
adb shell am start -W -S -n dev.weft.bench/.MainActivity \
  --es mode split --ei hz 120 --ei payload_floats 256 --ez gc_noise false
```

Switch modes live without restarting:

```sh
adb shell am broadcast -a dev.weft.bench.CONFIG \
  --es mode weft_words --ei hz 240 --ei payload_floats 512 --ez gc_noise true
```

Valid `mode` values: `split`, `baseline`, `baseline_tree`, `weft_words`, `weft_layer`, `weft_buf`, `weft_fanout`.

- `baseline_tree`: 64 spectrum `Box`es + 32 moving particle `Box`es + peak `Text` driven by `StateFlow` in composition (recomposition + layout + draw).
- `weft_layer`: Same 64 `Box`es + 32 particle `Box`es laid out once and driven strictly in `graphicsLayer` + `weftDrawWords` (0 recompositions, 0 layout passes).

## Perfetto Trace Sections

The release manifest sets `<profileable android:shell="true" />` and emits `android.os.Trace` slices for `Baseline::publish`, `Baseline::draw`, `WeftTriad::publish`, `WeftWords::draw`, `WeftBuf::draw`, `WeftFanout::publish`, and `WeftFanout::draw`.

# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added
- Added C11 `weft_bench` (`make bench`) for `weft_publish()`/`weft_r_claim()` p50/p99/p99.9 latency and throughput.
- Added `SampleFrameAllocTest` in `android/sample-app/` verifying zero-allocation hot-loop frames and `< 1 ms` p99 frame step latency.

### Changed
- Pruned unused Kotlin/Compose sprawl from `android/weft-core/` and `android/weft-compose/` (`BlendQ12`, `Governor`, `Recycler`, `RenderQos`, `Verified`, `GovernedFanoutConsumer`, `WeftGovernedDraw`).
- Reset repository scope to the C11 Triad Protocol kernel (`core/c/`) and Android NDK/Compose bindings (`android/`).
- Replaced 14 legacy CI workflows with a single `.github/workflows/ci.yml` running `gcc`/`clang` C11 tests, ASan/UBSan, TSan, and Android Gradle/NDK builds.
- Established `docs/` structure (`systems/`, `adr/`, `rfc/`, `playbooks/`) with `scripts/verify_docs.py` integrity checks.

### Removed
- Removed unrelated language ports, web/marketing site, tensor/cluster/compiler prototypes, synthetic benchmark suites, and legacy directive/report archives.

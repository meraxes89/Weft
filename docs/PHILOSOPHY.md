# Weft Philosophy

Weft exists to solve one problem cleanly: moving high-frequency continuous state
(audio waveforms, FFT bins, kinetic physics, scroll offsets) from a producer
thread into a UI draw loop at 60–120 FPS without GC pauses, locks, or
framework recomposition overhead.

## Four Laws

1. **The reader is always right; the writer is never blocked.**
   `publish()` and `claim()` complete in `O(1)` wait-free steps with no locks,
   no spin loops, and no back-pressure. Intermediate frames may be dropped
   silently (latest-wins); the reader always receives a complete, untorn buffer.

2. **Zero is a contract, not a goal.**
   Zero allocations per frame. Zero locks on the hot path. Zero torn reads.
   Assertions and sanitizer gates fail the build when this stops being true.

3. **Mechanism, not policy.**
   Weft owns the channel: the 3-buffer exchange, the fan-out ring, and the JNI
   bridge. It has no opinions about layout, themes, scene graphs, or state
   management. Never grow layout, networking, compilers, or unrelated domains
   inside this repository.

4. **Honesty and reproducibility.**
   Every capability claim ships with its exact boundary and reproducible test.
   Unverified numbers are never stated as fact. If something is not tested on
   target hardware, label it as unverified on device.

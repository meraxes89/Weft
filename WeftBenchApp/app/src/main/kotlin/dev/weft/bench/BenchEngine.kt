package dev.weft.bench

import android.content.Intent
import android.os.Debug
import android.os.Trace
import android.util.Log
import dev.weft.PubResult
import dev.weft.Steward
import dev.weft.Weft
import dev.weft.WeftFanoutBroadcaster
import dev.weft.WeftFanoutReader
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

enum class BenchMode(val cliName: String) {
    SPLIT("split"),
    BASELINE("baseline"),
    WEFT_WORDS("weft_words"),
    WEFT_BUF("weft_buf"),
    WEFT_FANOUT("weft_fanout");

    companion object {
        fun fromString(raw: String?): BenchMode =
            entries.firstOrNull { it.cliName.equals(raw, ignoreCase = true) } ?: SPLIT
    }
}

data class BenchConfig(
    val mode: BenchMode = BenchMode.SPLIT,
    val hz: Int = 120,
    val payloadFloats: Int = 256,
    val readers: Int = 1,
    val gcNoise: Boolean = false,
    val durationSec: Int = 0
) {
    companion object {
        fun fromIntent(intent: Intent?): BenchConfig {
            if (intent == null) return BenchConfig()
            return BenchConfig(
                mode = BenchMode.fromString(intent.getStringExtra("mode")),
                hz = intent.getIntExtra("hz", 120).coerceIn(15, 2000),
                payloadFloats = intent.getIntExtra("payload_floats", 256).coerceIn(16, 4096),
                readers = intent.getIntExtra("readers", 1).coerceIn(1, 8),
                gcNoise = intent.getBooleanExtra("gc_noise", false),
                durationSec = intent.getIntExtra("duration_sec", 0).coerceIn(0, 600)
            )
        }
    }
}

class BenchCounters {
    val baselineRecomps = AtomicLong(0)
    val baselineDraws = AtomicLong(0)
    val weftRecomps = AtomicLong(0)
    val weftDraws = AtomicLong(0)
    val publishes = AtomicLong(0)
    val fanoutDrops = AtomicLong(0)

    fun reset() {
        baselineRecomps.set(0)
        baselineDraws.set(0)
        weftRecomps.set(0)
        weftDraws.set(0)
        publishes.set(0)
        fanoutDrops.set(0)
    }
}

class BenchSession(
    val config: BenchConfig,
    val steward: Steward,
    val counters: BenchCounters = BenchCounters()
) {
    val payloadBytes: Int = config.payloadFloats * 4

    // Baseline reactive channel
    private val _baselineFlow = MutableStateFlow(FloatArray(config.payloadFloats))
    val baselineFlow: StateFlow<FloatArray> = _baselineFlow

    // Weft Triad channel (native C11 backed when libweft_core.so is loaded)
    val weft: Weft = steward.weftSized(payloadBytes)

    // Weft Fan-out ring channel
    val fanoutBroadcaster: WeftFanoutBroadcaster = WeftFanoutBroadcaster(
        payloadBytes = payloadBytes,
        slotCount = 8
    )
    val fanoutUiReader: WeftFanoutReader = fanoutBroadcaster.createReader()

    private val running = AtomicBoolean(false)
    private var producerThread: Thread? = null
    private var gcThread: Thread? = null
    private val extraReaders = mutableListOf<Thread>()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        counters.reset()

        val gcCountStart = runtimeStatLong("art.gc.gc-count")
        val blockingGcStart = runtimeStatLong("art.gc.blocking-gc-count")
        val bytesAllocStart = runtimeStatLong("art.gc.bytes-allocated")
        val startNs = System.nanoTime()

        // Optional background GC pressure thread
        if (config.gcNoise) {
            gcThread = Thread({
                var sink = 0
                while (running.get()) {
                    val garbage = ByteArray(64 * 1024)
                    sink = sink xor garbage[0].toInt()
                    try {
                        Thread.sleep(5)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                if (sink == Int.MIN_VALUE) Log.v("WeftBench", "sink=$sink")
            }, "weft-bench-gc-noise").apply {
                isDaemon = true
                start()
            }
        }

        // Extra concurrent Fanout readers if requested (readers > 1)
        if (config.mode == BenchMode.WEFT_FANOUT && config.readers > 1) {
            repeat(config.readers - 1) { idx ->
                val bgReader = fanoutBroadcaster.createReader()
                val t = Thread({
                    while (running.get()) {
                        val c = bgReader.claim()
                        counters.fanoutDrops.addAndGet(c.dropped)
                        try {
                            Thread.sleep(4)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }, "weft-fanout-bg-$idx").apply {
                    isDaemon = true
                    start()
                }
                extraReaders += t
            }
        }

        // Deterministic producer thread
        producerThread = Thread({
            val periodNs = 1_000_000_000L / config.hz.toLong()
            val n = config.payloadFloats
            val scratchFloats = FloatArray(n)
            val scratchInts = IntArray(n)
            var seq = 1
            var nextTickNs = System.nanoTime()

            val useBaseline = config.mode == BenchMode.BASELINE || config.mode == BenchMode.SPLIT
            val useTriad = config.mode == BenchMode.WEFT_WORDS ||
                config.mode == BenchMode.WEFT_BUF ||
                config.mode == BenchMode.SPLIT
            val useFanout = config.mode == BenchMode.WEFT_FANOUT

            while (running.get()) {
                val tPhase = seq * 0.045f
                for (i in 0 until n) {
                    val v = (0.5f + 0.45f * sin(tPhase + i * (2f * PI.toFloat() / n)) *
                        cos(tPhase * 0.37f + i * 0.1f))
                    scratchFloats[i] = v
                    scratchInts[i] = java.lang.Float.floatToRawIntBits(v)
                }

                if (useBaseline) {
                    Trace.beginSection("Baseline::publish")
                    // Copy-on-publish to trigger StateFlow emission + Compose recomposition
                    _baselineFlow.value = scratchFloats.copyOf()
                    Trace.endSection()
                }

                if (useTriad) {
                    Trace.beginSection("WeftTriad::publish")
                    val wBuf = weft.wBegin()
                    for (i in 0 until n) {
                        wBuf.putInt(i * 4, scratchInts[i])
                    }
                    val res = weft.publish(seq = seq, payloadLen = payloadBytes)
                    Trace.endSection()
                    if (res == PubResult.DROPPED_REVOKED) break
                }

                if (useFanout) {
                    Trace.beginSection("WeftFanout::publish")
                    fanoutBroadcaster.begin()
                    fanoutBroadcaster.fill(scratchInts, n)
                    fanoutBroadcaster.publish()
                    Trace.endSection()
                }

                counters.publishes.incrementAndGet()
                seq++

                if (config.durationSec > 0 &&
                    (System.nanoTime() - startNs) >= config.durationSec * 1_000_000_000L
                ) {
                    emitSummary(gcCountStart, blockingGcStart, bytesAllocStart, startNs)
                    running.set(false)
                    break
                }

                nextTickNs += periodNs
                val remNs = nextTickNs - System.nanoTime()
                if (remNs > 1_000_000L) {
                    try {
                        Thread.sleep(remNs / 1_000_000L, (remNs % 1_000_000L).toInt())
                    } catch (_: InterruptedException) {
                        break
                    }
                } else if (remNs < -periodNs * 4) {
                    nextTickNs = System.nanoTime()
                }
            }
        }, "weft-bench-producer").apply {
            priority = (Thread.NORM_PRIORITY + 2).coerceAtMost(Thread.MAX_PRIORITY)
            isDaemon = true
            start()
        }
    }

    private fun emitSummary(
        gcCountStart: Long,
        blockingGcStart: Long,
        bytesAllocStart: Long,
        startNs: Long
    ) {
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        val gcCount = (runtimeStatLong("art.gc.gc-count") - gcCountStart).coerceAtLeast(0L)
        val blockingGc = (runtimeStatLong("art.gc.blocking-gc-count") - blockingGcStart).coerceAtLeast(0L)
        val bytesAlloc = (runtimeStatLong("art.gc.bytes-allocated") - bytesAllocStart).coerceAtLeast(0L)
        val json = buildString {
            append("{")
            append("\"mode\":\"${config.mode.cliName}\",")
            append("\"hz\":${config.hz},")
            append("\"payload_floats\":${config.payloadFloats},")
            append("\"readers\":${config.readers},")
            append("\"gc_noise\":${config.gcNoise},")
            append("\"elapsed_ms\":$elapsedMs,")
            append("\"native_backed\":${weft.isNativeBacked},")
            append("\"publishes\":${counters.publishes.get()},")
            append("\"baseline_recomps\":${counters.baselineRecomps.get()},")
            append("\"baseline_draws\":${counters.baselineDraws.get()},")
            append("\"weft_recomps\":${counters.weftRecomps.get()},")
            append("\"weft_draws\":${counters.weftDraws.get()},")
            append("\"gc_count\":$gcCount,")
            append("\"blocking_gc\":$blockingGc,")
            append("\"bytes_allocated\":$bytesAlloc")
            append("}")
        }
        Log.i("WeftBench", "RESULT $json")
    }

    fun stop() {
        running.set(false)
        producerThread?.interrupt()
        gcThread?.interrupt()
        extraReaders.forEach { it.interrupt() }
        extraReaders.clear()
        fanoutUiReader.close()
        fanoutBroadcaster.close()
        steward.release(weft)
    }

    private fun runtimeStatLong(key: String): Long =
        Debug.getRuntimeStat(key)?.toLongOrNull() ?: 0L
}

package dev.weft.bench

import android.content.Intent
import android.os.Debug
import android.os.Trace
import android.util.Log
import dev.weft.FreshnessRing
import dev.weft.PubResult
import dev.weft.Steward
import dev.weft.Weft
import dev.weft.WeftFanoutBroadcaster
import dev.weft.WeftFanoutReader
import dev.weft.WeftHazardFanout
import dev.weft.WeftHazardReader
import dev.weft.WeftNativeHist
import dev.weft.WeftNativeSys
import dev.weft.WeftTriadSlotChannel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

enum class BenchMode(val cliName: String) {
    SPLIT("split"),
    BASELINE("baseline"),
    BASELINE_TREE("baseline_tree"),
    WEFT_WORDS("weft_words"),
    WEFT_LAYER("weft_layer"),
    WEFT_BUF("weft_buf"),
    WEFT_FANOUT("weft_fanout");

    companion object {
        fun fromString(raw: String?): BenchMode =
            entries.firstOrNull { it.cliName.equals(raw, ignoreCase = true) } ?: SPLIT
    }
}

data class BenchConfig(
    val mode: BenchMode = BenchMode.SPLIT,
    val hz: Int = 240,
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
                hz = intent.getIntExtra("hz", 240).coerceIn(15, 2000),
                payloadFloats = intent.getIntExtra("payload_floats", 256).coerceIn(16, 16384),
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
    val gcCount = AtomicLong(0)
    val blockingGc = AtomicLong(0)
    val bytesAllocated = AtomicLong(0)
    val gcNoiseAllocs = AtomicLong(0)
    val rssDeltaKb = AtomicLong(0)
    val thermalStatusMax = AtomicLong(0)
    val done = AtomicBoolean(false)

    fun reset() {
        baselineRecomps.set(0)
        baselineDraws.set(0)
        weftRecomps.set(0)
        weftDraws.set(0)
        publishes.set(0)
        fanoutDrops.set(0)
        gcCount.set(0)
        blockingGc.set(0)
        bytesAllocated.set(0)
        gcNoiseAllocs.set(0)
        rssDeltaKb.set(0)
        thermalStatusMax.set(0)
        done.set(false)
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
    val triadSlotChannel: WeftTriadSlotChannel? =
        if (WeftNativeSys.isNativeLoaded && weft.isNativeBacked) WeftTriadSlotChannel(weft) else null

    // Wait-Free Hazard-Pin Fanout (8 slots, up to 6 zero-copy readers)
    val hpFanout: WeftHazardFanout? =
        if (WeftNativeSys.isNativeLoaded) WeftHazardFanout(payloadBytes) else null
    val hpUiReader: WeftHazardReader? = hpFanout?.attachReader()

    // Legacy RFC 0004 Fan-out ring channel (kept for fallback if native not loaded)
    val fanoutBroadcaster: WeftFanoutBroadcaster = WeftFanoutBroadcaster(
        payloadBytes = payloadBytes,
        slotCount = 8
    )
    val fanoutUiReader: WeftFanoutReader = fanoutBroadcaster.createReader()

    val freshnessRing = FreshnessRing()
    val prodToClaimHist = WeftNativeHist()
    val prodToLatchHist = WeftNativeHist()
    val frameTimeHist = WeftNativeHist()
    val animDurHist = WeftNativeHist()
    val drawDurHist = WeftNativeHist()
    val syncDurHist = WeftNativeHist()
    val gpuCmdDurHist = WeftNativeHist()
    @Volatile var activeDisplayModeId: Int = -1
    @Volatile var activeDisplayHz: Float = 0f
    @Volatile var resultFile: java.io.File? = null
    private val frameMatchOut = LongArray(2)
    private var rssStartBytes = -1L
    private var kernelMicroBench = LongArray(6)

    private val running = AtomicBoolean(false)
    private var producerThread: Thread? = null
    private var gcThread: Thread? = null
    private val extraReaders = mutableListOf<Thread>()
    private val extraHpReaders = mutableListOf<WeftHazardReader>()

    private var gcCountStart = 0L
    private var blockingGcStart = 0L
    private var bytesAllocStart = 0L
    private var startNs = 0L

    fun start() {
        if (!running.compareAndSet(false, true)) return
        counters.reset()

        gcCountStart = runtimeStatLong("art.gc.gc-count")
        blockingGcStart = runtimeStatLong("art.gc.blocking-gc-count")
        bytesAllocStart = runtimeStatLong("art.gc.bytes-allocated")
        rssStartBytes = WeftNativeSys.vmRssBytes()
        freshnessRing.reset()
        WeftNativeSys.allocAuditReset(true)
        startNs = System.nanoTime()

        // Optional background GC pressure thread
        if (config.gcNoise) {
            gcThread = Thread({
                var sink = 0
                while (running.get()) {
                    val garbage = ByteArray(128 * 1024)
                    counters.gcNoiseAllocs.incrementAndGet()
                    sink = sink xor garbage[0].toInt()
                    try {
                        Thread.sleep(4)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                if (sink == Int.MIN_VALUE) Log.v("WeftBench", "sink=$sink")
            }, "weft-gc-noise").apply {
                isDaemon = true
                start()
            }
        }

        // Extra concurrent Fanout readers if requested (readers > 1)
        if (config.mode == BenchMode.WEFT_FANOUT && config.readers > 1) {
            val hp = hpFanout
            if (hp != null) {
                val bgCount = (config.readers - 1).coerceAtMost(5)
                repeat(bgCount) { idx ->
                    val bgReader = hp.attachReader()
                    extraHpReaders += bgReader
                    val t = Thread({
                        WeftNativeSys.setTimerSlackNs(1L)
                        var held = -1
                        while (running.get()) {
                            val claimed = bgReader.claimNext(held)
                            if (claimed >= 0) held = claimed
                            try {
                                Thread.sleep(4)
                            } catch (_: InterruptedException) {
                                break
                            }
                        }
                        if (held >= 0) bgReader.releaseSlot(held)
                    }, "weft-reader-$idx").apply {
                        isDaemon = true
                        start()
                    }
                    extraReaders += t
                }
            } else {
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
                        bgReader.close()
                    }, "weft-reader-$idx").apply {
                        isDaemon = true
                        start()
                    }
                    extraReaders += t
                }
            }
        }

        // Deterministic producer thread
        producerThread = Thread({
            WeftNativeSys.setTimerSlackNs(1L)
            val periodNs = 1_000_000_000L / config.hz.toLong()
            val n = config.payloadFloats
            val useBaseline = config.mode == BenchMode.BASELINE ||
                config.mode == BenchMode.BASELINE_TREE ||
                config.mode == BenchMode.SPLIT
            val scratchFloats = if (useBaseline || triadSlotChannel == null) FloatArray(n) else null
            val scratchInts = if (hpFanout == null && config.mode == BenchMode.WEFT_FANOUT) IntArray(n) else null
            var seq = 1
            var nextTickNs = WeftNativeSys.monoNs()

            val useTriad = config.mode == BenchMode.WEFT_WORDS ||
                config.mode == BenchMode.WEFT_LAYER ||
                config.mode == BenchMode.WEFT_BUF ||
                config.mode == BenchMode.SPLIT
            val useFanout = config.mode == BenchMode.WEFT_FANOUT

            var triadSlot = triadSlotChannel?.currentWriteSlot() ?: 0
            var hpSlot = hpFanout?.currentWriteSlot() ?: 0

            while (running.get()) {
                val tPhase = seq * 0.045f
                val triadBuf: IntBuffer? = if (useTriad && triadSlotChannel != null) {
                    triadSlotChannel.writeIntView(triadSlot)
                } else null
                val hpBuf: IntBuffer? = if (useFanout && hpFanout != null) {
                    hpFanout.writeIntView(hpSlot)
                } else null

                for (i in 0 until n) {
                    val v = (0.5f + 0.45f * sin(tPhase + i * (2f * PI.toFloat() / n)) *
                        cos(tPhase * 0.37f + i * 0.1f))
                    val bits = java.lang.Float.floatToRawIntBits(v)
                    if (scratchFloats != null) scratchFloats[i] = v
                    if (scratchInts != null) scratchInts[i] = bits
                    triadBuf?.put(i, bits)
                    hpBuf?.put(i, bits)
                }

                if (useBaseline && scratchFloats != null) {
                    Trace.beginSection("Baseline::publish")
                    _baselineFlow.value = scratchFloats.copyOf()
                    Trace.endSection()
                }

                if (useTriad) {
                    Trace.beginSection("WeftTriad::publish")
                    if (triadSlotChannel != null) {
                        triadSlot = triadSlotChannel.publishAndNext(seq, payloadBytes, WeftNativeSys.monoNs())
                    } else {
                        val wBuf = weft.wBegin()
                        if (scratchFloats != null) {
                            for (i in 0 until n) {
                                wBuf.putInt(i * 4, java.lang.Float.floatToRawIntBits(scratchFloats[i]))
                            }
                        }
                        val res = weft.publish(seq = seq, payloadLen = payloadBytes)
                        if (res == PubResult.DROPPED_REVOKED) {
                            Trace.endSection()
                            break
                        }
                    }
                    Trace.endSection()
                }

                if (useFanout) {
                    Trace.beginSection("WeftFanout::publish")
                    if (hpFanout != null) {
                        hpSlot = hpFanout.publishAndNext(WeftNativeSys.monoNs(), payloadBytes)
                    } else if (scratchInts != null) {
                        fanoutBroadcaster.begin()
                        fanoutBroadcaster.fill(scratchInts, n)
                        fanoutBroadcaster.publish()
                    }
                    Trace.endSection()
                }

                val p = counters.publishes.incrementAndGet()
                if (p % 25L == 0L) {
                    snapshotRuntimeStats()
                }
                seq++

                if (config.durationSec > 0 &&
                    (System.nanoTime() - startNs) >= config.durationSec * 1_000_000_000L
                ) {
                    snapshotRuntimeStats()
                    kernelMicroBench = WeftNativeSys.runKernelMicroBench(payloadBytes, 4096)
                    emitSummary()
                    counters.done.set(true)
                    running.set(false)
                    break
                }

                nextTickNs += periodNs
                val nowNs = WeftNativeSys.monoNs()
                val remNs = nextTickNs - nowNs
                if (remNs > 50_000L) {
                    if (WeftNativeSys.isNativeLoaded) {
                        WeftNativeSys.sleepAbsNs(nextTickNs)
                    } else if (remNs > 1_000_000L) {
                        try {
                            Thread.sleep(remNs / 1_000_000L, (remNs % 1_000_000L).toInt())
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                } else if (remNs < -periodNs * 4) {
                    nextTickNs = nowNs
                }
            }
        }, "weft-producer").apply {
            priority = (Thread.NORM_PRIORITY + 2).coerceAtMost(Thread.MAX_PRIORITY)
            isDaemon = true
            start()
        }
    }

    fun onFrameMetrics(
        vsyncTs: Long,
        totalDurNs: Long,
        animDurNs: Long = -1L,
        drawDurNs: Long = -1L,
        syncDurNs: Long = -1L,
        gpuCmdDurNs: Long = -1L
    ) {
        if (counters.done.get()) return
        frameTimeHist.recordNs(totalDurNs)
        if (animDurNs >= 0L) animDurHist.recordNs(animDurNs)
        if (drawDurNs >= 0L) drawDurHist.recordNs(drawDurNs)
        if (syncDurNs >= 0L) syncDurHist.recordNs(syncDurNs)
        if (gpuCmdDurNs >= 0L) gpuCmdDurHist.recordNs(gpuCmdDurNs)
        if (freshnessRing.matchRecent(vsyncTs, frameMatchOut)) {
            val prodTs = frameMatchOut[0]
            val claimMono = frameMatchOut[1]
            if (prodTs > 0L) {
                if (claimMono >= prodTs) prodToClaimHist.recordNs(claimMono - prodTs)
                val latchNs = vsyncTs + totalDurNs
                if (latchNs >= prodTs) prodToLatchHist.recordNs(latchNs - prodTs)
            }
        }
    }

    fun snapshotRuntimeStats() {
        if (counters.done.get()) return
        counters.gcCount.set((runtimeStatLong("art.gc.gc-count") - gcCountStart).coerceAtLeast(0L))
        counters.blockingGc.set((runtimeStatLong("art.gc.blocking-gc-count") - blockingGcStart).coerceAtLeast(0L))
        counters.bytesAllocated.set((runtimeStatLong("art.gc.bytes-allocated") - bytesAllocStart).coerceAtLeast(0L))
        val rssNow = WeftNativeSys.vmRssBytes()
        if (rssStartBytes > 0L && rssNow > 0L) {
            counters.rssDeltaKb.set((rssNow - rssStartBytes) / 1024L)
        }
    }

    private fun emitSummary() {
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        val auditHotCount = WeftNativeSys.allocAuditHotCount()
        val auditHotBytes = WeftNativeSys.allocAuditHotBytes()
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
            append("\"gc_count\":${counters.gcCount.get()},")
            append("\"blocking_gc\":${counters.blockingGc.get()},")
            append("\"bytes_allocated\":${counters.bytesAllocated.get()},")
            append("\"gc_noise_allocs\":${counters.gcNoiseAllocs.get()},")
            append("\"rss_delta_kb\":${counters.rssDeltaKb.get()},")
            append("\"fresh_claim_p99_ns\":${prodToClaimHist.percentileNs(99.0)},")
            append("\"fresh_latch_p99_ns\":${prodToLatchHist.percentileNs(99.0)},")
            append("\"fm_p50_ns\":${frameTimeHist.percentileNs(50.0)},")
            append("\"fm_p99_ns\":${frameTimeHist.percentileNs(99.0)},")
            append("\"fm_p999_ns\":${frameTimeHist.percentileNs(99.9)},")
            append("\"fm_anim_p50_ns\":${animDurHist.percentileNs(50.0)},")
            append("\"fm_anim_p99_ns\":${animDurHist.percentileNs(99.0)},")
            append("\"fm_draw_p50_ns\":${drawDurHist.percentileNs(50.0)},")
            append("\"fm_draw_p99_ns\":${drawDurHist.percentileNs(99.0)},")
            append("\"fm_sync_p99_ns\":${syncDurHist.percentileNs(99.0)},")
            append("\"fm_gpu_cmd_p50_ns\":${gpuCmdDurHist.percentileNs(50.0)},")
            append("\"fm_gpu_cmd_p99_ns\":${gpuCmdDurHist.percentileNs(99.0)},")
            append("\"display_mode_id\":$activeDisplayModeId,")
            append("\"display_hz\":${"%.2f".format(java.util.Locale.US, activeDisplayHz)},")
            append("\"kernel_pub_p99_ns\":${kernelMicroBench[1]},")
            append("\"kernel_claim_p99_ns\":${kernelMicroBench[3]},")
            append("\"kernel_hp_p99_ns\":${kernelMicroBench[5]},")
            append("\"alloc_audit_hot_count\":$auditHotCount,")
            append("\"alloc_audit_hot_bytes\":$auditHotBytes")
            append("}")
        }
        resultFile?.let { file ->
            try {
                file.parentFile?.mkdirs()
                file.writeText(json)
            } catch (_: Throwable) {
            }
        }
        Log.i("WeftBench", "RESULT $json")
    }

    fun stop() {
        running.set(false)
        producerThread?.interrupt()
        gcThread?.interrupt()
        extraReaders.forEach { it.interrupt() }
        extraReaders.clear()
        extraHpReaders.forEach { it.close() }
        extraHpReaders.clear()
        hpUiReader?.close()
        hpFanout?.close()
        prodToClaimHist.close()
        prodToLatchHist.close()
        frameTimeHist.close()
        fanoutUiReader.close()
        fanoutBroadcaster.close()
        steward.release(weft)
    }

    private fun runtimeStatLong(key: String): Long =
        Debug.getRuntimeStat(key)?.toLongOrNull() ?: 0L
}

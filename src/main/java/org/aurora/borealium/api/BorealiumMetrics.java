package org.aurora.borealium.api;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lock-free frame and lifetime telemetry counters shared between optimization tracks and F3/profiler HUD.
 *
 * <p>Uses explicit 128-byte Apple Silicon L1/L2 cache-line padding ({@code long p0..p15}) both
 * between metric groups and inside individual atomic counter subclasses so ZGC compaction and
 * {@code -XX:+UseCompactObjectHeaders} can never co-locate render-thread counters with
 * cross-P-cluster ChunkBuilder worker atomics on the same 128-byte cache line.</p>
 */
public final class BorealiumMetrics {
    public static final BorealiumMetrics INSTANCE = new BorealiumMetrics();

    /**
     * 128-byte-padded {@link AtomicInteger} ensuring >= 144-byte object footprint so two counters
     * never share an Apple M4 128-byte cache line even after ZGC relocation.
     */
    private static final class PaddedAtomicInteger extends AtomicInteger {
        @SuppressWarnings("unused")
        private long p0, p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, p15;
    }

    /**
     * 128-byte-padded {@link AtomicLong} ensuring >= 144-byte object footprint so two counters
     * never share an Apple M4 128-byte cache line even after ZGC relocation.
     */
    private static final class PaddedAtomicLong extends AtomicLong {
        @SuppressWarnings("unused")
        private long p0, p1, p2, p3, p4, p5, p6, p7, p8, p9, p10, p11, p12, p13, p14, p15;
    }

    // ---- Cache Line 0: Read-mostly hardware / state metadata ----
    private volatile String activeGpuName = "detecting";
    private volatile String activeSocName = "unknown";
    private volatile int pCoreCount = 0;
    private volatile int eCoreCount = 0;
    private volatile boolean nativeLoaded = false;
    private volatile boolean irisShaderPackActive = false;

    @SuppressWarnings("unused")
    private long metaPad0, metaPad1, metaPad2, metaPad3, metaPad4, metaPad5, metaPad6, metaPad7,
                 metaPad8, metaPad9, metaPad10, metaPad11, metaPad12, metaPad13, metaPad14, metaPad15;

    // ---- Render-thread single-writer counters (each isolated from worker lines) ----
    public final AtomicInteger sectionsSubmitted = new PaddedAtomicInteger();
    public final AtomicInteger sectionsFrustumCulled = new PaddedAtomicInteger();
    public final AtomicInteger sectionsHiZCulled = new PaddedAtomicInteger();
    public final AtomicInteger sectionsDrawn = new PaddedAtomicInteger();
    public final AtomicInteger indirectDrawsBefore = new PaddedAtomicInteger();
    public final AtomicInteger indirectDrawsAfter = new PaddedAtomicInteger();
    public final AtomicInteger entitiesCulled = new PaddedAtomicInteger();
    public final AtomicInteger particlesCulled = new PaddedAtomicInteger();
    public final AtomicLong lastCullTimeNs = new PaddedAtomicLong();
    public final AtomicLong lastHiZTimeNs = new PaddedAtomicLong();
    public final AtomicLong lastDrawPrepTimeNs = new PaddedAtomicLong();
    public final AtomicLong lastEntityOptTimeNs = new PaddedAtomicLong();

    @SuppressWarnings("unused")
    private long renderPad0, renderPad1, renderPad2, renderPad3, renderPad4, renderPad5, renderPad6, renderPad7,
                 renderPad8, renderPad9, renderPad10, renderPad11, renderPad12, renderPad13, renderPad14, renderPad15;

    // ---- Multi-writer worker-contended counters (each isolated on its own 128-byte line) ----
    public final AtomicLong quadsBefore = new PaddedAtomicLong();
    public final AtomicLong quadsAfter = new PaddedAtomicLong();
    public final AtomicLong quadsMerged = new PaddedAtomicLong();
    public final AtomicLong quadsDegenerateCulled = new PaddedAtomicLong();
    public final AtomicLong stagingBytesSaved = new PaddedAtomicLong();
    public final AtomicLong stagingCopiesCoalesced = new PaddedAtomicLong();

    @SuppressWarnings("unused")
    private long tailPad0, tailPad1, tailPad2, tailPad3, tailPad4, tailPad5, tailPad6, tailPad7,
                 tailPad8, tailPad9, tailPad10, tailPad11, tailPad12, tailPad13, tailPad14, tailPad15;

    private BorealiumMetrics() {}

    public void beginFrame() {
        sectionsSubmitted.setOpaque(0);
        sectionsFrustumCulled.setOpaque(0);
        sectionsHiZCulled.setOpaque(0);
        sectionsDrawn.setOpaque(0);
        indirectDrawsBefore.setOpaque(0);
        indirectDrawsAfter.setOpaque(0);
        entitiesCulled.setOpaque(0);
        particlesCulled.setOpaque(0);
    }

    public String activeGpuName() { return activeGpuName; }
    public void setActiveGpuName(String name) { if (name != null) activeGpuName = name; }
    public String activeSocName() { return activeSocName; }
    public void setActiveSocName(String name) { if (name != null) activeSocName = name; }
    public int pCoreCount() { return pCoreCount; }
    public int eCoreCount() { return eCoreCount; }
    public void setCoreCounts(int p, int e) { pCoreCount = p; eCoreCount = e; }
    public boolean nativeLoaded() { return nativeLoaded; }
    public void setNativeLoaded(boolean loaded) { nativeLoaded = loaded; }
    public boolean irisShaderPackActive() { return irisShaderPackActive; }
    public void setIrisShaderPackActive(boolean active) { irisShaderPackActive = active; }
}

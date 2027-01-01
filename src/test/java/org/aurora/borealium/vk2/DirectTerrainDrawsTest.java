package org.aurora.borealium.vk2;

import org.aurora.borealium.api.BorealiumConfigView;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.ffm.NativeFfmBridge;
import org.aurora.borealium.renderopt.RegionTableConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit and native-FFM integration tests for Wave 6B Cause #1: direct indexed terrain draws
 * ({@link DirectTerrainDraws} + {@link NativeCommandStreamEncoder#OP_DRAW_INDEXED_BATCH}).
 */
final class DirectTerrainDrawsTest {

    record DrawIndexedCall(long cb, int indexCount, int instanceCount, int firstIndex, int vertexOffset, int firstInstance) {
    }

    record MultiDrawEntry(int firstIndex, int indexCount, int vertexOffset) {
    }

    record DrawMultiIndexedCall(long cb, int instanceCount, int firstInstance, List<MultiDrawEntry> draws) {
    }

    static final class DrawMultiIndexedRecorder implements AutoCloseable {
        final Arena arena = Arena.ofConfined();
        final List<DrawMultiIndexedCall> calls = new ArrayList<>();
        final List<String> eventOrder;
        final long pfnDrawMultiIndexedExt;

        DrawMultiIndexedRecorder(List<String> eventOrder) throws Throwable {
            this.eventOrder = eventOrder;
            MethodHandle target = MethodHandles.lookup().findVirtual(
                    DrawMultiIndexedRecorder.class,
                    "onDrawMultiIndexed",
                    MethodType.methodType(
                            void.class,
                            MemorySegment.class,
                            int.class,
                            MemorySegment.class,
                            int.class,
                            int.class,
                            int.class,
                            MemorySegment.class)
            ).bindTo(this);
            MemorySegment stub = Linker.nativeLinker().upcallStub(
                    target,
                    FunctionDescriptor.ofVoid(
                            ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS),
                    arena);
            this.pfnDrawMultiIndexedExt = stub.address();
        }

        @SuppressWarnings("unused")
        private void onDrawMultiIndexed(
                MemorySegment cb,
                int drawCount,
                MemorySegment pIndexInfo,
                int instanceCount,
                int firstInstance,
                int stride,
                MemorySegment pVertexOffset) {
            assertEquals(12, stride, "OP_DRAW_MULTI_INDEXED_EXT must pass tight 12-byte stride");
            assertEquals(0L, pVertexOffset.address(), "Terrain multi-draw must pass NULL pVertexOffset");
            MemorySegment infos = pIndexInfo.reinterpret(drawCount * 12L);
            List<MultiDrawEntry> list = new ArrayList<>(drawCount);
            for (int i = 0; i < drawCount; i++) {
                long off = i * 12L;
                list.add(new MultiDrawEntry(
                        infos.get(ValueLayout.JAVA_INT, off),
                        infos.get(ValueLayout.JAVA_INT, off + 4L),
                        infos.get(ValueLayout.JAVA_INT, off + 8L)));
            }
            calls.add(new DrawMultiIndexedCall(cb.address(), instanceCount, firstInstance, list));
            if (eventOrder != null) {
                eventOrder.add("MULTI:" + drawCount);
            }
        }

        @Override
        public void close() {
            arena.close();
        }
    }

    static final class DrawIndexedRecorder implements AutoCloseable {
        final Arena arena = Arena.ofConfined();
        final List<DrawIndexedCall> calls = new ArrayList<>();
        final List<String> eventOrder;
        final long pfnDrawIndexed;

        DrawIndexedRecorder() throws Throwable {
            this(null);
        }

        DrawIndexedRecorder(List<String> eventOrder) throws Throwable {
            this.eventOrder = eventOrder;
            MethodHandle target = MethodHandles.lookup().findVirtual(
                    DrawIndexedRecorder.class,
                    "onDrawIndexed",
                    MethodType.methodType(void.class, MemorySegment.class, int.class, int.class, int.class, int.class, int.class)
            ).bindTo(this);
            MemorySegment stub = Linker.nativeLinker().upcallStub(
                    target,
                    FunctionDescriptor.ofVoid(
                            ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT),
                    arena);
            this.pfnDrawIndexed = stub.address();
        }

        @SuppressWarnings("unused")
        private void onDrawIndexed(MemorySegment cb, int ic, int inst, int fi, int vo, int finst) {
            calls.add(new DrawIndexedCall(cb.address(), ic, inst, fi, vo, finst));
            if (eventOrder != null) {
                eventOrder.add("IDX:" + ic + ":" + inst + ":" + fi + ":" + vo + ":" + finst);
            }
        }

        @Override
        public void close() {
            arena.close();
        }
    }

    @BeforeEach
    void setUp() {
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
        TexelBufferViewCache.setSgvulkaniteLoadedForTest(false);
        DirectTerrainDraws.resetForTesting();
        RegionTableConfig.resetForTesting();
        BorealiumServices.setConfig(BorealiumConfigView.DEFAULT);
    }

    @AfterEach
    void tearDown() {
        RegionTableConfig.resetForTesting();
        DirectTerrainDraws.resetForTesting();
        TexelBufferViewCache.setSgvulkaniteLoadedForTest(false);
        VulkanFastPathConfig.resetDefaults();
        VulkanFastPathConfig.resetStats();
    }

    @Test
    void policyDefaultsToMode2OnlyAndRespectsExplicitFlag() {
        for (String unset : new String[] {null, "", "   "}) {
            assertTrue(DirectTerrainDraws.isConfigured(unset, true, true), "Mode 2 default ON");
            assertFalse(DirectTerrainDraws.isConfigured(unset, true, false), "Mode 1 default OFF");
            assertFalse(DirectTerrainDraws.isConfigured(unset, false, false), "Standalone default OFF");
        }
        assertFalse(DirectTerrainDraws.isConfigured("false", true, true), "Explicit false disables Mode 2 for A/B");
        assertTrue(DirectTerrainDraws.isConfigured("true", false, false), "Explicit true enables standalone");
        assertTrue(DirectTerrainDraws.isConfigured(" TRUE ", true, true));
        assertFalse(DirectTerrainDraws.isConfigured("true", true, false), "Mode 1 never enables direct draws");
        assertFalse(DirectTerrainDraws.isConfigured("yes", true, true), "Non-boolean values must not enable");
    }

    @Test
    void activeGateRespectsRuntimeToggleAndGpuDrivenController() {
        DirectTerrainDraws.setConfiguredForTesting(true);
        DirectTerrainDraws.setGpuDrivenOverrideForTesting(false);
        assertTrue(DirectTerrainDraws.isActive());

        // GPU-driven terrain active -> must yield cleanly
        DirectTerrainDraws.setGpuDrivenOverrideForTesting(true);
        assertFalse(DirectTerrainDraws.isActive());
        DirectTerrainDraws.setGpuDrivenOverrideForTesting(false);

        // Opt-in RegionTable UBO active -> must yield cleanly (default is false so DirectTerrainDraws stays ON)
        RegionTableConfig.setDeviceSupportedForTesting(true);
        assertTrue(DirectTerrainDraws.isActive());
        RegionTableConfig.setEnabledForTesting(true);
        assertFalse(DirectTerrainDraws.isActive());
        RegionTableConfig.resetForTesting();
        assertTrue(DirectTerrainDraws.isActive());

        // Live toggle off
        VulkanFastPathConfig.directTerrainDraws = false;
        assertFalse(DirectTerrainDraws.isActive());
        assertEquals("directDraws=off", DirectTerrainDraws.statusText());

        VulkanFastPathConfig.directTerrainDraws = true;
        DirectTerrainDraws.recordDirectBatch(24);
        DirectTerrainDraws.recordDirectBatch(16);
        assertEquals(2L, DirectTerrainDraws.batchesDirect());
        assertEquals(40L, DirectTerrainDraws.drawsDirect());
        assertEquals("directDraws=ON (40)", DirectTerrainDraws.statusText());
    }

    @Test
    void indirectBatchEmitsBitExactVkCmdDrawIndexedForSingleOddAndLargeBatches() throws Throwable {
        assertTrue(NativeFfmBridge.isVkCmdStreamAvailable(), "Native command stream must be loaded");

        final long fakeCb = 0x1122334455667788L;
        try (DrawIndexedRecorder rec = new DrawIndexedRecorder();
             NativeCommandStreamEncoder enc = NativeCommandStreamEncoder.createForTest(
                     NativeCommandStreamEncoder.DEFAULT_STREAM_CAPACITY_BYTES,
                     false,
                     true,
                     null,
                     0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L,
                     rec.pfnDrawIndexed,
                     0L, 0L, 0L, 0L, 0L, 0L)) {

            // 1. Empty batch is a clean no-op
            assertTrue(enc.encodeDrawIndexedBatchFromIndirectRaw(null, fakeCb, 0L, 0));
            assertEquals(0, enc.flush());
            assertTrue(rec.calls.isEmpty());

            // 2. Single draw (odd count, negative vertexOffset, non-zero firstInstance)
            long singleAddr = MemoryUtil.nmemAlloc(20L);
            try {
                putIndirect(singleAddr, 0, 36, 1, 12, -64, 3);
                assertTrue(enc.encodeDrawIndexedBatchFromIndirectRaw(null, fakeCb, singleAddr, 1));
                assertEquals(1, enc.flush());
                assertEquals(1, rec.calls.size());
                assertEquals(new DrawIndexedCall(fakeCb, 36, 1, 12, -64, 3), rec.calls.get(0));
            } finally {
                MemoryUtil.nmemFree(singleAddr);
            }

            // 3. >=16 draws (the Honeykrisp indirect-coalescer CDM trigger threshold!)
            rec.calls.clear();
            int count19 = 19;
            long batch19Addr = MemoryUtil.nmemAlloc(count19 * 20L);
            try {
                for (int i = 0; i < count19; i++) {
                    putIndirect(batch19Addr, i, 6 + i * 6, 1, i * 24, (i & 1) == 0 ? i * 128 : -(i * 17), 0);
                }
                assertTrue(enc.encodeDrawIndexedBatchFromIndirectRaw(null, fakeCb, batch19Addr, count19));
                assertEquals(1, enc.flush());
                assertEquals(count19, rec.calls.size());
                for (int i = 0; i < count19; i++) {
                    int expectedVo = (i & 1) == 0 ? i * 128 : -(i * 17);
                    assertEquals(new DrawIndexedCall(fakeCb, 6 + i * 6, 1, i * 24, expectedVo, 0), rec.calls.get(i));
                }
            } finally {
                MemoryUtil.nmemFree(batch19Addr);
            }

            // 4. >256 draws (600 draws -> chunks across 256 + 256 + 88 packets)
            rec.calls.clear();
            int count600 = 600;
            long batch600Addr = MemoryUtil.nmemAlloc(count600 * 20L);
            try {
                for (int i = 0; i < count600; i++) {
                    putIndirect(batch600Addr, i, 12 + (i % 7) * 6, 1 + (i % 3), i * 12, i * 4 - 1000, i % 5);
                }
                assertTrue(enc.encodeDrawIndexedBatchFromIndirectRaw(null, fakeCb, batch600Addr, count600));
                int packetsExecuted = enc.flush();
                assertEquals(3, packetsExecuted, "600 draws must chunk cleanly into 3 OP_DRAW_INDEXED_BATCH packets");
                assertEquals(count600, rec.calls.size());
                for (int i = 0; i < count600; i++) {
                    assertEquals(
                            new DrawIndexedCall(fakeCb, 12 + (i % 7) * 6, 1 + (i % 3), i * 12, i * 4 - 1000, i % 5),
                            rec.calls.get(i),
                            "Mismatch at draw " + i);
                }
            } finally {
                MemoryUtil.nmemFree(batch600Addr);
            }
        }
    }

    @Test
    void multiDrawBatchEmitsBitExactVkCmdDrawIndexedWithUnitInstance() throws Throwable {
        assertTrue(NativeFfmBridge.isVkCmdStreamAvailable(), "Native command stream must be loaded");

        final long fakeCb = 0xCAFE000012340000L;
        int drawCount = 300; // >256 to exercise chunking on the 12-byte MultiDrawIndexed layout too
        long multiAddr = MemoryUtil.nmemAlloc(drawCount * 12L);
        try (DrawIndexedRecorder rec = new DrawIndexedRecorder();
             NativeCommandStreamEncoder enc = NativeCommandStreamEncoder.createForTest(
                     NativeCommandStreamEncoder.DEFAULT_STREAM_CAPACITY_BYTES,
                     false,
                     true,
                     null,
                     0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L,
                     rec.pfnDrawIndexed,
                     0L, 0L, 0L, 0L, 0L, 0L)) {

            for (int i = 0; i < drawCount; i++) {
                putMultiDrawIndexed(multiAddr, i, i * 18, 6 + (i % 5) * 6, (i % 2 == 0) ? i * 32 : -(i * 9));
            }
            assertTrue(enc.encodeDrawIndexedBatchFromMultiDrawRaw(null, fakeCb, multiAddr, drawCount));
            assertEquals(2, enc.flush());
            assertEquals(drawCount, rec.calls.size());
            for (int i = 0; i < drawCount; i++) {
                int expectedVo = (i % 2 == 0) ? i * 32 : -(i * 9);
                assertEquals(
                        new DrawIndexedCall(fakeCb, 6 + (i % 5) * 6, 1, i * 18, expectedVo, 0),
                        rec.calls.get(i),
                        "Mismatch at multi-draw " + i);
            }
        } finally {
            MemoryUtil.nmemFree(multiAddr);
        }
    }

    @Test
    void streamDisabledOrMissingDispatchReturnsFalseForFallback() throws Throwable {
        long addr = MemoryUtil.nmemAlloc(20L);
        try {
            putIndirect(addr, 0, 36, 1, 0, 0, 0);
            try (NativeCommandStreamEncoder noDispatch = NativeCommandStreamEncoder.createForTest(
                    NativeCommandStreamEncoder.DEFAULT_STREAM_CAPACITY_BYTES,
                    false,
                    true,
                    null,
                    0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L,
                    0L, // missing vkCmdDrawIndexed
                    0L, 0L, 0L, 0L, 0L, 0L)) {
                assertFalse(noDispatch.encodeDrawIndexedBatchFromIndirectRaw(null, 0x1000L, addr, 1));
                assertFalse(noDispatch.encodeDrawIndexedBatchFromMultiDrawRaw(null, 0x1000L, addr, 1));
            }

            try (DrawIndexedRecorder rec = new DrawIndexedRecorder();
                 NativeCommandStreamEncoder enc = NativeCommandStreamEncoder.createForTest(
                         NativeCommandStreamEncoder.DEFAULT_STREAM_CAPACITY_BYTES,
                         false,
                         true,
                         null,
                         0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L,
                         rec.pfnDrawIndexed,
                         0L, 0L, 0L, 0L, 0L, 0L)) {
                VulkanFastPathConfig.nativeCommandStream = false;
                assertFalse(enc.encodeDrawIndexedBatchFromIndirectRaw(null, 0x1000L, addr, 1));
                assertTrue(rec.calls.isEmpty());
            }
        } finally {
            MemoryUtil.nmemFree(addr);
        }
    }

    @Test
    void validateStreamAcceptsValidBatchAndRejectsMalformedBatch() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment seg = arena.allocate(128L, 8L);
            // Valid 3-draw batch: 16 + align8(60) = 80 bytes
            seg.set(ValueLayout.JAVA_SHORT, 0L, NativeCommandStreamEncoder.OP_DRAW_INDEXED_BATCH);
            seg.set(ValueLayout.JAVA_SHORT, 2L, (short) 0);
            seg.set(ValueLayout.JAVA_INT, 4L, 80);
            seg.set(ValueLayout.JAVA_INT, 8L, 3);
            seg.set(ValueLayout.JAVA_INT, 12L, 0);
            assertEquals(1, NativeCommandStreamEncoder.validateStream(seg, 80));

            // Wrong packet length rejected
            seg.set(ValueLayout.JAVA_INT, 4L, 72);
            assertThrows(IllegalStateException.class, () -> NativeCommandStreamEncoder.validateStream(seg, 72));

            // drawCount = 0 rejected
            seg.set(ValueLayout.JAVA_INT, 4L, 16);
            seg.set(ValueLayout.JAVA_INT, 8L, 0);
            assertThrows(IllegalStateException.class, () -> NativeCommandStreamEncoder.validateStream(seg, 16));
        }
    }

    @Test
    void terrainMultiDrawPropertyDefaultsTrueAndHonorsFalse() {
        assertTrue(DirectTerrainDraws.isTerrainMultiDrawEnabled(null));
        assertTrue(DirectTerrainDraws.isTerrainMultiDrawEnabled(""));
        assertTrue(DirectTerrainDraws.isTerrainMultiDrawEnabled("true"));
        assertTrue(DirectTerrainDraws.isTerrainMultiDrawEnabled(" TRUE "));
        assertFalse(DirectTerrainDraws.isTerrainMultiDrawEnabled("false"));
        assertFalse(DirectTerrainDraws.isTerrainMultiDrawEnabled(" FALSE "));

        assertTrue(DirectTerrainDraws.isTerrainMultiDrawEnabled());
        DirectTerrainDraws.setTerrainMultiDrawOverrideForTesting(false);
        assertFalse(DirectTerrainDraws.isTerrainMultiDrawEnabled());
        DirectTerrainDraws.setTerrainMultiDrawOverrideForTesting(true);
        assertTrue(DirectTerrainDraws.isTerrainMultiDrawEnabled());
    }

    @Test
    void indirectBatchUsesDrawMultiIndexedExtWhenAvailableAndChunksAt256() throws Throwable {
        assertTrue(NativeFfmBridge.isVkCmdStreamAvailable(), "Native command stream must be loaded");

        final long fakeCb = 0x2233445566778899L;
        int count600 = 600;
        long batch600Addr = MemoryUtil.nmemAlloc(count600 * 20L);
        try (DrawIndexedRecorder idxRec = new DrawIndexedRecorder();
             DrawMultiIndexedRecorder multiRec = new DrawMultiIndexedRecorder(null);
             NativeCommandStreamEncoder enc = NativeCommandStreamEncoder.createForTest(
                     NativeCommandStreamEncoder.DEFAULT_STREAM_CAPACITY_BYTES,
                     false,
                     true,
                     null,
                     0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L,
                     idxRec.pfnDrawIndexed,
                     0L, 0L, 0L, 0L, 0L,
                     multiRec.pfnDrawMultiIndexedExt)) {

            for (int i = 0; i < count600; i++) {
                int indexCount = 12 + (i % 7) * 6;
                int firstIndex = i * 24;
                int vertexOffset = (i & 1) == 0 ? (i * 128) : -(i * 19 + 1);
                putIndirect(batch600Addr, i, indexCount, 1, firstIndex, vertexOffset, 0);
            }

            assertTrue(enc.encodeDrawIndexedBatchFromIndirectRaw(null, fakeCb, batch600Addr, count600));
            assertEquals(3, enc.flush(), "600 unit-instance terrain draws must emit 3 OP_DRAW_MULTI_INDEXED_EXT packets");
            assertTrue(idxRec.calls.isEmpty(), "Must not loop vkCmdDrawIndexed when VK_EXT_multi_draw is available");
            assertEquals(3, multiRec.calls.size());
            assertEquals(256, multiRec.calls.get(0).draws().size());
            assertEquals(256, multiRec.calls.get(1).draws().size());
            assertEquals(88, multiRec.calls.get(2).draws().size());

            int flat = 0;
            for (DrawMultiIndexedCall call : multiRec.calls) {
                assertEquals(fakeCb, call.cb());
                assertEquals(1, call.instanceCount());
                assertEquals(0, call.firstInstance());
                for (MultiDrawEntry e : call.draws()) {
                    int expectedIndexCount = 12 + (flat % 7) * 6;
                    int expectedFirstIndex = flat * 24;
                    int expectedVertexOffset = (flat & 1) == 0 ? (flat * 128) : -(flat * 19 + 1);
                    assertEquals(
                            new MultiDrawEntry(expectedFirstIndex, expectedIndexCount, expectedVertexOffset),
                            e,
                            "Swapped VkMultiDrawIndexedInfoEXT mismatch at draw " + flat);
                    flat++;
                }
            }
            assertEquals(count600, flat);
        } finally {
            MemoryUtil.nmemFree(batch600Addr);
        }
    }

    @Test
    void multiDrawBatchUsesDrawMultiIndexedExtWhenAvailableAndChunksAt256() throws Throwable {
        assertTrue(NativeFfmBridge.isVkCmdStreamAvailable(), "Native command stream must be loaded");

        final long fakeCb = 0xCAFE000087654321L;
        int drawCount = 300;
        long multiAddr = MemoryUtil.nmemAlloc(drawCount * 12L);
        try (DrawIndexedRecorder idxRec = new DrawIndexedRecorder();
             DrawMultiIndexedRecorder multiRec = new DrawMultiIndexedRecorder(null);
             NativeCommandStreamEncoder enc = NativeCommandStreamEncoder.createForTest(
                     NativeCommandStreamEncoder.DEFAULT_STREAM_CAPACITY_BYTES,
                     false,
                     true,
                     null,
                     0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L,
                     idxRec.pfnDrawIndexed,
                     0L, 0L, 0L, 0L, 0L,
                     multiRec.pfnDrawMultiIndexedExt)) {

            for (int i = 0; i < drawCount; i++) {
                putMultiDrawIndexed(multiAddr, i, i * 18, 6 + (i % 5) * 6, (i & 1) == 0 ? i * 32 : -(i * 9));
            }
            assertTrue(enc.encodeDrawIndexedBatchFromMultiDrawRaw(null, fakeCb, multiAddr, drawCount));
            assertEquals(2, enc.flush(), "300 draws must chunk into 256 + 44 OP_DRAW_MULTI_INDEXED_EXT packets");
            assertTrue(idxRec.calls.isEmpty());
            assertEquals(2, multiRec.calls.size());
            assertEquals(256, multiRec.calls.get(0).draws().size());
            assertEquals(44, multiRec.calls.get(1).draws().size());

            int flat = 0;
            for (DrawMultiIndexedCall call : multiRec.calls) {
                assertEquals(fakeCb, call.cb());
                assertEquals(1, call.instanceCount());
                assertEquals(0, call.firstInstance());
                for (MultiDrawEntry e : call.draws()) {
                    int expectedVo = (flat & 1) == 0 ? flat * 32 : -(flat * 9);
                    assertEquals(new MultiDrawEntry(flat * 18, 6 + (flat % 5) * 6, expectedVo), e);
                    flat++;
                }
            }
            assertEquals(drawCount, flat);
        } finally {
            MemoryUtil.nmemFree(multiAddr);
        }
    }

    @Test
    void mixedInstanceIndirectBatchPreservesExactOrderAcrossMultiDrawAndBatchFallback() throws Throwable {
        assertTrue(NativeFfmBridge.isVkCmdStreamAvailable(), "Native command stream must be loaded");

        final long fakeCb = 0x55AA001122334455L;
        int total = 11; // 5 unit -> 2 non-unit -> 4 unit
        long addr = MemoryUtil.nmemAlloc(total * 20L);
        List<String> order = new ArrayList<>();
        try (DrawIndexedRecorder idxRec = new DrawIndexedRecorder(order);
             DrawMultiIndexedRecorder multiRec = new DrawMultiIndexedRecorder(order);
             NativeCommandStreamEncoder enc = NativeCommandStreamEncoder.createForTest(
                     NativeCommandStreamEncoder.DEFAULT_STREAM_CAPACITY_BYTES,
                     false,
                     true,
                     null,
                     0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L,
                     idxRec.pfnDrawIndexed,
                     0L, 0L, 0L, 0L, 0L,
                     multiRec.pfnDrawMultiIndexedExt)) {

            for (int i = 0; i < 5; i++) {
                putIndirect(addr, i, 6 * (i + 1), 1, i * 12, -i * 4, 0);
            }
            putIndirect(addr, 5, 42, 3, 100, -7, 2); // instanceCount=3, firstInstance=2
            putIndirect(addr, 6, 48, 1, 200, 15, 7); // instanceCount=1, firstInstance=7
            for (int i = 7; i < 11; i++) {
                putIndirect(addr, i, 6 * i, 1, i * 30, i * 8, 0);
            }

            assertTrue(enc.encodeDrawIndexedBatchFromIndirectRaw(null, fakeCb, addr, total));
            assertEquals(3, enc.flush(), "5 unit (MULTI) + 2 non-unit (BATCH) + 4 unit (MULTI) = 3 packets");
            assertEquals(List.of(
                    "MULTI:5",
                    "IDX:42:3:100:-7:2",
                    "IDX:48:1:200:15:7",
                    "MULTI:4"
            ), order);
            assertEquals(2, multiRec.calls.size());
            assertEquals(new MultiDrawEntry(0, 6, 0), multiRec.calls.get(0).draws().get(0));
            assertEquals(new MultiDrawEntry(48, 30, -16), multiRec.calls.get(0).draws().get(4));
            assertEquals(new MultiDrawEntry(210, 42, 56), multiRec.calls.get(1).draws().get(0));
            assertEquals(new MultiDrawEntry(300, 60, 80), multiRec.calls.get(1).draws().get(3));
        } finally {
            MemoryUtil.nmemFree(addr);
        }
    }

    @Test
    void terrainMultiDrawDisabledFlagFallsBackToDrawIndexedBatch() throws Throwable {
        assertTrue(NativeFfmBridge.isVkCmdStreamAvailable(), "Native command stream must be loaded");

        DirectTerrainDraws.setTerrainMultiDrawOverrideForTesting(false);
        final long fakeCb = 0x9988776655443322L;
        int count = 19;
        long indirectAddr = MemoryUtil.nmemAlloc(count * 20L);
        long multiAddr = MemoryUtil.nmemAlloc(count * 12L);
        try (DrawIndexedRecorder idxRec = new DrawIndexedRecorder();
             DrawMultiIndexedRecorder multiRec = new DrawMultiIndexedRecorder(null);
             NativeCommandStreamEncoder enc = NativeCommandStreamEncoder.createForTest(
                     NativeCommandStreamEncoder.DEFAULT_STREAM_CAPACITY_BYTES,
                     false,
                     true,
                     null,
                     0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L,
                     idxRec.pfnDrawIndexed,
                     0L, 0L, 0L, 0L, 0L,
                     multiRec.pfnDrawMultiIndexedExt)) {

            for (int i = 0; i < count; i++) {
                putIndirect(indirectAddr, i, 12, 1, i * 12, i, 0);
                putMultiDrawIndexed(multiAddr, i, i * 12, 12, i);
            }
            assertTrue(enc.encodeDrawIndexedBatchFromIndirectRaw(null, fakeCb, indirectAddr, count));
            assertTrue(enc.encodeDrawIndexedBatchFromMultiDrawRaw(null, fakeCb, multiAddr, count));
            assertEquals(2, enc.flush());
            assertTrue(multiRec.calls.isEmpty(), "-Dborealium.terrainMultiDraw=false must not emit OP_DRAW_MULTI_INDEXED_EXT");
            assertEquals(count * 2, idxRec.calls.size());
        } finally {
            MemoryUtil.nmemFree(indirectAddr);
            MemoryUtil.nmemFree(multiAddr);
        }
    }

    private static void putIndirect(
            long baseAddr, int index, int indexCount, int instanceCount, int firstIndex, int vertexOffset, int firstInstance) {
        long p = baseAddr + (index * 20L);
        MemoryUtil.memPutInt(p, indexCount);
        MemoryUtil.memPutInt(p + 4L, instanceCount);
        MemoryUtil.memPutInt(p + 8L, firstIndex);
        MemoryUtil.memPutInt(p + 12L, vertexOffset);
        MemoryUtil.memPutInt(p + 16L, firstInstance);
    }

    private static void putMultiDrawIndexed(long baseAddr, int index, int firstIndex, int indexCount, int vertexOffset) {
        long p = baseAddr + (index * 12L);
        MemoryUtil.memPutInt(p, firstIndex);
        MemoryUtil.memPutInt(p + 4L, indexCount);
        MemoryUtil.memPutInt(p + 8L, vertexOffset);
    }
}

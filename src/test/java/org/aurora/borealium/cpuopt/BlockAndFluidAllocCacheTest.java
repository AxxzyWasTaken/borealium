package org.aurora.borealium.cpuopt;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.caffeinemc.mods.sodium.client.model.color.ColorProvider;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.buffers.ChunkModelBuilder;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.pipeline.BlockRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.material.Material;
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.TranslucentGeometryCollector;
import net.caffeinemc.mods.sodium.client.render.model.AbstractBlockRenderContext;
import net.caffeinemc.mods.sodium.client.render.model.MutableQuadViewImpl;
import net.caffeinemc.mods.sodium.client.services.PlatformModelEmitter;
import net.caffeinemc.mods.sodium.fabric.render.FabricColorProviders;
import net.caffeinemc.mods.sodium.fabric.render.FluidRendererImpl;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderHandler;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRendering;
import net.fabricmc.fabric.impl.client.rendering.fluid.FluidRenderingImpl;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

final class BlockAndFluidAllocCacheTest {

    @Test
    void sodiumAndFabricFluidCompatTargetsResolveCleanly() throws Exception {
        assertTrue(FluidRendererCompat.isAvailable(),
                "FluidRendererCompat must resolve defaultContext and clear() on Sodium 0.9.x");
        assertNotNull(BlockRenderer.class.getDeclaredMethod(
                "renderModel",
                net.minecraft.client.renderer.block.dispatch.BlockStateModel.class,
                BlockState.class,
                BlockPos.class,
                BlockPos.class));
        assertNotNull(FluidRendererImpl.class.getDeclaredMethod(
                "render",
                net.caffeinemc.mods.sodium.client.world.LevelSlice.class,
                BlockState.class,
                FluidState.class,
                BlockPos.class,
                BlockPos.class,
                TranslucentGeometryCollector.class,
                net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildBuffers.class));
        assertNotNull(FabricColorProviders.class.getDeclaredMethod("adapt", BlockTintSource.class));
    }

    @Test
    void fluidRenderScopedCacheIsThreadSafeWithNestingFallThroughAndExceptionUnwinding() throws Exception {
        final int threads = 8;
        final int iterations = 1500;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier start = new CyclicBarrier(threads);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int workerId = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    AtomicInteger outerHits = new AtomicInteger();
                    AtomicInteger innerHits = new AtomicInteger();
                    FluidRendering.DefaultRenderer outerRenderer = new FluidRendering.DefaultRenderer() {
                        @Override
                        public void render(
                                FluidRenderer r,
                                FluidRenderHandler h,
                                BlockAndTintGetter v,
                                BlockPos p,
                                FluidRenderer.Output o,
                                BlockState bs,
                                FluidState fs) {
                            outerHits.incrementAndGet();
                        }
                    };
                    FluidRendering.DefaultRenderer innerRenderer = new FluidRendering.DefaultRenderer() {
                        @Override
                        public void render(
                                FluidRenderer r,
                                FluidRenderHandler h,
                                BlockAndTintGetter v,
                                BlockPos p,
                                FluidRenderer.Output o,
                                BlockState bs,
                                FluidState fs) {
                            innerHits.incrementAndGet();
                        }
                    };

                    FluidRenderHandler nestedHandler = new FluidRenderHandler() {
                        @Override
                        public void renderFluid(
                                FluidRenderer renderer,
                                BlockPos pos,
                                BlockAndTintGetter view,
                                FluidRenderer.Output output,
                                BlockState blockState,
                                FluidState fluidState) {
                            assertSame(outerRenderer, FluidRenderScopedCache.currentSlot().activeDefaultRenderer());
                            assertTrue(FluidRenderScopedCache.tryRenderActiveDefault(
                                    renderer, this, view, pos, output, blockState, fluidState));

                            // Test suspendActiveDefault / restoreActiveDefault (nested fall-through)
                            FluidRendering.DefaultRenderer suspended = FluidRenderScopedCache.suspendActiveDefault();
                            try {
                                assertSame(outerRenderer, suspended);
                                assertFalse(FluidRenderScopedCache.currentSlot().isBound(),
                                        "Suspended fall-through must not expose outer cached renderer");
                                assertFalse(FluidRenderScopedCache.tryRenderActiveDefault(
                                        renderer, this, view, pos, output, blockState, fluidState));
                            } finally {
                                FluidRenderScopedCache.restoreActiveDefault(suspended);
                            }
                            assertSame(outerRenderer, FluidRenderScopedCache.currentSlot().activeDefaultRenderer());

                            // Nested call with inner renderer + exception unwinding
                            FluidRenderHandler innerHandler = new FluidRenderHandler() {
                                @Override
                                public void renderFluid(
                                        FluidRenderer r2,
                                        BlockPos p2,
                                        BlockAndTintGetter v2,
                                        FluidRenderer.Output o2,
                                        BlockState bs2,
                                        FluidState fs2) {
                                    assertSame(innerRenderer, FluidRenderScopedCache.currentSlot().activeDefaultRenderer());
                                    assertTrue(FluidRenderScopedCache.tryRenderActiveDefault(
                                            r2, this, v2, p2, o2, bs2, fs2));
                                    if ((p2.getX() & 7) == 7) {
                                        throw new IllegalStateException("simulated custom fluid exception " + workerId);
                                    }
                                }
                            };
                            try {
                                FluidRenderScopedCache.renderWithDefault(
                                        renderer, innerHandler, view, pos, output, blockState, fluidState, innerRenderer);
                            } catch (IllegalStateException expected) {
                                assertTrue(expected.getMessage().contains(String.valueOf(workerId)));
                            }
                            assertTrue(FluidRenderScopedCache.currentSlot().isBound());
                            assertSame(outerRenderer, FluidRenderScopedCache.currentSlot().activeDefaultRenderer());
                        }
                    };

                    for (int i = 0; i < iterations; i++) {
                        assertFalse(FluidRenderScopedCache.currentSlot().isBound());
                        BlockPos pos = new BlockPos(i, workerId, 0);
                        FluidRenderScopedCache.renderWithDefault(
                                null, nestedHandler, null, pos, null, null, null, outerRenderer);
                        assertFalse(FluidRenderScopedCache.currentSlot().isBound());
                        assertNull(FluidRenderScopedCache.currentSlot().activeDefaultRenderer());
                    }
                    assertEquals(iterations, outerHits.get());
                    assertEquals(iterations, innerHits.get());
                    assertFalse(FluidRenderScopedCache.tryRenderActiveDefault(
                            null, null, null, BlockPos.ZERO, null, null, null));
                    return null;
                }));
            }
            for (Future<Void> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void renderVanillaDefaultCachedBindsScopedValueAndUnwindsAcrossThreads() throws Exception {
        final int threads = 6;
        final int iterations = 500;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier start = new CyclicBarrier(threads);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int workerId = t;
                futures.add(pool.submit(() -> {
                    start.await();
                    AtomicInteger calls = new AtomicInteger();
                    FluidRenderer fakeRenderer = new FluidRenderer(null) {
                        @Override
                        public void tesselate(
                                BlockAndTintGetter view,
                                BlockPos pos,
                                FluidRenderer.Output output,
                                BlockState blockState,
                                FluidState fluidState) {
                            assertTrue(FluidRenderingImpl.IS_RENDERING_VANILLA_DEFAULT.isBound(),
                                    "IS_RENDERING_VANILLA_DEFAULT must be bound inside tesselate");
                            calls.incrementAndGet();
                            if (pos.getX() == 13) {
                                throw new RuntimeException("boom-" + workerId);
                            }
                        }
                    };

                    for (int i = 0; i < iterations; i++) {
                        assertFalse(FluidRenderingImpl.IS_RENDERING_VANILLA_DEFAULT.isBound());
                        BlockPos pos = new BlockPos(i, workerId, 0);
                        if (i == 13) {
                            RuntimeException ex = assertThrows(RuntimeException.class, () ->
                                    FluidRenderScopedCache.renderVanillaDefaultCached(
                                            fakeRenderer, null, pos, null, null, null));
                            assertEquals("boom-" + workerId, ex.getMessage());
                        } else {
                            FluidRenderScopedCache.renderVanillaDefaultCached(
                                    fakeRenderer, null, pos, null, null, null);
                        }
                        assertFalse(FluidRenderingImpl.IS_RENDERING_VANILLA_DEFAULT.isBound());
                        FluidRenderScopedCache.VanillaDefaultRunner runner =
                                FluidRenderScopedCache.currentSlot().vanillaRunner;
                        assertNull(runner.renderer);
                        assertNull(runner.view);
                        assertNull(runner.pos);
                        assertNull(runner.output);
                        assertNull(runner.blockState);
                        assertNull(runner.fluidState);
                    }
                    assertEquals(iterations, calls.get());
                    return null;
                }));
            }
            for (Future<Void> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void fluidTintAdapterCachePreservesTrueLruAndWrapsRealSodiumAdapterAcrossThreads() throws Exception {
        FluidTintAdapterCache.clearCurrentThread();

        // Cache wraps real Sodium FabricColorProviders.adapt(BlockTintSource)
        BlockTintSource[] sources = new BlockTintSource[6];
        for (int i = 0; i < sources.length; i++) {
            final int tint = 0x00102030 + i;
            sources[i] = new BlockTintSource() {
                @Override
                public int color(BlockState state) {
                    return tint;
                }

                @Override
                public int colorInWorld(BlockState state, BlockAndTintGetter level, BlockPos pos) {
                    return tint;
                }
            };
        }

        // Verify true LRU: filling 4 slots then repeatedly touching sources[0] keeps it pinned in slot 0
        AtomicInteger factoryCalls = new AtomicInteger();
        var factory = (java.util.function.Function<BlockTintSource, ColorProvider<FluidState>>) src -> {
            factoryCalls.incrementAndGet();
            return FabricColorProviders.adapt(src);
        };

        ColorProvider<FluidState> p0 = FluidTintAdapterCache.getOrCreate(sources[0], factory);
        FluidTintAdapterCache.getOrCreate(sources[1], factory);
        FluidTintAdapterCache.getOrCreate(sources[2], factory);
        FluidTintAdapterCache.getOrCreate(sources[3], factory);
        assertEquals(4, factoryCalls.get());

        // Touch sources[0] so it moves to MRU slot 0; then insert sources[4] & sources[5]
        assertSame(p0, FluidTintAdapterCache.getOrCreate(sources[0], factory));
        FluidTintAdapterCache.getOrCreate(sources[4], factory);
        assertSame(p0, FluidTintAdapterCache.getOrCreate(sources[0], factory),
                "True LRU must NOT evict MRU slot 0 when a 5th tint enters");
        FluidTintAdapterCache.getOrCreate(sources[5], factory);
        assertSame(p0, FluidTintAdapterCache.getOrCreate(sources[0], factory),
                "True LRU must keep frequently accessed hot tint resident");
        assertEquals(6, factoryCalls.get());

        // Multi-threaded isolation across 8 chunk-meshing workers
        final int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier start = new CyclicBarrier(threads);
        try {
            List<Future<ColorProvider<FluidState>>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    ColorProvider<FluidState> w0 = FluidTintAdapterCache.getOrCreate(sources[0], FabricColorProviders::adapt);
                    ColorProvider<FluidState> w1 = FluidTintAdapterCache.getOrCreate(sources[1], FabricColorProviders::adapt);
                    assertNotSame(w0, w1);
                    for (int i = 0; i < 1000; i++) {
                        assertSame(w0, FluidTintAdapterCache.getIfPresent(sources[0]));
                        assertSame(w1, FluidTintAdapterCache.getIfPresent(sources[1]));
                    }
                    return w0;
                }));
            }
            for (Future<ColorProvider<FluidState>> f : futures) {
                assertNotNull(f.get());
            }
        } finally {
            pool.shutdownNow();
            FluidTintAdapterCache.clearCurrentThread();
        }
    }

    @Test
    void reusableFluidOutputSupportsSaveRestoreAndClearsReferences() {
        ReusableFluidOutput output = new ReusableFluidOutput();
        assertThrows(IllegalStateException.class, () -> output.getBuilder(ChunkSectionLayer.TRANSLUCENT));

        AtomicInteger builder1Calls = new AtomicInteger();
        AtomicInteger builder2Calls = new AtomicInteger();
        VertexConsumer dummyConsumer = (VertexConsumer) Proxy.newProxyInstance(
                VertexConsumer.class.getClassLoader(),
                new Class<?>[] {VertexConsumer.class},
                (proxy, method, args) -> proxy);

        ChunkModelBuilder builder1 = createDummyBuilder(builder1Calls, dummyConsumer);
        ChunkModelBuilder builder2 = createDummyBuilder(builder2Calls, dummyConsumer);

        output.setUp(builder1, null);
        assertSame(dummyConsumer, output.getBuilder(ChunkSectionLayer.TRANSLUCENT));
        assertEquals(1, builder1Calls.get());

        ChunkModelBuilder prevBuilder = output.currentMeshBuilder();
        TranslucentGeometryCollector prevCollector = output.currentCollector();
        output.setUp(builder2, null);
        assertSame(dummyConsumer, output.getBuilder(ChunkSectionLayer.SOLID));
        assertEquals(1, builder2Calls.get());

        output.restore(prevBuilder, prevCollector);
        assertSame(builder1, output.currentMeshBuilder());
        assertSame(dummyConsumer, output.getBuilder(ChunkSectionLayer.TRANSLUCENT));
        assertEquals(2, builder1Calls.get());

        output.clear();
        assertNull(output.currentMeshBuilder());
        assertNull(output.currentCollector());
        assertThrows(IllegalStateException.class, () -> output.getBuilder(ChunkSectionLayer.TRANSLUCENT));
    }

    @Test
    void perWorkerAbstractBlockRenderContextCallbacksStayIsolatedAcrossThreads() throws Exception {
        final int workers = 8;
        final int blocksPerWorker = 5_000;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CyclicBarrier start = new CyclicBarrier(workers);
        try {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int w = 0; w < workers; w++) {
                final int workerId = w;
                futures.add(pool.submit((Callable<Boolean>) () -> {
                    start.await();
                    TestWorkerBlockContext ctx = new TestWorkerBlockContext();
                    Predicate<Direction> cachedCull = ctx::isFaceCulled;
                    PlatformModelEmitter.Bufferer cachedBufferer = ctx::bufferDefaultModel;
                    assertNotNull(cachedBufferer);

                    AtomicBoolean mismatch = new AtomicBoolean(false);
                    Direction[] dirs = Direction.values();
                    for (int i = 0; i < blocksPerWorker; i++) {
                        int expected = (i + workerId) % dirs.length;
                        ctx.culledOrdinal = expected;
                        for (Direction d : dirs) {
                            if (cachedCull.test(d) != (d.ordinal() == expected)) {
                                mismatch.set(true);
                            }
                        }
                    }
                    return !mismatch.get();
                }));
            }
            for (Future<Boolean> f : futures) {
                assertTrue(f.get(), "Per-worker AbstractBlockRenderContext callbacks must remain strictly isolated");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static final class TestWorkerBlockContext extends AbstractBlockRenderContext {
        int culledOrdinal = -1;

        @Override
        public boolean isFaceCulled(Direction face) {
            return face != null && face.ordinal() == this.culledOrdinal;
        }

        @Override
        protected void processQuad(MutableQuadViewImpl quad) {}
    }

    private static ChunkModelBuilder createDummyBuilder(AtomicInteger calls, VertexConsumer consumer) {
        return (ChunkModelBuilder) Proxy.newProxyInstance(
                ChunkModelBuilder.class.getClassLoader(),
                new Class<?>[] {ChunkModelBuilder.class},
                (proxy, method, args) -> {
                    if ("asFallbackVertexConsumer".equals(method.getName())
                            && args != null && args.length == 2
                            && args[0] instanceof Material) {
                        calls.incrementAndGet();
                        return consumer;
                    }
                    return null;
                });
    }
}

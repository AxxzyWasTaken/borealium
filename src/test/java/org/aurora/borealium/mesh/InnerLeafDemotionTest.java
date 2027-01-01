package org.aurora.borealium.mesh;

import net.caffeinemc.mods.sodium.client.render.model.MutableQuadViewImpl;
import net.minecraft.SharedConstants;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.bench.BenchInvalidationHooks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exhaustive topology and safety verification for TBDR interior leaf pass-demotion
 * ({@code CUTOUT -> SOLID}) using real Minecraft 26.3 {@link BlockState} instances.
 */
class InnerLeafDemotionTest {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final int[][] CARDINAL_DIRS = {
            {0, 1, 0},   // +Y (up)
            {0, -1, 0},  // -Y (down)
            {1, 0, 0},   // +X (east)
            {-1, 0, 0},  // -X (west)
            {0, 0, 1},   // +Z (south)
            {0, 0, -1}   // -Z (north)
    };

    private static InnerLeafDemotion.NeighborLookup uniformNeighbors(BlockState neighbor) {
        return (x, y, z) -> neighbor;
    }

    private static InnerLeafDemotion.NeighborLookup singleFaceOverride(
            int cx, int cy, int cz,
            int dx, int dy, int dz,
            BlockState defaultNeighbor,
            BlockState overrideNeighbor
    ) {
        int ox = cx + dx;
        int oy = cy + dy;
        int oz = cz + dz;
        return (x, y, z) -> (x == ox && y == oy && z == oz) ? overrideNeighbor : defaultNeighbor;
    }

    @Test
    void surroundedInteriorLeafDemotesToSolidInFancyMode() {
        BlockState oakLeaf = Blocks.OAK_LEAVES.defaultBlockState();
        BlockState spruceLeaf = Blocks.SPRUCE_LEAVES.defaultBlockState();
        BlockState cherryLeaf = Blocks.CHERRY_LEAVES.defaultBlockState();
        BlockState mangroveLeaf = Blocks.MANGROVE_LEAVES.defaultBlockState();
        BlockState oakLog = Blocks.OAK_LOG.defaultBlockState();
        BlockState stone = Blocks.STONE.defaultBlockState();

        // All 6 neighbors are dry leaves -> DEMOTE
        for (BlockState targetLeaf : List.of(oakLeaf, spruceLeaf, cherryLeaf, mangroveLeaf)) {
            assertTrue(InnerLeafDemotion.isDemotableLeaf(targetLeaf));
            assertTrue(InnerLeafDemotion.shouldForceOpaque(
                    false, true, true, false,
                    targetLeaf, 16, 72, -32, uniformNeighbors(oakLeaf)),
                    "Surrounded dry leaf " + targetLeaf + " must demote to SOLID");
        }

        // All 6 neighbors are opaque full cubes -> DEMOTE
        assertTrue(InnerLeafDemotion.shouldForceOpaque(
                false, true, true, false,
                oakLeaf, 0, 64, 0, uniformNeighbors(stone)));

        // Mixed opaque logs + dry leaves on all 6 faces -> DEMOTE (e.g. leaf touching trunk inside canopy)
        InnerLeafDemotion.NeighborLookup mixedCanopy = (x, y, z) -> {
            if (x == 9 && y == 70 && z == 10) return oakLog;
            if (x == 10 && y == 69 && z == 10) return stone;
            return spruceLeaf;
        };
        assertTrue(InnerLeafDemotion.shouldForceOpaque(
                false, true, true, false,
                oakLeaf, 10, 70, 10, mixedCanopy));
    }

    @Test
    void anyExposedNonOpaqueOrNonDryLeafNeighborKeepsCutoutOnEveryFace() {
        BlockState oakLeaf = Blocks.OAK_LEAVES.defaultBlockState();
        BlockState waterloggedLeaf = Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.WATERLOGGED, true);

        List<BlockState> exposingNeighbors = List.of(
                Blocks.AIR.defaultBlockState(),
                Blocks.CAVE_AIR.defaultBlockState(),
                Blocks.GLASS.defaultBlockState(),
                Blocks.STAINED_GLASS.white().defaultBlockState(),
                Blocks.GLASS_PANE.defaultBlockState(),
                Blocks.TINTED_GLASS.defaultBlockState(),
                Blocks.ICE.defaultBlockState(),
                Blocks.WATER.defaultBlockState(),
                Blocks.LAVA.defaultBlockState(),
                Blocks.OAK_SLAB.defaultBlockState(),
                Blocks.OAK_STAIRS.defaultBlockState(),
                Blocks.OAK_FENCE.defaultBlockState(),
                Blocks.COBBLESTONE_WALL.defaultBlockState(),
                Blocks.OAK_TRAPDOOR.defaultBlockState(),
                Blocks.VINE.defaultBlockState(),
                Blocks.SHORT_GRASS.defaultBlockState(),
                Blocks.SNOW.defaultBlockState(),
                Blocks.MANGROVE_ROOTS.defaultBlockState(),
                Blocks.LEAF_LITTER.defaultBlockState(),
                waterloggedLeaf
        );

        for (BlockState exposing : exposingNeighbors) {
            assertFalse(InnerLeafDemotion.isOpaqueOrDryLeafNeighbor(exposing),
                    "Neighbor " + exposing + " must NEVER qualify as an interior leaf occluder");
            for (int[] d : CARDINAL_DIRS) {
                InnerLeafDemotion.NeighborLookup grid = singleFaceOverride(
                        15, 64, 15, d[0], d[1], d[2], oakLeaf, exposing);
                assertFalse(InnerLeafDemotion.shouldForceOpaque(
                                false, true, true, false,
                                oakLeaf, 15, 64, 15, grid),
                        "Leaf adjacent to " + exposing + " on dir (" + d[0] + "," + d[1] + "," + d[2]
                                + ") MUST stay CUTOUT");
            }
        }
    }

    @Test
    void nonLeafCutoutAndWaterloggedLeavesNeverDemote() {
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState waterloggedLeaf = Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.WATERLOGGED, true);

        List<BlockState> neverDemoteTargets = List.of(
                waterloggedLeaf,
                Blocks.SHORT_GRASS.defaultBlockState(),
                Blocks.TALL_GRASS.defaultBlockState(),
                Blocks.FERN.defaultBlockState(),
                Blocks.VINE.defaultBlockState(),
                Blocks.DANDELION.defaultBlockState(),
                Blocks.POPPY.defaultBlockState(),
                Blocks.OAK_SAPLING.defaultBlockState(),
                Blocks.MANGROVE_ROOTS.defaultBlockState(),
                Blocks.LEAF_LITTER.defaultBlockState(),
                Blocks.GLASS.defaultBlockState(),
                Blocks.IRON_BARS.defaultBlockState(),
                Blocks.LADDER.defaultBlockState(),
                Blocks.COBWEB.defaultBlockState()
        );

        for (BlockState target : neverDemoteTargets) {
            assertFalse(InnerLeafDemotion.isDemotableLeaf(target),
                    "Block " + target + " must NEVER be classified as a demotable dry leaf");
            assertFalse(InnerLeafDemotion.shouldForceOpaque(
                            false, true, true, false,
                            target, 8, 64, 8, uniformNeighbors(stone)),
                    "Non-leaf / waterlogged block " + target + " MUST NEVER demote even when boxed by stone");
        }
    }

    @Test
    void respectsFastLeavesFeatureFlagIrisShadersAndNullSafety() {
        BlockState oakLeaf = Blocks.OAK_LEAVES.defaultBlockState();

        // Fast leaves: originalForceOpaque is already true -> stays true even with null lookup / feature OFF
        assertTrue(InnerLeafDemotion.shouldForceOpaque(
                true, false, false, true, oakLeaf, 0, 64, 0, null));

        // Feature disabled -> stays CUTOUT
        assertFalse(InnerLeafDemotion.shouldForceOpaque(
                false, true, false, false, oakLeaf, 0, 64, 0, uniformNeighbors(oakLeaf)));

        // Iris shader pack active (waving leaves!) -> stays CUTOUT
        assertFalse(InnerLeafDemotion.shouldForceOpaque(
                false, true, true, true, oakLeaf, 0, 64, 0, uniformNeighbors(oakLeaf)));

        // Null state / null lookup / null neighbor -> fail-safe CUTOUT
        assertFalse(InnerLeafDemotion.shouldForceOpaque(
                false, true, true, false, null, 0, 64, 0, uniformNeighbors(oakLeaf)));
        assertFalse(InnerLeafDemotion.shouldForceOpaque(
                false, true, true, false, oakLeaf, 0, 64, 0, null));
        assertFalse(InnerLeafDemotion.shouldForceOpaque(
                false, true, true, false, oakLeaf, 0, 64, 0, (x, y, z) -> null));
    }

    @Test
    void crossSectionChunkBorderCanopyPreservesOuterShellAndDemotesCore() {
        // 3x3x3 leaf cube straddling section boundary x=15 | x=16, y=15 | y=16, z=15 | z=16
        // Center at (15, 15, 15) has neighbors in section (0,0,0) AND neighbor sections (1,0,0), (0,1,0), (0,0,1)
        BlockState leaf = Blocks.OAK_LEAVES.defaultBlockState();
        BlockState air = Blocks.AIR.defaultBlockState();

        InnerLeafDemotion.NeighborLookup canopyCube = (x, y, z) ->
                (x >= 14 && x <= 16 && y >= 14 && y <= 16 && z >= 14 && z <= 16) ? leaf : air;

        int demoted = 0;
        int cutout = 0;
        for (int x = 14; x <= 16; x++) {
            for (int y = 14; y <= 16; y++) {
                for (int z = 14; z <= 16; z++) {
                    boolean solid = InnerLeafDemotion.shouldForceOpaque(
                            false, true, true, false, leaf, x, y, z, canopyCube);
                    boolean isCenter = (x == 15 && y == 15 && z == 15);
                    assertEquals(isCenter, solid,
                            "At (" + x + "," + y + "," + z + ") expected solid=" + isCenter);
                    if (solid) demoted++; else cutout++;
                }
            }
        }
        assertEquals(1, demoted, "Only the single true interior leaf of a 3x3x3 cube should demote");
        assertEquals(26, cutout, "All 26 outer canopy leaves (including 5-of-6 flat faces!) MUST stay CUTOUT");

        // Unloaded neighbor section across x=16 border (returns AIR) -> (15, 15, 15) safely stays CUTOUT
        InnerLeafDemotion.NeighborLookup unloadedEastSection = (x, y, z) ->
                (x <= 15 && x >= 14 && y >= 14 && y <= 16 && z >= 14 && z <= 16) ? leaf : air;
        assertFalse(InnerLeafDemotion.shouldForceOpaque(
                        false, true, true, false, leaf, 15, 15, 15, unloadedEastSection),
                "Leaf adjacent to unloaded border section returning AIR must stay CUTOUT");
    }

    @Test
    void pureBooleanDecisionMatrixExhaustive64NeighborCombinations() {
        for (int mask = 0; mask < 64; mask++) {
            boolean up    = (mask & 1) != 0;
            boolean down  = (mask & 2) != 0;
            boolean east  = (mask & 4) != 0;
            boolean west  = (mask & 8) != 0;
            boolean south = (mask & 16) != 0;
            boolean north = (mask & 32) != 0;

            boolean expected = (mask == 63);
            assertEquals(expected, InnerLeafDemotion.shouldDemoteLeaf(
                    false, true, true, false, true, false,
                    up, down, east, west, south, north));
        }
    }

    @Test
    void bushyLeavesAndNonCubeQuadsNeverDemoteToSolid() {
        // Real Sodium MutableQuadViewImpl exercising InnerLeafDemotion.isUnitCubeFaceAlignedQuad
        // and its static MethodHandles (QUAD_GET_X/Y/Z) directly!
        MutableQuadViewImpl quad = new MutableQuadViewImpl() {
            {
                this.data = new int[64];
            }

            @Override
            public void emitDirectly() {}
        };

        // 1. Standard unit-cube UP face aligned at y=1.0 -> eligible for SOLID demotion
        quad.clear();
        quad.setCullFace(Direction.UP);
        quad.setPos(0, 0.0f, 1.0f, 0.0f);
        quad.setPos(1, 0.0f, 1.0f, 1.0f);
        quad.setPos(2, 1.0f, 1.0f, 1.0f);
        quad.setPos(3, 1.0f, 1.0f, 0.0f);
        assertTrue(InnerLeafDemotion.isUnitCubeFaceAlignedQuad(quad, quad.getCullFace()),
                "Unit-cube face-aligned UP quad must qualify for SOLID demotion");

        // 2. Standard unit-cube NORTH face aligned at z=0.0 -> eligible
        quad.clear();
        quad.setCullFace(Direction.NORTH);
        quad.setPos(0, 0.0f, 0.0f, 0.0f);
        quad.setPos(1, 0.0f, 1.0f, 0.0f);
        quad.setPos(2, 1.0f, 1.0f, 0.0f);
        quad.setPos(3, 1.0f, 0.0f, 0.0f);
        assertTrue(InnerLeafDemotion.isUnitCubeFaceAlignedQuad(quad, quad.getCullFace()));

        // 3. Unculled quad (Bushy Leaves diagonal frond with cullFace == null) -> MUST stay CUTOUT
        quad.clear();
        quad.setCullFace(null);
        quad.setPos(0, 0.0f, 0.0f, 0.0f);
        quad.setPos(1, 0.0f, 1.0f, 0.0f);
        quad.setPos(2, 1.0f, 1.0f, 1.0f);
        quad.setPos(3, 1.0f, 0.0f, 1.0f);
        assertFalse(InnerLeafDemotion.isUnitCubeFaceAlignedQuad(quad, quad.getCullFace()));

        // 4. Diagonal quad INSIDE [0, 1]^3 that STILL carries a cullFace -> MUST stay CUTOUT!
        quad.clear();
        quad.setCullFace(Direction.UP);
        quad.setPos(0, 0.0f, 0.0f, 0.0f);
        quad.setPos(1, 0.0f, 1.0f, 1.0f);
        quad.setPos(2, 1.0f, 1.0f, 1.0f);
        quad.setPos(3, 1.0f, 0.0f, 0.0f);
        assertFalse(InnerLeafDemotion.isUnitCubeFaceAlignedQuad(quad, quad.getCullFace()),
                "Diagonal quad inside [0,1]^3 with cullFace != null MUST stay CUTOUT");

        // 5. Inset quad (y=0.5 with cullFace=UP) -> MUST stay CUTOUT!
        quad.clear();
        quad.setCullFace(Direction.UP);
        quad.setPos(0, 0.0f, 0.5f, 0.0f);
        quad.setPos(1, 0.0f, 0.5f, 1.0f);
        quad.setPos(2, 1.0f, 0.5f, 1.0f);
        quad.setPos(3, 1.0f, 0.5f, 0.0f);
        assertFalse(InnerLeafDemotion.isUnitCubeFaceAlignedQuad(quad, quad.getCullFace()),
                "Inset quad not on y=1.0 plane MUST stay CUTOUT");

        // 6. Protruding quad on y=1.0 extending outside [0, 1]^3 -> MUST stay CUTOUT!
        quad.clear();
        quad.setCullFace(Direction.UP);
        quad.setPos(0, -0.25f, 1.0f, 0.0f);
        quad.setPos(1, 0.0f, 1.0f, 1.0f);
        quad.setPos(2, 1.25f, 1.0f, 1.0f);
        quad.setPos(3, 1.0f, 1.0f, 0.0f);
        assertFalse(InnerLeafDemotion.isUnitCubeFaceAlignedQuad(quad, quad.getCullFace()),
                "Protruding quad extending outside [0,1]^3 MUST stay CUTOUT");

        // Pure bounds mirror sanity check including NaN / null
        float[] unitX = {0.0f, 0.0f, 1.0f, 1.0f};
        float[] unitY = {1.0f, 1.0f, 1.0f, 1.0f};
        float[] unitZ = {0.0f, 1.0f, 1.0f, 0.0f};
        float[] nanCoords = {0.0f, Float.NaN, 1.0f, 1.0f};
        assertTrue(InnerLeafDemotion.isUnitCubeFaceAlignedBounds(Direction.UP, unitX, unitY, unitZ));
        assertFalse(InnerLeafDemotion.isUnitCubeFaceAlignedBounds(Direction.DOWN, unitX, unitY, unitZ));
        assertFalse(InnerLeafDemotion.isUnitCubeFaceAlignedBounds(null, unitX, unitY, unitZ));
        assertFalse(InnerLeafDemotion.isUnitCubeFaceAlignedBounds(Direction.UP, unitX, unitY, nanCoords));
        assertFalse(InnerLeafDemotion.isUnitCubeFaceAlignedBounds(Direction.UP, null, unitY, unitZ));
    }

    @Test
    void benchInvalidationHooksTriggerMeshRebuildOnlyForInnerLeafBitAndTerrainUpdateForCircularRd() {
        assertTrue(BenchInvalidationHooks.terrainStateBitsChanged(0, BorealiumServices.BIT_CIRCULAR_RD_CULL));
        assertFalse(BenchInvalidationHooks.meshRebuildBitsChanged(0, BorealiumServices.BIT_CIRCULAR_RD_CULL));

        assertTrue(BenchInvalidationHooks.terrainStateBitsChanged(0, BorealiumServices.BIT_INNER_LEAF_SOLID));
        assertTrue(BenchInvalidationHooks.meshRebuildBitsChanged(0, BorealiumServices.BIT_INNER_LEAF_SOLID));
    }

    @Test
    void sodiumBytecodeTargetsMatchBlockRendererLeafDemotionMixin() throws Exception {
        // Verify compile-classpath Sodium bytecode targets unconditionally
        ClassLoader cl = InnerLeafDemotionTest.class.getClassLoader();
        try (InputStream in = cl.getResourceAsStream(
                "net/caffeinemc/mods/sodium/client/render/chunk/compile/pipeline/BlockRenderer.class")) {
            assertNotNull(in, "BlockRenderer.class must be present on test classpath");
            verifyBlockRendererBytecodeTargets(in.readAllBytes(), "test-classpath");
        }
        try (InputStream in = cl.getResourceAsStream(
                "net/caffeinemc/mods/sodium/client/render/chunk/RenderSectionManager.class")) {
            assertNotNull(in, "RenderSectionManager.class must be present on test classpath");
            verifyRenderSectionManagerIdleProbeFields(in.readAllBytes(), "test-classpath");
        }
        try (InputStream in = cl.getResourceAsStream(
                "net/caffeinemc/mods/sodium/client/render/chunk/compile/executor/ChunkBuilder.class")) {
            assertNotNull(in, "ChunkBuilder.class must be present on test classpath");
            verifyChunkBuilderIdleProbeMethods(in.readAllBytes(), "test-classpath");
        }
        // Also verify both reference Sodium JARs (0.9.2 and 0.9.4) when present on the build host
        for (String refJar : List.of(
                "/tmp/borealium-ref/sodium-fabric-0.9.2+mc26.3.jar",
                "/tmp/borealium-ref/sodium-fabric-0.9.4+mc26.3.jar")) {
            Path p = Path.of(refJar);
            if (Files.isRegularFile(p)) {
                try (JarFile jf = new JarFile(p.toFile())) {
                    JarEntry br = jf.getJarEntry(
                            "net/caffeinemc/mods/sodium/client/render/chunk/compile/pipeline/BlockRenderer.class");
                    assertNotNull(br, "Missing BlockRenderer.class in " + refJar);
                    try (InputStream is = jf.getInputStream(br)) {
                        verifyBlockRendererBytecodeTargets(is.readAllBytes(), refJar);
                    }
                    JarEntry swr = jf.getJarEntry(
                            "net/caffeinemc/mods/sodium/client/render/SodiumWorldRenderer.class");
                    assertNotNull(swr, "Missing SodiumWorldRenderer.class in " + refJar);
                    try (InputStream is = jf.getInputStream(swr)) {
                        verifySodiumWorldRendererReload(is.readAllBytes(), refJar);
                    }
                    JarEntry rsm = jf.getJarEntry(
                            "net/caffeinemc/mods/sodium/client/render/chunk/RenderSectionManager.class");
                    assertNotNull(rsm, "Missing RenderSectionManager.class in " + refJar);
                    try (InputStream is = jf.getInputStream(rsm)) {
                        verifyRenderSectionManagerIdleProbeFields(is.readAllBytes(), refJar);
                    }
                    JarEntry cb = jf.getJarEntry(
                            "net/caffeinemc/mods/sodium/client/render/chunk/compile/executor/ChunkBuilder.class");
                    assertNotNull(cb, "Missing ChunkBuilder.class in " + refJar);
                    try (InputStream is = jf.getInputStream(cb)) {
                        verifyChunkBuilderIdleProbeMethods(is.readAllBytes(), refJar);
                    }
                }
            }
        }
    }

    private static void verifyBlockRendererBytecodeTargets(byte[] classBytes, String label) {
        AtomicBoolean foundForceOpaque = new AtomicBoolean(false);
        AtomicBoolean foundForChunkLayer = new AtomicBoolean(false);
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                if ("renderModel".equals(name)) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int op, String owner, String mName, String mDesc, boolean itf) {
                            if ("net/minecraft/client/renderer/block/ModelBlockRenderer".equals(owner)
                                    && "forceOpaque".equals(mName)
                                    && "(ZLnet/minecraft/world/level/block/state/BlockState;)Z".equals(mDesc)) {
                                foundForceOpaque.set(true);
                            }
                        }
                    };
                }
                if ("processQuad".equals(name)) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int op, String owner, String mName, String mDesc, boolean itf) {
                            if ("net/caffeinemc/mods/sodium/client/render/chunk/terrain/material/DefaultMaterials".equals(owner)
                                    && "forChunkLayer".equals(mName)
                                    && "(Lnet/minecraft/client/renderer/chunk/ChunkSectionLayer;)Lnet/caffeinemc/mods/sodium/client/render/chunk/terrain/material/Material;".equals(mDesc)) {
                                foundForChunkLayer.set(true);
                            }
                        }
                    };
                }
                return null;
            }
        }, 0);
        assertTrue(foundForceOpaque.get(),
                "BlockRenderer.renderModel must invoke ModelBlockRenderer.forceOpaque in " + label);
        assertTrue(foundForChunkLayer.get(),
                "BlockRenderer.processQuad must invoke DefaultMaterials.forChunkLayer in " + label);
    }

    private static void verifySodiumWorldRendererReload(byte[] classBytes, String label) {
        AtomicBoolean foundReload = new AtomicBoolean(false);
        AtomicBoolean foundInitRenderer = new AtomicBoolean(false);
        AtomicBoolean foundTerrainComplete = new AtomicBoolean(false);
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                if ("reload".equals(name) && "()V".equals(desc)) {
                    foundReload.set(true);
                } else if ("initRenderer".equals(name) && "()V".equals(desc)) {
                    foundInitRenderer.set(true);
                } else if ("isTerrainRenderComplete".equals(name) && "()Z".equals(desc)) {
                    foundTerrainComplete.set(true);
                }
                return null;
            }
        }, 0);
        assertTrue(foundReload.get(), "SodiumWorldRenderer.reload()V must exist in " + label);
        assertTrue(foundInitRenderer.get(), "SodiumWorldRenderer.initRenderer()V must exist in " + label);
        assertTrue(foundTerrainComplete.get(), "SodiumWorldRenderer.isTerrainRenderComplete()Z must exist in " + label);
    }

    private static void verifyRenderSectionManagerIdleProbeFields(byte[] classBytes, String label) {
        Map<String, String> fields = new HashMap<>();
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public FieldVisitor visitField(int access, String name, String desc, String sig, Object val) {
                fields.put(name, desc);
                return null;
            }
        }, 0);
        assertEquals("Lnet/caffeinemc/mods/sodium/client/render/chunk/compile/executor/ChunkBuilder;",
                fields.get("builder"), "RenderSectionManager.builder mismatch in " + label);
        assertEquals("Ljava/util/concurrent/ConcurrentLinkedDeque;",
                fields.get("buildResults"), "RenderSectionManager.buildResults mismatch in " + label);
        assertEquals("Lnet/caffeinemc/mods/sodium/client/render/chunk/lists/DeferredTaskList;",
                fields.get("taskLists"), "RenderSectionManager.taskLists mismatch in " + label);
        assertEquals("Ljava/util/EnumMap;",
                fields.get("importantTasks"), "RenderSectionManager.importantTasks mismatch in " + label);
        assertEquals("I", fields.get("frame"), "RenderSectionManager.frame mismatch in " + label);
        assertEquals("Z", fields.get("needsGraphUpdate"),
                "RenderSectionManager.needsGraphUpdate mismatch in " + label);
        assertEquals("Z", fields.get("needsRenderListUpdate"),
                "RenderSectionManager.needsRenderListUpdate mismatch in " + label);
        assertEquals("Lnet/caffeinemc/mods/sodium/client/render/chunk/async/CullTask;",
                fields.get("pendingTask"), "RenderSectionManager.pendingTask mismatch in " + label);
    }

    private static void verifyChunkBuilderIdleProbeMethods(byte[] classBytes, String label) {
        AtomicBoolean foundEmpty = new AtomicBoolean(false);
        AtomicBoolean foundBusy = new AtomicBoolean(false);
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                if ("isBuildQueueEmpty".equals(name) && "()Z".equals(desc)) {
                    foundEmpty.set(true);
                } else if ("getBusyThreadCount".equals(name) && "()I".equals(desc)) {
                    foundBusy.set(true);
                }
                return null;
            }
        }, 0);
        assertTrue(foundEmpty.get(), "ChunkBuilder.isBuildQueueEmpty()Z must exist in " + label);
        assertTrue(foundBusy.get(), "ChunkBuilder.getBusyThreadCount()I must exist in " + label);
    }
}

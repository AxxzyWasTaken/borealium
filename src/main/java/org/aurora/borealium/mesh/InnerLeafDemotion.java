package org.aurora.borealium.mesh;

import net.caffeinemc.mods.sodium.client.render.model.MutableQuadViewImpl;
import net.caffeinemc.mods.sodium.client.render.model.QuadViewImpl;
import net.caffeinemc.mods.sodium.client.world.LevelSlice;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Apple Silicon TBDR interior leaf pass-demotion ({@code CUTOUT -> SOLID}).
 *
 * <p>On Apple Silicon TBDR GPUs, {@code CUTOUT} fragments execute {@code discard;}, which disables
 * hardware Hidden Surface Removal (HSR) and forces shading of occluded forest canopy layers.
 * When a dry {@link LeavesBlock} is strictly surrounded on all 6 cardinal faces by opaque full-cube
 * blocks ({@link BlockState#isSolidRender()}) or dry {@link LeavesBlock} neighbors, its outer
 * silhouette is never exposed to air, glass, water, slabs, stairs, or fences, so its unit-cube
 * cull-face quads can be routed safely into Sodium's {@code SOLID} pass (no {@code discard;})
 * while keeping the entire outer canopy silhouette and any non-cube bushy-leaf decorations in
 * Fancy {@code CUTOUT}.</p>
 */
public final class InnerLeafDemotion {

    /** Small epsilon for unit-cube [0, 1]^3 quad vertex containment checks. */
    private static final float UNIT_CUBE_EPS = 1.0e-4f;

    private static final MethodHandle QUAD_GET_X = resolveQuadCoordGetter("sodium$getX", "getX");
    private static final MethodHandle QUAD_GET_Y = resolveQuadCoordGetter("sodium$getY", "getY");
    private static final MethodHandle QUAD_GET_Z = resolveQuadCoordGetter("sodium$getZ", "getZ");

    /**
     * Primitive-coordinate neighbor lookup used for zero-allocation unit testing and meshing.
     */
    @FunctionalInterface
    public interface NeighborLookup {
        BlockState getBlockState(int x, int y, int z);
    }

    private InnerLeafDemotion() {}

    private static MethodHandle resolveQuadCoordGetter(String sodium094Name, String sodium092Name) {
        try {
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            MethodType sig = MethodType.methodType(float.class, int.class);
            MethodType exactSig = MethodType.methodType(float.class, QuadViewImpl.class, int.class);
            try {
                return lookup.findVirtual(QuadViewImpl.class, sodium094Name, sig).asType(exactSig);
            } catch (NoSuchMethodException ignored) {
                return lookup.findVirtual(QuadViewImpl.class, sodium092Name, sig).asType(exactSig);
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Returns {@code true} iff {@code state} is a dry (non-waterlogged) {@link LeavesBlock}.
     * Non-leaf cutout blocks (grass, vines, flowers, mangrove roots, etc.) always return {@code false}.
     */
    public static boolean isDemotableLeaf(BlockState state) {
        return state != null
                && state.getBlock() instanceof LeavesBlock
                && state.getFluidState().isEmpty();
    }

    /**
     * Returns {@code true} iff {@code neighbor} completely shields an adjacent interior leaf face:
     * either a 100% opaque full cube ({@link BlockState#isSolidRender()}) or another dry
     * {@link LeavesBlock}. Air, glass, stained/tinted glass, water, waterlogged leaves, slabs,
     * stairs, fences, walls, vines, tall grass, and snow layers all return {@code false}.
     */
    public static boolean isOpaqueOrDryLeafNeighbor(BlockState neighbor) {
        if (neighbor == null) {
            return false;
        }
        if (neighbor.isSolidRender()) {
            return true;
        }
        return neighbor.getBlock() instanceof LeavesBlock && neighbor.getFluidState().isEmpty();
    }

    /**
     * Shared guard predicate evaluated before inspecting the 6 cardinal neighbors.
     */
    static boolean canAttemptDemotion(
            boolean cutoutLeaves,
            boolean featureEnabled,
            boolean irisShaderActive,
            BlockState state
    ) {
        return cutoutLeaves
                && featureEnabled
                && !irisShaderActive
                && isDemotableLeaf(state);
    }

    /**
     * Returns {@code true} iff Borealium should demote this interior leaf from {@code CUTOUT} to
     * {@code SOLID} (assuming Sodium's own {@code ModelBlockRenderer.forceOpaque} returned {@code false}).
     */
    public static boolean shouldDemoteInteriorLeaf(
            boolean cutoutLeaves,
            BlockState state,
            LevelSlice slice,
            BlockPos pos
    ) {
        boolean featureEnabled = (BorealiumServices.featureBits & BorealiumServices.BIT_INNER_LEAF_SOLID) != 0;
        boolean irisActive = BorealiumMetrics.INSTANCE.irisShaderPackActive();
        if (!canAttemptDemotion(cutoutLeaves, featureEnabled, irisActive, state)) {
            return false;
        }
        if (slice == null || pos == null) {
            return false;
        }
        return isSurroundedByOpaqueOrDryLeaves(slice, pos.getX(), pos.getY(), pos.getZ());
    }

    /**
     * Hot-path hook invoked from {@code BlockRenderer.renderModel} around
     * {@code ModelBlockRenderer.forceOpaque(cutoutLeaves, state)}.
     */
    public static boolean shouldForceOpaque(
            boolean originalForceOpaque,
            boolean cutoutLeaves,
            BlockState state,
            LevelSlice slice,
            BlockPos pos
    ) {
        if (originalForceOpaque) {
            return true;
        }
        return shouldDemoteInteriorLeaf(cutoutLeaves, state, slice, pos);
    }

    /**
     * Checks all 6 cardinal neighbors in Sodium's cloned 3x3x3 {@link LevelSlice} using primitive
     * coordinates (zero {@link BlockPos} allocations). Out-of-volume or unloaded chunk-border
     * lookups safely return {@code Blocks.AIR} from {@link LevelSlice#getBlockState(int, int, int)}
     * and therefore keep border leaves in {@code CUTOUT}.
     */
    public static boolean isSurroundedByOpaqueOrDryLeaves(LevelSlice slice, int x, int y, int z) {
        if (slice == null) {
            return false;
        }
        // Check +Y first: rejects the majority of exposed canopy-top leaves on the first lookup.
        return isOpaqueOrDryLeafNeighbor(slice.getBlockState(x, y + 1, z))
                && isOpaqueOrDryLeafNeighbor(slice.getBlockState(x, y - 1, z))
                && isOpaqueOrDryLeafNeighbor(slice.getBlockState(x + 1, y, z))
                && isOpaqueOrDryLeafNeighbor(slice.getBlockState(x - 1, y, z))
                && isOpaqueOrDryLeafNeighbor(slice.getBlockState(x, y, z + 1))
                && isOpaqueOrDryLeafNeighbor(slice.getBlockState(x, y, z - 1));
    }

    /**
     * Guard invoked inside {@code BlockRenderer.processQuad} when Borealium marks an interior
     * leaf block for demotion. Only standard cull-faced quads whose 4 vertices all lie on the
     * exact {@code cullFace} plane of the {@code [0, 1]^3} unit cube are allowed to use
     * {@code SOLID}. Unculled, diagonal, inset, or protruding quads (such as Bushy Leaves /
     * Better Leaves fronds) stay in {@code CUTOUT}.
     */
    public static boolean isUnitCubeFaceAlignedQuad(MutableQuadViewImpl quad, Direction cullFace) {
        if (quad == null || cullFace == null) {
            return false;
        }
        if (QUAD_GET_X == null || QUAD_GET_Y == null || QUAD_GET_Z == null) {
            return false;
        }
        try {
            QuadViewImpl q = quad;
            for (int v = 0; v < 4; v++) {
                float x = (float) QUAD_GET_X.invokeExact(q, v);
                float y = (float) QUAD_GET_Y.invokeExact(q, v);
                float z = (float) QUAD_GET_Z.invokeExact(q, v);
                if (!isVertexOnUnitCubeFace(cullFace, x, y, z)) {
                    return false;
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isCoordInUnitCube(float c) {
        return c >= -UNIT_CUBE_EPS && c <= 1.0f + UNIT_CUBE_EPS;
    }

    private static boolean isNear(float v, float target) {
        return Math.abs(v - target) <= UNIT_CUBE_EPS;
    }

    private static boolean isVertexOnUnitCubeFace(Direction face, float x, float y, float z) {
        if (!isCoordInUnitCube(x) || !isCoordInUnitCube(y) || !isCoordInUnitCube(z)) {
            return false;
        }
        return switch (face) {
            case DOWN  -> isNear(y, 0.0f);
            case UP    -> isNear(y, 1.0f);
            case NORTH -> isNear(z, 0.0f);
            case SOUTH -> isNear(z, 1.0f);
            case WEST  -> isNear(x, 0.0f);
            case EAST  -> isNear(x, 1.0f);
        };
    }

    /**
     * Pure testable mirror of {@link #isUnitCubeFaceAlignedQuad(MutableQuadViewImpl, Direction)}.
     */
    public static boolean isUnitCubeFaceAlignedBounds(Direction cullFace, float[] xs, float[] ys, float[] zs) {
        if (cullFace == null || xs == null || ys == null || zs == null
                || xs.length < 4 || ys.length < 4 || zs.length < 4) {
            return false;
        }
        for (int v = 0; v < 4; v++) {
            if (!isVertexOnUnitCubeFace(cullFace, xs[v], ys[v], zs[v])) {
                return false;
            }
        }
        return true;
    }

    /**
     * Testable coordinate-lookup overload sharing {@link #canAttemptDemotion} without requiring a
     * live {@link LevelSlice}.
     */
    public static boolean shouldForceOpaque(
            boolean originalForceOpaque,
            boolean cutoutLeaves,
            boolean featureEnabled,
            boolean irisShaderActive,
            BlockState state,
            int x,
            int y,
            int z,
            NeighborLookup lookup
    ) {
        if (originalForceOpaque) {
            return true;
        }
        if (!canAttemptDemotion(cutoutLeaves, featureEnabled, irisShaderActive, state) || lookup == null) {
            return false;
        }
        return isOpaqueOrDryLeafNeighbor(lookup.getBlockState(x, y + 1, z))
                && isOpaqueOrDryLeafNeighbor(lookup.getBlockState(x, y - 1, z))
                && isOpaqueOrDryLeafNeighbor(lookup.getBlockState(x + 1, y, z))
                && isOpaqueOrDryLeafNeighbor(lookup.getBlockState(x - 1, y, z))
                && isOpaqueOrDryLeafNeighbor(lookup.getBlockState(x, y, z + 1))
                && isOpaqueOrDryLeafNeighbor(lookup.getBlockState(x, y, z - 1));
    }

    /**
     * Pure boolean decision matrix mirroring {@link #shouldForceOpaque} for exhaustive topology
     * unit testing without Minecraft block registry bootstrap.
     */
    public static boolean shouldDemoteLeaf(
            boolean originalForceOpaque,
            boolean cutoutLeaves,
            boolean featureEnabled,
            boolean irisShaderActive,
            boolean isLeaf,
            boolean isWaterlogged,
            boolean upOpaqueOrLeaf,
            boolean downOpaqueOrLeaf,
            boolean eastOpaqueOrLeaf,
            boolean westOpaqueOrLeaf,
            boolean southOpaqueOrLeaf,
            boolean northOpaqueOrLeaf
    ) {
        if (originalForceOpaque) {
            return true;
        }
        if (!cutoutLeaves || !featureEnabled || irisShaderActive) {
            return false;
        }
        if (!isLeaf || isWaterlogged) {
            return false;
        }
        return upOpaqueOrLeaf
                && downOpaqueOrLeaf
                && eastOpaqueOrLeaf
                && westOpaqueOrLeaf
                && southOpaqueOrLeaf
                && northOpaqueOrLeaf;
    }
}

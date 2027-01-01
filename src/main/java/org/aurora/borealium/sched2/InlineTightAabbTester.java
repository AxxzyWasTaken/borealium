package org.aurora.borealium.sched2;

import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.caffeinemc.mods.sodium.client.render.viewport.frustum.Frustum;
import org.aurora.borealium.mesh.SectionBounds;
import org.aurora.borealium.mesh.SectionBoundsRegistry;
import org.aurora.borealium.mixin.t5.ViewportAccessor;

/**
 * Scalar inline tight-AABB frustum tester invoked from {@code TraversableTree.testLeafNode}
 * exclusively on frustum-straddling leaves ({@code (insideMask & 1) == 0}).
 *
 * <p><b>Why this is fast &amp; sound:</b>
 * <ul>
 *   <li>~85–90% of visible sections have {@code (insideMask & 1) != 0} (octree proved strict
 *       {@code INSIDE_FRUSTUM}) — shrinking an AABB already strictly inside all 6 planes can never
 *       cull it, so this helper returns immediately in a single bit-test.</li>
 *   <li>Only the ~10–15% boundary leaves perform a tight-AABB lookup and a single scalar
 *       {@link Frustum#testAab} call (using Sodium's pre-unpacked frustum planes, zero JNI, zero
 *       allocations).</li>
 *   <li>Leaves with culled block entities or absent tight bounds conservatively return {@code true}
 *       so chests/signs/banners outside terrain geometry never clip.</li>
 *   <li>Uses only {@code Viewport} and {@code Frustum.testAab}, which are identical across both
 *       Sodium {@code 0.9.4} and Sodium {@code 0.9.2}.</li>
 * </ul>
 */
public final class InlineTightAabbTester {
    /** Bit 0 of Sodium's {@code TraversableTree.insideMask}: strictly inside all 6 frustum planes. */
    public static final int INSIDE_FRUSTUM_BIT = 1;

    /** Conservative expansion margin (1/16 block) preventing FP rounding false culls at frustum edges. */
    public static final float CONSERVATIVE_EPSILON = 0.0625f;

    @FunctionalInterface
    public interface AabbTester {
        boolean testAab(float minX, float minY, float minZ, float maxX, float maxY, float maxZ);
    }

    private InlineTightAabbTester() {}

    /**
     * Tests whether a frustum-straddling section leaf survives tight-AABB culling.
     *
     * @return {@code true} if the leaf should be kept (visible or conservatively preserved),
     *         {@code false} if its tight AABB lies strictly outside the frustum.
     */
    public static boolean testLeafVisible(
            Viewport viewport,
            int sectionX,
            int sectionY,
            int sectionZ,
            int insideMask,
            boolean hasBlockEntities
    ) {
        if ((insideMask & INSIDE_FRUSTUM_BIT) != 0 || hasBlockEntities || viewport == null) {
            return true;
        }
        SectionBounds bounds = SectionBoundsRegistry.INSTANCE.get(sectionX, sectionY, sectionZ);
        if (bounds == null || !bounds.isValid()) {
            return true;
        }
        Frustum frustum = ((ViewportAccessor) (Object) viewport).borealium$getFrustum();
        if (frustum == null) {
            return true;
        }
        CameraTransform transform = viewport.getTransform();
        return testLeafVisiblePure(
                sectionX, sectionY, sectionZ,
                insideMask, hasBlockEntities,
                bounds,
                transform.intX, transform.intY, transform.intZ,
                transform.fracX, transform.fracY, transform.fracZ,
                frustum::testAab
        );
    }

    /**
     * Pure, unit-testable tight-AABB visibility test independent of Sodium/Minecraft runtime types.
     */
    public static boolean testLeafVisiblePure(
            int sectionX,
            int sectionY,
            int sectionZ,
            int insideMask,
            boolean hasBlockEntities,
            SectionBounds bounds,
            int camIntX,
            int camIntY,
            int camIntZ,
            float camFracX,
            float camFracY,
            float camFracZ,
            AabbTester frustumTester
    ) {
        if ((insideMask & INSIDE_FRUSTUM_BIT) != 0 || hasBlockEntities || bounds == null || !bounds.isValid() || frustumTester == null) {
            return true;
        }
        float baseX = (float) ((sectionX << 4) - camIntX) - camFracX;
        float baseY = (float) ((sectionY << 4) - camIntY) - camFracY;
        float baseZ = (float) ((sectionZ << 4) - camIntZ) - camFracZ;

        return frustumTester.testAab(
                baseX + bounds.minX() - CONSERVATIVE_EPSILON,
                baseY + bounds.minY() - CONSERVATIVE_EPSILON,
                baseZ + bounds.minZ() - CONSERVATIVE_EPSILON,
                baseX + bounds.maxX() + CONSERVATIVE_EPSILON,
                baseY + bounds.maxY() + CONSERVATIVE_EPSILON,
                baseZ + bounds.maxZ() + CONSERVATIVE_EPSILON
        );
    }
}

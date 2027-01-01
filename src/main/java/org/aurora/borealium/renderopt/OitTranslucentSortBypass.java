package org.aurora.borealium.renderopt;

import net.minecraft.client.Minecraft;
import org.joml.Vector3d;
import org.joml.Vector3dc;

/**
 * State machine for Win #3: suppressing Sodium 0.9.4's GFNI translucent quad sorting
 * ({@code processGFNIMovement}, {@code scheduleSort}, and per-region local index buffers)
 * while MC 26.3 Wavelet OIT ({@code GameRenderer.useImprovedTransparency()}) is active and no
 * Iris shader pack is overriding transparency.
 *
 * <p>Wavelet OIT is order-independent, so back-to-front translucent quad sorting wastes CPU
 * worker time, index-buffer uploads, and per-region {@code setIndexBuffer} calls without
 * changing a single pixel.</p>
 *
 * <p>Handles live toggling of Improved Transparency / Iris / Borealium cleanly:</p>
 * <ul>
 *   <li>On any {@code suppressed} transition ({@code false -> true} or {@code true -> false}),
 *       reports {@link TransitionAction#ENTER_SUPPRESSED} or
 *       {@link TransitionAction#EXIT_SUPPRESSED} so {@code SodiumWorldRenderer} clears cached
 *       {@code TRANSLUCENT} {@code MultiDrawBatch}es (which switch between local-indexed and
 *       shared-indexed command encoding) and bumps {@code RenderBatchEpoch}.</li>
 *   <li>Tracks the last camera position where GFNI sorting actually ran so on
 *       {@code EXIT_SUPPRESSED}, the next {@code setupTerrain} replays a single catch-up
 *       {@code CameraMovement(lastActivePos, currentPos)} into {@code processGFNIMovement}.</li>
 * </ul>
 */
public final class OitTranslucentSortBypass {
    public enum TransitionAction {
        NONE,
        ENTER_SUPPRESSED,
        EXIT_SUPPRESSED
    }

    private static final OitTranslucentSortBypass INSTANCE = new OitTranslucentSortBypass();

    private boolean lastSuppressed;
    private boolean hasLastActiveSortPos;
    private final Vector3d lastActiveSortPos = new Vector3d();
    private boolean pendingCatchup;

    public static OitTranslucentSortBypass getInstance() {
        return INSTANCE;
    }

    public OitTranslucentSortBypass() {}

    /**
     * Pure decision predicate for runtime and unit tests.
     */
    public static boolean evaluateSuppression(
            boolean borealiumEnabled,
            boolean improvedTransparency,
            boolean irisShaderActive) {
        return borealiumEnabled && improvedTransparency && !irisShaderActive;
    }

    /**
     * Live runtime check reading Borealium config, Iris state, and MC 26.3's
     * {@code GameRenderer.useImprovedTransparency()}.
     */
    public static boolean shouldSuppressTranslucentSorting() {
        if (!RenderOptConfig.isEnabled()) {
            return false;
        }
        if (RenderOptConfig.isIrisShaderActiveSafe()) {
            return false;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gameRenderer == null) {
            return false;
        }
        return mc.gameRenderer.useImprovedTransparency();
    }

    /**
     * Observes the current suppression state and returns whether a mode transition occurred
     * requiring {@code TRANSLUCENT} cached batch invalidation.
     */
    public TransitionAction observeState(boolean suppressedNow) {
        if (suppressedNow == this.lastSuppressed) {
            return TransitionAction.NONE;
        }
        this.lastSuppressed = suppressedNow;
        if (suppressedNow) {
            this.pendingCatchup = false;
            return TransitionAction.ENTER_SUPPRESSED;
        } else {
            this.pendingCatchup = this.hasLastActiveSortPos;
            return TransitionAction.EXIT_SUPPRESSED;
        }
    }

    /**
     * Records the camera position before suppression began (or during active sorting) so that
     * when OIT is later disabled, GFNI can replay the skipped delta.
     */
    public void recordActiveSortPosition(double x, double y, double z) {
        this.lastActiveSortPos.set(x, y, z);
        this.hasLastActiveSortPos = true;
    }

    /**
     * Records the start position of the first suppressed movement if no active position was
     * previously captured (e.g. world loaded with OIT already enabled).
     */
    public void recordSuppressedMovementStart(Vector3dc start) {
        if (!this.hasLastActiveSortPos && start != null) {
            this.lastActiveSortPos.set(start.x(), start.y(), start.z());
            this.hasLastActiveSortPos = true;
        }
    }

    /**
     * If a catch-up GFNI movement is pending after exiting suppression, consumes the flag and
     * returns a copy of the last active sort position (or {@code null} if no catch-up is needed).
     */
    public Vector3d consumeCatchupStartPosition() {
        if (!this.pendingCatchup || !this.hasLastActiveSortPos) {
            this.pendingCatchup = false;
            return null;
        }
        this.pendingCatchup = false;
        return new Vector3d(this.lastActiveSortPos);
    }

    public boolean isPendingCatchup() {
        return this.pendingCatchup;
    }

    public boolean lastSuppressed() {
        return this.lastSuppressed;
    }

    /**
     * Resets world-specific tracking on level unload/reload.
     */
    public void reset() {
        this.lastSuppressed = false;
        this.hasLastActiveSortPos = false;
        this.lastActiveSortPos.set(0.0, 0.0, 0.0);
        this.pendingCatchup = false;
    }
}

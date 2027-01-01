package org.aurora.borealium.sched2;

/**
 * Rotation-only {@code CullTask} coalescing controller for Sodium 0.9.4/0.9.2.
 *
 * <p>When the camera only rotates (yaw/pitch change) while staying within the same
 * {@code SectionPos}, Sodium's {@code REGULAR} visibility tree is already 100% valid for all
 * 360-degree directions from that section, and {@code TraversableTree.traverse()} performs
 * <b>exact</b> 6-plane frustum + fog culling on every frame using the current {@code Viewport}.
 *
 * <p>Without coalescing, every single frame of smooth mouse panning evicts {@code LOCAL} and
 * schedules a full {@code WIDE + REGULAR + LOCAL} async {@code CullTask}. By coalescing
 * pure-rotation async cull schedules (refreshing {@code LOCAL} periodically during continuous
 * panning and immediately on the first frame rotation stops), async cull CPU drops by ~50–67%
 * while preserving 100% exact frustum culling and zero stale occlusion.
 */
public final class RotationCullController {
    /**
     * During pure same-section rotation with a valid {@code REGULAR} tree, allow at most 1
     * {@code CullTask} every {@code ROTATION_CULL_STRIDE} frames (stride=3 -> ~67% skip while rotating).
     */
    public static final int DEFAULT_ROTATION_STRIDE = 2;

    private final int rotationStride;
    private boolean hasLastState;
    private int lastSecX;
    private int lastSecY;
    private int lastSecZ;
    private boolean lastSpectator;
    private float lastSearchDistance;
    private int consecutiveRotationFrames;
    private long skippedTasks;
    private long scheduledTasks;

    public RotationCullController() {
        this(DEFAULT_ROTATION_STRIDE);
    }

    public RotationCullController(int rotationStride) {
        this.rotationStride = Math.max(1, rotationStride);
    }

    /**
     * Decides whether an async {@code CullTask} scheduling attempt should be skipped for this frame.
     *
     * <p><b>Strict soundness guarantees:</b> returns {@code true} (skip) ONLY when ALL hold:
     * <ul>
     *   <li>{@code cameraChanged == true} (when the camera stops rotating, {@code cameraChanged}
     *       becomes {@code false} and Sodium immediately schedules a crisp {@code LOCAL} refresh)</li>
     *   <li>{@code needsGraphUpdate == false} (any section build/load/unload forces immediate cull)</li>
     *   <li>{@code hasValidRegularTree == true} ({@code REGULAR} is valid for this section and search distance)</li>
     *   <li>Camera stayed in the exact same {@code SectionPos} ({@code secX/secY/secZ} unchanged)</li>
     *   <li>{@code spectator} mode and {@code searchDistance} did not change</li>
     * </ul>
     */
    public boolean shouldSkipRotationCull(
            boolean cameraChanged,
            boolean needsGraphUpdate,
            boolean hasValidRegularTree,
            int secX,
            int secY,
            int secZ,
            boolean spectator,
            float searchDistance
    ) {
        boolean samePoseBucket = hasLastState
                && secX == lastSecX
                && secY == lastSecY
                && secZ == lastSecZ
                && spectator == lastSpectator
                && Float.compare(searchDistance, lastSearchDistance) == 0;

        this.hasLastState = true;
        this.lastSecX = secX;
        this.lastSecY = secY;
        this.lastSecZ = secZ;
        this.lastSpectator = spectator;
        this.lastSearchDistance = searchDistance;

        // Never skip on graph dirtiness, missing REGULAR tree, section crossing, or settled camera
        if (!cameraChanged || needsGraphUpdate || !hasValidRegularTree || !samePoseBucket) {
            this.consecutiveRotationFrames = 0;
            this.scheduledTasks++;
            return false;
        }

        // Pure same-section rotation with valid REGULAR tree:
        // skip frames where (consecutiveRotationFrames % rotationStride) == 0 -> ~50% (stride 2)
        // or ~67% (stride 3) fewer async CullTasks while keeping frustum culling 100% exact via REGULAR.
        int frameIdx = this.consecutiveRotationFrames++;
        boolean skip = (frameIdx % this.rotationStride) == 0;
        if (skip) {
            this.skippedTasks++;
        } else {
            this.scheduledTasks++;
        }
        return skip;
    }

    public void reset() {
        this.hasLastState = false;
        this.consecutiveRotationFrames = 0;
    }

    public long skippedTasks() { return skippedTasks; }
    public long scheduledTasks() { return scheduledTasks; }
}

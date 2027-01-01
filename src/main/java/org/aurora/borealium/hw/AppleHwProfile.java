package org.aurora.borealium.hw;

/**
 * Immutable snapshot of detected CPU/SoC hardware topology and P/E core masks.
 */
public record AppleHwProfile(
        int abiVersion,
        int totalCores,
        int pCores,
        int eCores,
        long pCoreMask,
        long eCoreMask,
        boolean arm64,
        boolean appleSilicon,
        boolean neon,
        boolean uma,
        String socName
) {
    public AppleHwProfile {
        if (socName == null || socName.isBlank()) {
            socName = "unknown";
        }
    }

    /**
     * Returns true if the system exposes distinct P-core and E-core capacity tiers.
     */
    public boolean hasHeterogeneousCores() {
        return pCores > 0 && eCores > 0 && pCoreMask != 0L;
    }

    /**
     * Returns true when Apple Silicon P-core thread pinning should be applied.
     */
    public boolean shouldPinToPCores() {
        return appleSilicon && pCores > 0 && pCoreMask != 0L;
    }

    /**
     * Computes optimal Sodium ChunkBuilder worker thread count on Apple Silicon:
     * {@code max(2, pCores - 2)} (reserving 2 P-cores for the render thread and Vulkan/Ixeris submit thread).
     */
    public int optimalChunkBuilderThreads() {
        return computeOptimalChunkBuilderThreads(pCores);
    }

    /**
     * Pure calculation for optimal P-core chunk builder worker count.
     */
    public static int computeOptimalChunkBuilderThreads(int pCores) {
        if (pCores <= 1) {
            return 1;
        }
        return Math.max(2, pCores - 2);
    }

    /**
     * Human-readable one-line summary for startup logging and diagnostics.
     */
    public String summary() {
        return String.format(
                "%s (%d cores: %dP+%dE, pMask=0x%x, eMask=0x%x, arm64=%s, appleSilicon=%s, neon=%s, uma=%s)",
                socName, totalCores, pCores, eCores, pCoreMask, eCoreMask,
                arm64, appleSilicon, neon, uma
        );
    }
}

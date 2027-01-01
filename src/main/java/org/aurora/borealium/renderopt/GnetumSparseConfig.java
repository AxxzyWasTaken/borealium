package org.aurora.borealium.renderopt;

/**
 * Runtime configuration and kill-switch for Wave 9B-2 (Gnetum sparse / occupied-tile HUD composite).
 *
 * <p>Controlled by {@code -Dborealium.gnetumSparseComposite} (default {@code true}) and gated
 * under Borealium's master {@link RenderOptConfig#isEnabled()} switch so {@code /borealium toggle}
 * and paired A/B/B/A benchmarks toggle it cleanly without restarting.</p>
 */
public final class GnetumSparseConfig {
    public static final String SYSPROP_GNETUM_SPARSE_COMPOSITE = "borealium.gnetumSparseComposite";

    private static final boolean DEFAULT_ENABLED =
            parseEnabled(System.getProperty(SYSPROP_GNETUM_SPARSE_COMPOSITE));

    private static volatile Boolean enabledOverrideForTesting;
    private static volatile Boolean masterActiveOverrideForTesting;

    private GnetumSparseConfig() {}

    /**
     * Parses the {@code -Dborealium.gnetumSparseComposite} property value (default {@code true}).
     */
    public static boolean parseEnabled(String value) {
        if (value == null || value.trim().isEmpty()) {
            return true;
        }
        return !"false".equalsIgnoreCase(value.trim());
    }

    /**
     * Returns whether the Gnetum sparse composite kill-switch allows the optimization.
     */
    public static boolean isEnabled() {
        Boolean override = enabledOverrideForTesting;
        return override != null ? override : DEFAULT_ENABLED;
    }

    /**
     * Returns whether Gnetum sparse compositing is actively enabled under both its own kill-switch
     * and Borealium's master runtime switch.
     */
    public static boolean isActive() {
        if (!isEnabled()) {
            return false;
        }
        Boolean master = masterActiveOverrideForTesting;
        return master != null ? master : RenderOptConfig.isEnabled();
    }

    /**
     * Test-only override for deterministic unit testing of the kill-switch.
     */
    public static void setEnabledOverrideForTesting(Boolean override) {
        enabledOverrideForTesting = override;
    }

    /**
     * Test-only override for deterministic unit testing of Borealium's master runtime toggle.
     */
    public static void setMasterActiveOverrideForTesting(Boolean override) {
        masterActiveOverrideForTesting = override;
    }
}

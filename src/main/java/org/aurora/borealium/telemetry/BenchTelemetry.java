package org.aurora.borealium.telemetry;

/**
 * Opt-in benchmark diagnostic telemetry gate ({@code -Dborealium.benchTelemetry=true}).
 *
 * <p>Uses a {@code static final boolean} (default {@code false}) so the JIT constant-folds all
 * telemetry branches away with literally zero hot-path overhead during normal gameplay.</p>
 */
public final class BenchTelemetry {
    public static final String SYSPROP = "borealium.benchTelemetry";

    /** Constant-folded opt-in diagnostic flag; default {@code false}. */
    public static final boolean ENABLED = Boolean.getBoolean(SYSPROP);

    /** Periodic summary cadence in frames / composite draws when {@link #ENABLED} is {@code true}. */
    public static final int LOG_INTERVAL_FRAMES = 3000;

    private BenchTelemetry() {
    }

    /**
     * Returns a compact {@code ClassName#method:line} descriptor for the first stack frame outside
     * {@code java.lang.Thread} and {@code org.aurora.borealium.*}, or {@code "unknown"} if none
     * is found. Intended ONLY for one-shot diagnostic paths when {@link #ENABLED} is {@code true}.
     */
    public static String firstExternalStackFrame(StackTraceElement[] stack) {
        if (stack == null) {
            return "unknown";
        }
        for (StackTraceElement elem : stack) {
            if (elem == null) {
                continue;
            }
            String cls = elem.getClassName();
            if (cls == null
                    || cls.equals("java.lang.Thread")
                    || cls.startsWith("org.aurora.borealium.")
                    || cls.startsWith("com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder")
                    || cls.startsWith("com.mojang.renderpearl.backend.vulkan.VulkanRenderPass")) {
                continue;
            }
            return cls + "#" + elem.getMethodName() + ":" + elem.getLineNumber();
        }
        return "unknown";
    }
}

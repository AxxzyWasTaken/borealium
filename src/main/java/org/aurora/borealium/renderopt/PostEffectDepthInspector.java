package org.aurora.borealium.renderopt;

import net.minecraft.client.renderer.PostChain;
import net.minecraft.client.renderer.PostPass;

import java.lang.reflect.Field;
import java.util.List;

/**
 * Inspects active MC 26.3 {@link PostChain} instances to determine whether any pass reads
 * {@link PostChain#MAIN_TARGET_ID}'s depth buffer.
 *
 * <p>Used to gate two render optimizations safely:</p>
 * <ul>
 *   <li>Skipping {@code GameRenderer.integrate3DHudDepth()} when {@code useSeparateDepth == true}
 *       and no active post-effect reads {@code minecraft:main} depth.</li>
 *   <li>Gating direct-in-mainPass cloud fast paths ({@link OitFramePlan.OitMode#FANCY_CLOUDS_IN_MAIN}
 *       and {@link OitFramePlan.OitMode#FAST_CLOUDS_IN_MAIN}), which write cloud depth into
 *       {@code mainDepth}, so depth-reading post-effects always see exact vanilla depth.</li>
 * </ul>
 *
 * <p>Conservative by design: if reflection fails, any list or element is {@code null}, or an
 * unrecognized custom {@link PostPass.Input} implementation is encountered, this inspector
 * returns {@code true} (assumes main depth is read).</p>
 */
public final class PostEffectDepthInspector {
    private static final Field POST_CHAIN_PASSES_FIELD;
    private static final Field POST_PASS_INPUTS_FIELD;
    private static final boolean REFLECTION_AVAILABLE;

    static {
        Field passesField = null;
        Field inputsField = null;
        boolean ok = false;
        try {
            passesField = PostChain.class.getDeclaredField("passes");
            passesField.setAccessible(true);
            inputsField = PostPass.class.getDeclaredField("inputs");
            inputsField.setAccessible(true);
            ok = true;
        } catch (Throwable ignored) {
            passesField = null;
            inputsField = null;
            ok = false;
        }
        POST_CHAIN_PASSES_FIELD = passesField;
        POST_PASS_INPUTS_FIELD = inputsField;
        REFLECTION_AVAILABLE = ok;
    }

    private PostEffectDepthInspector() {}

    /**
     * Returns whether reflection access to {@code PostChain.passes} and {@code PostPass.inputs}
     * succeeded on the current runtime.
     */
    public static boolean isReflectionAvailable() {
        return REFLECTION_AVAILABLE;
    }

    /**
     * Returns {@code true} if any active {@link PostChain} in {@code appliedPostEffects} reads
     * {@link PostChain#MAIN_TARGET_ID}'s depth buffer, or if inspection cannot prove otherwise.
     *
     * <p>An empty list returns {@code false} immediately without touching reflection.</p>
     */
    public static boolean anyPostEffectReadsMainDepth(List<PostChain> appliedPostEffects) {
        return anyPostEffectReadsMainDepth(appliedPostEffects, REFLECTION_AVAILABLE);
    }

    /**
     * Package-private testable overload allowing deterministic verification of reflection-failure
     * conservative fallback behavior.
     */
    static boolean anyPostEffectReadsMainDepth(
            List<PostChain> appliedPostEffects,
            boolean reflectionAvailable) {
        if (appliedPostEffects == null) {
            return true;
        }
        if (appliedPostEffects.isEmpty()) {
            return false;
        }
        if (!reflectionAvailable || POST_CHAIN_PASSES_FIELD == null || POST_PASS_INPUTS_FIELD == null) {
            return true;
        }
        try {
            for (int i = 0, n = appliedPostEffects.size(); i < n; i++) {
                PostChain chain = appliedPostEffects.get(i);
                if (chainReadsMainDepth(chain)) {
                    return true;
                }
            }
            return false;
        } catch (Throwable ignored) {
            return true;
        }
    }

    @SuppressWarnings("unchecked")
    private static boolean chainReadsMainDepth(PostChain chain) throws IllegalAccessException {
        if (chain == null) {
            return true;
        }
        Object rawPasses = POST_CHAIN_PASSES_FIELD.get(chain);
        if (!(rawPasses instanceof List<?> passes)) {
            return true;
        }
        for (int i = 0, n = passes.size(); i < n; i++) {
            Object rawPass = passes.get(i);
            if (!(rawPass instanceof PostPass pass)) {
                return true;
            }
            Object rawInputs = POST_PASS_INPUTS_FIELD.get(pass);
            if (!(rawInputs instanceof List<?> inputs)) {
                return true;
            }
            if (inputsReadMainDepth((List<Object>) inputs)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks a list of {@link PostPass.Input} entries for any reader of
     * {@link PostChain#MAIN_TARGET_ID}'s depth buffer. Conservative on {@code null} or unknown
     * {@link PostPass.Input} implementations.
     */
    static boolean inputsReadMainDepth(List<?> inputs) {
        if (inputs == null) {
            return true;
        }
        for (int i = 0, n = inputs.size(); i < n; i++) {
            Object item = inputs.get(i);
            if (!(item instanceof PostPass.Input input) || inputReadsMainDepth(input)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Evaluates a single {@link PostPass.Input}.
     * <ul>
     *   <li>{@link PostPass.TargetInput}: {@code true} iff {@code depthBuffer() && PostChain.MAIN_TARGET_ID.equals(targetId())}.</li>
     *   <li>{@link PostPass.TextureInput}: {@code false} (samples a static texture resource, never main depth).</li>
     *   <li>{@code null} or unknown {@link PostPass.Input}: conservatively {@code true}.</li>
     * </ul>
     */
    public static boolean inputReadsMainDepth(PostPass.Input input) {
        if (input instanceof PostPass.TargetInput targetInput) {
            return targetInput.depthBuffer()
                    && PostChain.MAIN_TARGET_ID.equals(targetInput.targetId());
        }
        if (input instanceof PostPass.TextureInput) {
            return false;
        }
        return true;
    }
}

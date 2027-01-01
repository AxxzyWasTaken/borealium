package org.aurora.borealium.signopt;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.AbstractSignRenderer;
import net.minecraft.client.renderer.blockentity.state.SignRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.phys.Vec3;

/**
 * Helper invoked by {@code AbstractSignRendererFastPathMixin} to perform sign text extraction
 * pruning (empty/distant faces) and submission with exact back-face culling, cached line layouts,
 * and blank-line skipping.
 */
public final class SignFastPathHelper {
    private static final int FULL_BRIGHT_LIGHT = 15728880;
    private static final int BLACK_TEXT_COLOR = DyeColor.BLACK.getTextColor();

    private SignFastPathHelper() {}

    /**
     * Prunes empty and beyond-distance sign text faces right after vanilla
     * {@code AbstractSignRenderer.extractRenderState} completes.
     */
    public static void pruneExtractedSignState(SignRenderState state, Vec3 cameraPos) {
        if (state == null) {
            return;
        }
        boolean filtered = state.isTextFilteringEnabled;
        if (state.frontText != null && SignTextLineCache.isDefinitelyEmpty(state.frontText, filtered)) {
            state.frontText = null;
            SignFastPathConfig.recordEmptyFaceSkipped();
        }
        if (state.backText != null && SignTextLineCache.isDefinitelyEmpty(state.backText, filtered)) {
            state.backText = null;
            SignFastPathConfig.recordEmptyFaceSkipped();
        }
        if (state.frontText == null && state.backText == null) {
            state.drawOutline = false;
            return;
        }
        if (cameraPos != null
                && !isPlayerScopingSafe()
                && !SignFaceCulling.isWithinTextDistance(
                        state.blockPos, cameraPos, SignFastPathConfig.maxTextDistanceSqr())) {
            state.frontText = null;
            state.backText = null;
            state.drawOutline = false;
            SignFastPathConfig.recordDistanceCulled();
            return;
        }
        if (state.drawOutline) {
            boolean frontGlow = state.frontText != null && state.frontText.hasGlowingText();
            boolean backGlow = state.backText != null && state.backText.hasGlowingText();
            if (!frontGlow && !backGlow) {
                state.drawOutline = false;
            }
        }
    }

    /**
     * Optimized replacement for {@code AbstractSignRenderer.submit}: applies distance culling,
     * exact per-face back-face culling, cached line splitting/width lookup, and blank-line skipping.
     */
    public static void submitSignOptimized(
            Font font,
            SignRenderState state,
            PoseStack poseStack,
            SubmitNodeCollector collector,
            CameraRenderState cameraRenderState
    ) {
        SignText front = state.frontText;
        SignText back = state.backText;
        if (front == null && back == null) {
            return;
        }

        Vec3 camPos = cameraRenderState != null ? cameraRenderState.pos : null;
        if (camPos != null
                && !isPlayerScopingSafe()
                && !SignFaceCulling.isWithinTextDistance(
                        state.blockPos, camPos, SignFastPathConfig.maxTextDistanceSqr())) {
            SignFastPathConfig.recordDistanceCulled();
            return;
        }

        SignRenderState.SignTransformations transforms = state.transformations;
        if (front != null) {
            if (!SignFaceCulling.isFaceVisible(transforms, true, state.blockPos, camPos)) {
                SignFastPathConfig.recordFrontFaceCulled();
            } else {
                SignTextLineCache.CachedSignLines cached = SignTextLineCache.getOrCompute(
                        front, state.isTextFilteringEnabled, state.maxTextLineWidth, font);
                if (!cached.hasAnyText) {
                    SignFastPathConfig.recordEmptyFaceSkipped();
                } else {
                    poseStack.pushPose();
                    poseStack.mulPose(transforms.frontText());
                    submitCachedLines(state, poseStack, collector, front, cached);
                    poseStack.popPose();
                }
            }
        }

        if (back != null) {
            if (!SignFaceCulling.isFaceVisible(transforms, false, state.blockPos, camPos)) {
                SignFastPathConfig.recordBackFaceCulled();
            } else {
                SignTextLineCache.CachedSignLines cached = SignTextLineCache.getOrCompute(
                        back, state.isTextFilteringEnabled, state.maxTextLineWidth, font);
                if (!cached.hasAnyText) {
                    SignFastPathConfig.recordEmptyFaceSkipped();
                } else {
                    poseStack.pushPose();
                    poseStack.mulPose(transforms.backText());
                    submitCachedLines(state, poseStack, collector, back, cached);
                    poseStack.popPose();
                }
            }
        }
    }

    private static void submitCachedLines(
            SignRenderState state,
            PoseStack poseStack,
            SubmitNodeCollector collector,
            SignText signText,
            SignTextLineCache.CachedSignLines cached
    ) {
        int darkColor = AbstractSignRenderer.getDarkColor(signText);
        int lineHeight = state.textLineHeight;
        int halfTotalHeight = (4 * lineHeight) / 2;

        int textColor;
        int outlineColor;
        int lightCoords;
        if (signText.hasGlowingText()) {
            textColor = signText.getColor().getTextColor();
            boolean drawOutline = (textColor == BLACK_TEXT_COLOR) || state.drawOutline;
            outlineColor = drawOutline ? darkColor : 0;
            lightCoords = FULL_BRIGHT_LIGHT;
        } else {
            textColor = darkColor;
            outlineColor = 0;
            lightCoords = state.lightCoords;
        }

        FormattedCharSequence[] lines = cached.lines;
        float[] halfNegWidths = cached.halfNegWidths;
        boolean[] nonEmpty = cached.nonEmpty;
        for (int i = 0; i < lines.length; i++) {
            if (!nonEmpty[i]) {
                SignFastPathConfig.recordEmptyLineSkipped();
                continue;
            }
            collector.submitText(
                    poseStack,
                    halfNegWidths[i],
                    (float) (i * lineHeight - halfTotalHeight),
                    lines[i],
                    false,
                    Font.DisplayMode.POLYGON_OFFSET,
                    lightCoords,
                    textColor,
                    0,
                    outlineColor);
        }
    }

    private static boolean isPlayerScopingSafe() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc == null) {
                return false;
            }
            LocalPlayer player = mc.player;
            return player != null
                    && mc.options != null
                    && mc.options.getCameraType().isFirstPerson()
                    && player.isScoping();
        } catch (Throwable ignored) {
            return false;
        }
    }
}

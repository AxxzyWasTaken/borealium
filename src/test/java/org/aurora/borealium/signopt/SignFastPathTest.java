package org.aurora.borealium.signopt;

import com.mojang.blaze3d.font.GlyphInfo;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.SharedConstants;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.font.glyphs.BakedGlyph;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.AbstractSignRenderer;
import net.minecraft.client.renderer.blockentity.HangingSignRenderer;
import net.minecraft.client.renderer.blockentity.StandingSignRenderer;
import net.minecraft.client.renderer.blockentity.state.SignRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.state.properties.RotationSegment;
import net.minecraft.world.phys.Vec3;
import org.aurora.borealium.compat.BorealiumMixinPlugin;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.hudtext.PreparedTextEpoch;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

final class SignFastPathTest {

    private static final String MIXIN_BASE = "org.aurora.borealium.mixin";

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @BeforeEach
    void setUp() {
        SignFastPathConfig.resetDefaultsForTesting();
        SignFastPathConfig.resetCountersForTesting();
        SignTextLineCache.clearForTesting();
    }

    @AfterEach
    void tearDown() {
        SignFastPathConfig.resetDefaultsForTesting();
        SignFastPathConfig.resetCountersForTesting();
        SignTextLineCache.clearForTesting();
    }

    @Test
    void standingSignBackFaceCullingMatchesAll16RotationsAndAll4WallDirections() {
        BlockPos pos = new BlockPos(12, 64, -8);
        Vector3f expectedFront = new Vector3f();
        Vector3f expectedBack = new Vector3f();

        // All 16 standing sign rotation segments
        for (int seg = 0; seg < 16; seg++) {
            float yRot = RotationSegment.convertToDegrees(seg);
            SignRenderState.SignTransformations tx = StandingSignRenderer.TRANSFORMATIONS.freeTransformations(seg);
            assertTransformNormalsAndVisibility("standing[" + seg + "]", tx, yRot, pos, expectedFront, expectedBack);
        }

        // All 4 wall sign horizontal directions
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            float yRot = dir.toYRot();
            SignRenderState.SignTransformations tx = StandingSignRenderer.TRANSFORMATIONS.wallTransformation(dir);
            assertTransformNormalsAndVisibility("wall[" + dir + "]", tx, yRot, pos, expectedFront, expectedBack);
        }
    }

    @Test
    void hangingSignBackFaceCullingMatchesAll16CeilingRotationsAndAll4WallDirections() {
        BlockPos pos = new BlockPos(-4, 70, 22);
        Vector3f expectedFront = new Vector3f();
        Vector3f expectedBack = new Vector3f();

        for (int seg = 0; seg < 16; seg++) {
            float yRot = RotationSegment.convertToDegrees(seg);
            SignRenderState.SignTransformations tx = HangingSignRenderer.TRANSFORMATIONS.freeTransformations(seg);
            assertTransformNormalsAndVisibility("hangingCeiling[" + seg + "]", tx, yRot, pos, expectedFront, expectedBack);
        }

        for (Direction dir : Direction.Plane.HORIZONTAL) {
            float yRot = dir.toYRot();
            SignRenderState.SignTransformations tx = HangingSignRenderer.TRANSFORMATIONS.wallTransformation(dir);
            assertTransformNormalsAndVisibility("hangingWall[" + dir + "]", tx, yRot, pos, expectedFront, expectedBack);
        }
    }

    private static void assertTransformNormalsAndVisibility(
            String label,
            SignRenderState.SignTransformations tx,
            float yRot,
            BlockPos pos,
            Vector3f expectedFront,
            Vector3f expectedBack
    ) {
        SignFaceCulling.computeFaceNormal(yRot, true, expectedFront);
        SignFaceCulling.computeFaceNormal(yRot, false, expectedBack);

        // Verify exact normal direction parity against MC 26.3's real Transformation matrices
        Matrix4fc frontMat = tx.frontText().getMatrix();
        Vector3f actualFront = new Vector3f(frontMat.m20(), frontMat.m21(), frontMat.m22()).normalize();
        assertEquals(expectedFront.x, actualFront.x, 1.0e-4f, label + " front normal X mismatch");
        assertEquals(expectedFront.y, actualFront.y, 1.0e-4f, label + " front normal Y mismatch");
        assertEquals(expectedFront.z, actualFront.z, 1.0e-4f, label + " front normal Z mismatch");

        Matrix4fc backMat = tx.backText().getMatrix();
        Vector3f actualBack = new Vector3f(backMat.m20(), backMat.m21(), backMat.m22()).normalize();
        assertEquals(expectedBack.x, actualBack.x, 1.0e-4f, label + " back normal X mismatch");
        assertEquals(expectedBack.y, actualBack.y, 1.0e-4f, label + " back normal Y mismatch");
        assertEquals(expectedBack.z, actualBack.z, 1.0e-4f, label + " back normal Z mismatch");

        double fx = pos.getX() + frontMat.m30();
        double fy = pos.getY() + frontMat.m31();
        double fz = pos.getZ() + frontMat.m32();
        double bx = pos.getX() + backMat.m30();
        double by = pos.getY() + backMat.m31();
        double bz = pos.getZ() + backMat.m32();

        // Camera in front of front face: front visible, back culled
        Vec3 camInFront = new Vec3(fx + expectedFront.x * 3.0, fy, fz + expectedFront.z * 3.0);
        assertTrue(SignFaceCulling.isFaceVisible(tx, true, pos, camInFront), label + " front should be visible");
        assertFalse(SignFaceCulling.isFaceVisible(tx, false, pos, camInFront), label + " back should be culled");

        // Camera behind front face (facing back face): front culled, back visible
        Vec3 camBehind = new Vec3(bx + expectedBack.x * 3.0, by, bz + expectedBack.z * 3.0);
        assertFalse(SignFaceCulling.isFaceVisible(tx, true, pos, camBehind), label + " front should be culled");
        assertTrue(SignFaceCulling.isFaceVisible(tx, false, pos, camBehind), label + " back should be visible");

        // Camera on the exact plane (grazing angle): fail-open so edge views never flicker
        Vec3 camOnFrontPlane = new Vec3(fx, fy + 2.0, fz);
        assertTrue(SignFaceCulling.isFaceVisible(tx, true, pos, camOnFrontPlane), label + " grazing front must stay visible");

        // Yaw helper parity
        assertTrue(SignFaceCulling.isFaceVisibleByYaw(yRot, true, fx, fy, fz, camInFront.x, camInFront.y, camInFront.z));
        assertFalse(SignFaceCulling.isFaceVisibleByYaw(yRot, false, bx, by, bz, camInFront.x, camInFront.y, camInFront.z));
    }

    @Test
    void identityAndNullTransformsFailOpenForModdedSigns() {
        BlockPos pos = new BlockPos(0, 64, 0);
        Vec3 cam = new Vec3(0, 64, -10);
        assertTrue(SignFaceCulling.isFaceVisible(null, true, pos, cam));
        assertTrue(SignFaceCulling.isFaceVisible(SignRenderState.SignTransformations.IDENTITY, true, pos, cam));
        assertTrue(SignFaceCulling.isFaceVisible(SignRenderState.SignTransformations.IDENTITY, false, pos, cam));
        assertTrue(SignFaceCulling.isFaceVisible(StandingSignRenderer.TRANSFORMATIONS.freeTransformations(0), true, pos, null));
    }

    @Test
    void distanceCullingAndConfigBoundsWorkCorrectly() {
        BlockPos pos = new BlockPos(0, 64, 0);
        double defaultMaxSqr = SignFastPathConfig.maxTextDistanceSqr();
        assertEquals(64.0 * 64.0, defaultMaxSqr, 1.0e-6);

        assertTrue(SignFaceCulling.isWithinTextDistance(pos, new Vec3(0.5, 64.5, 64.5), defaultMaxSqr));
        assertFalse(SignFaceCulling.isWithinTextDistance(pos, new Vec3(0.5, 64.5, 64.51), defaultMaxSqr));

        // Distance clamp [8, 256]
        SignFastPathConfig.setMaxTextDistanceForTesting(1.0);
        assertEquals(SignFastPathConfig.MIN_MAX_TEXT_DISTANCE, SignFastPathConfig.maxTextDistance());
        SignFastPathConfig.setMaxTextDistanceForTesting(999.0);
        assertEquals(SignFastPathConfig.MAX_MAX_TEXT_DISTANCE, SignFastPathConfig.maxTextDistance());

        // Opt-out toggles
        SignFastPathConfig.setEnabledForTesting(false);
        assertFalse(SignFastPathConfig.isEnabled());
        assertFalse(SignFastPathConfig.isFastOutlineEnabled());

        SignFastPathConfig.setEnabledForTesting(true);
        SignFastPathConfig.setFastOutlineForTesting(false);
        assertTrue(SignFastPathConfig.isEnabled());
        assertFalse(SignFastPathConfig.isFastOutlineEnabled());
    }

    @Test
    void emptySignDetectionAndLineCacheHitInvalidationWork() {
        // Empty SignText fast detection
        assertTrue(SignTextLineCache.isDefinitelyEmpty(null, false));
        assertTrue(SignTextLineCache.isDefinitelyEmpty(SignText.EMPTY, false));

        SignText allBlank = new SignText(
                List.of(
                        CommonComponents.EMPTY,
                        Component.literal(""),
                        Component.empty(),
                        Component.literal("")
                ),
                List.of(
                        CommonComponents.EMPTY,
                        CommonComponents.EMPTY,
                        CommonComponents.EMPTY,
                        CommonComponents.EMPTY
                ),
                DyeColor.BLACK,
                false
        );
        assertTrue(SignTextLineCache.isDefinitelyEmpty(allBlank, false));

        // Non-empty sign with 2 blank lines and 2 text lines
        List<Component> partialLines = List.of(
                Component.literal("Iron"),
                CommonComponents.EMPTY,
                Component.literal("Chest"),
                CommonComponents.EMPTY
        );
        SignText partial = new SignText(partialLines, partialLines, DyeColor.BLACK, false);
        assertFalse(SignTextLineCache.isDefinitelyEmpty(partial, false));

        // Component with sibling must NOT be treated as empty
        Component emptyWithSibling = Component.empty().append(Component.literal("x"));
        assertFalse(SignTextLineCache.isComponentDefinitelyEmpty(emptyWithSibling));

        AtomicInteger splitCalls = new AtomicInteger();
        SignTextLineCache.LineLayouter layouter = new SignTextLineCache.LineLayouter() {
            @Override
            public FormattedCharSequence splitFirstLine(Component component, int maxLineWidth) {
                splitCalls.incrementAndGet();
                return FormattedCharSequence.forward(component.getString(), Style.EMPTY);
            }

            @Override
            public int width(FormattedCharSequence sequence) {
                AtomicInteger chars = new AtomicInteger();
                sequence.accept((idx, style, cp) -> {
                    chars.incrementAndGet();
                    return true;
                });
                return chars.get() * 6;
            }
        };

        // First call -> cache miss; only the 2 non-empty lines invoke splitFirstLine
        SignTextLineCache.CachedSignLines first = SignTextLineCache.getOrCompute(partial, false, 90, layouter);
        assertTrue(first.hasAnyText);
        assertEquals(2, first.nonEmptyCount);
        assertTrue(first.nonEmpty[0]);
        assertFalse(first.nonEmpty[1]);
        assertTrue(first.nonEmpty[2]);
        assertFalse(first.nonEmpty[3]);
        assertEquals(-12.0f, first.halfNegWidths[0], 1.0e-5f); // 4 chars * 6px / -2
        assertEquals(-15.0f, first.halfNegWidths[2], 1.0e-5f); // 5 chars * 6px / -2
        assertEquals(2, splitCalls.get());
        assertEquals(1L, SignFastPathConfig.lineCacheMisses());
        assertEquals(0L, SignFastPathConfig.lineCacheHits());

        // Second call with same SignText -> cache hit, 0 new splits
        SignTextLineCache.CachedSignLines second = SignTextLineCache.getOrCompute(partial, false, 90, layouter);
        assertSame(first, second);
        assertEquals(2, splitCalls.get());
        assertEquals(1L, SignFastPathConfig.lineCacheHits());

        // Editing the sign produces a new SignText instance -> cache miss
        List<Component> editedLines = List.of(
                Component.literal("Iron"),
                Component.literal("Gold"),
                Component.literal("Chest"),
                CommonComponents.EMPTY
        );
        SignText edited = new SignText(editedLines, editedLines, DyeColor.BLACK, false);
        SignTextLineCache.CachedSignLines third = SignTextLineCache.getOrCompute(edited, false, 90, layouter);
        assertEquals(3, third.nonEmptyCount);
        assertEquals(2L, SignFastPathConfig.lineCacheMisses());

        // Font reload epoch bump invalidates cache
        PreparedTextEpoch.invalidateAll("test");
        SignTextLineCache.CachedSignLines afterReload = SignTextLineCache.getOrCompute(partial, false, 90, layouter);
        assertNotSame(first, afterReload);
        assertEquals(3L, SignFastPathConfig.lineCacheMisses());
    }

    @Test
    void pruneExtractedSignStateClearsEmptyAndBeyondDistanceFaces() {
        SignRenderState emptyState = new SignRenderState();
        emptyState.blockPos = new BlockPos(0, 64, 0);
        emptyState.frontText = SignText.EMPTY;
        emptyState.backText = SignText.EMPTY;
        emptyState.drawOutline = true;

        SignFastPathHelper.pruneExtractedSignState(emptyState, new Vec3(0.5, 64.5, 5.0));
        assertNull(emptyState.frontText);
        assertNull(emptyState.backText);
        assertFalse(emptyState.drawOutline);
        assertEquals(2L, SignFastPathConfig.emptyFacesSkipped());

        List<Component> farLines = List.of(
                Component.literal("Far"),
                CommonComponents.EMPTY,
                CommonComponents.EMPTY,
                CommonComponents.EMPTY
        );
        SignRenderState distantState = new SignRenderState();
        distantState.blockPos = new BlockPos(0, 64, 0);
        distantState.frontText = new SignText(farLines, farLines, DyeColor.BLACK, true);
        distantState.backText = SignText.EMPTY;
        distantState.drawOutline = true;

        SignFastPathHelper.pruneExtractedSignState(distantState, new Vec3(0.5, 64.5, 100.0));
        assertNull(distantState.frontText);
        assertNull(distantState.backText);
        assertFalse(distantState.drawOutline);
        assertEquals(1L, SignFastPathConfig.distanceCulled());
    }

    @Test
    void fastOutlineEmitsExactly4CardinalTapsPerVisibleGlyphAndSkipsSpaces() {
        AtomicInteger glyphLookups = new AtomicInteger();
        List<RecordedGlyph> created = new ArrayList<>();

        SignOutlineGlyphBridge bridge = (codePoint, style) -> {
            glyphLookups.incrementAndGet();
            if (codePoint == ' ') {
                return new FakeSpaceGlyph(4.0f);
            }
            return new FakeVisibleGlyph(6.0f, 1.0f, created);
        };

        // "A B" -> 2 visible chars + 1 space = 3 glyph lookups (vs 24 vanilla), 8 outline quads (vs 16 vanilla)
        FormattedCharSequence seq = FormattedCharSequence.forward("A B", Style.EMPTY);
        FastOutlinePreparedText prepared = FastOutlinePreparedText.prepare4xCardinals(
                bridge, seq, 10.0f, 20.0f, 0xFF00FF00);

        assertEquals(3, glyphLookups.get(), "Must look up each glyph exactly once (8x fewer than vanilla)");
        assertEquals(8, prepared.glyphCount(), "2 visible glyphs * 4 cardinal taps = 8 (50% fewer than 16 vanilla)");
        assertEquals(8, created.size());
        assertEquals(1L, SignFastPathConfig.fastOutlinesBuilt());

        // Verify exact 4 cardinal offsets for 'A' at (10, 20) with shadowOffset=1.0
        assertEquals(9.0f, created.get(0).x, 1.0e-5f);
        assertEquals(20.0f, created.get(0).y, 1.0e-5f);
        assertEquals(11.0f, created.get(1).x, 1.0e-5f);
        assertEquals(20.0f, created.get(1).y, 1.0e-5f);
        assertEquals(10.0f, created.get(2).x, 1.0e-5f);
        assertEquals(19.0f, created.get(2).y, 1.0e-5f);
        assertEquals(10.0f, created.get(3).x, 1.0e-5f);
        assertEquals(21.0f, created.get(3).y, 1.0e-5f);

        // Verify 'B' starts after 'A' (6px) + ' ' (4px) = x=20
        assertEquals(19.0f, created.get(4).x, 1.0e-5f);
        assertEquals(21.0f, created.get(5).x, 1.0e-5f);

        // Verify visit() dispatches all 8 glyphs and bounds() encompasses [9..26, 19..29]
        AtomicInteger visited = new AtomicInteger();
        prepared.visit(new Font.GlyphVisitor() {
            @Override
            public void acceptGlyph(TextRenderable.Styled glyph) {
                visited.incrementAndGet();
            }

            @Override
            public void acceptEffect(TextRenderable effect) {}
        });
        assertEquals(8, visited.get());

        ScreenRectangle bounds = prepared.bounds();
        assertNotNull(bounds);
        assertEquals(9, bounds.left());
        assertEquals(19, bounds.top());

        // Empty sequence -> 0 glyphs, null bounds
        FastOutlinePreparedText emptyPrepared = FastOutlinePreparedText.prepare4xCardinals(
                bridge, FormattedCharSequence.EMPTY, 0.0f, 0.0f, 0xFF000000);
        assertEquals(0, emptyPrepared.glyphCount());
        assertNull(emptyPrepared.bounds());
    }

    @Test
    void mixinPluginAndCompatMatrixAutoYieldSignFastPathOnlyForExternalSignMods() {
        String[] signMixins = {
                MIXIN_BASE + ".p2signopt.AbstractSignRendererFastPathMixin",
                MIXIN_BASE + ".p2signopt.SignOutlineFontMixin"
        };

        Set<String> noMods = Set.of();
        Set<String> withObeMoreCullingPolydium = Set.of(
                ModCompatMatrix.MOD_OBE,
                ModCompatMatrix.MOD_BETTER_BLOCK_ENTITIES,
                ModCompatMatrix.MOD_MORE_CULLING,
                ModCompatMatrix.MOD_POLYDIUM,
                ModCompatMatrix.MOD_SODIUM
        );
        Set<String> withSfPlus = Set.of(ModCompatMatrix.MOD_SF_PLUS);
        Set<String> withSignsFaster = Set.of(ModCompatMatrix.MOD_SIGNS_FASTER);

        for (String mixin : signMixins) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, noMods::contains));
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, withObeMoreCullingPolydium::contains),
                    mixin + " must stay active alongside obe/betterblockentities/moreculling/polydium");
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, withSfPlus::contains),
                    mixin + " must yield when sf-plus is loaded");
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, withSignsFaster::contains),
                    mixin + " must yield when signs-faster is loaded");
        }

        ModCompatMatrix matrix = ModCompatMatrix.detect(probeOf(withSfPlus), () -> false);
        assertTrue(matrix.sfPlusDetected());
        assertTrue(matrix.externalSignOptModDetected());
        assertTrue(matrix.companionMods().contains(ModCompatMatrix.MOD_SF_PLUS));
        assertTrue(matrix.snapshotMap().get(ModCompatMatrix.MOD_SF_PLUS));
    }

    @Test
    void mc263SignTargetMethodsExistWithExactSignatures() throws Exception {
        Method extract = AbstractSignRenderer.class.getDeclaredMethod(
                "extractRenderState",
                SignBlockEntity.class,
                SignRenderState.class,
                float.class,
                Vec3.class,
                ModelFeatureRenderer.CrumblingOverlay.class);
        assertNotNull(extract);

        Method submit = AbstractSignRenderer.class.getDeclaredMethod(
                "submit",
                SignRenderState.class,
                PoseStack.class,
                SubmitNodeCollector.class,
                CameraRenderState.class);
        assertNotNull(submit);

        Method prepare8x = Font.class.getDeclaredMethod(
                "prepare8xTextOutline",
                FormattedCharSequence.class,
                float.class,
                float.class,
                int.class);
        assertNotNull(prepare8x);

        Method getGlyph = Font.class.getDeclaredMethod("getGlyph", int.class, Style.class);
        assertNotNull(getGlyph);
    }

    private static ModCompatMatrix.ModProbe probeOf(Set<String> loaded) {
        return new ModCompatMatrix.ModProbe() {
            @Override
            public boolean isModLoaded(String modId) {
                return loaded.contains(modId);
            }

            @Override
            public Optional<String> getModVersion(String modId) {
                return loaded.contains(modId) ? Optional.of("1.0.0") : Optional.empty();
            }
        };
    }

    private record RecordedGlyph(float x, float y, int color, Style style) implements TextRenderable.Styled {
        @Override public void render(Matrix4fc pose, VertexConsumer consumer, int light, boolean flat) {}
        @Override public RenderType renderType(Font.DisplayMode mode) { return null; }
        @Override public GpuTextureView textureView() { return null; }
        @Override public RenderPipeline guiPipeline() { return null; }
        @Override public float left() { return x; }
        @Override public float top() { return y; }
        @Override public float right() { return x + 5.0f; }
        @Override public float bottom() { return y + 8.0f; }
        @Override public Style style() { return style; }
    }

    private record FakeSpaceGlyph(float advance) implements BakedGlyph {
        @Override public GlyphInfo info() { return GlyphInfo.simple(advance); }
        @Override
        public TextRenderable.Styled createGlyph(
                float x, float y, int color, int shadowColor, Style style, float boldOffset, float shadowOffset) {
            return null;
        }
    }

    private record FakeVisibleGlyph(float advance, float shadowOffset, List<RecordedGlyph> sink) implements BakedGlyph {
        @Override
        public GlyphInfo info() {
            return new GlyphInfo() {
                @Override public float getAdvance() { return advance; }
                @Override public float getShadowOffset() { return shadowOffset; }
            };
        }

        @Override
        public TextRenderable.Styled createGlyph(
                float x, float y, int color, int shadowColor, Style style, float boldOffset, float shadowOffset) {
            RecordedGlyph glyph = new RecordedGlyph(x, y, color, style);
            sink.add(glyph);
            return glyph;
        }
    }
}

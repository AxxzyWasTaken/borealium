package org.aurora.borealium.renderopt;

import com.mojang.blaze3d.framegraph.FramePass;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.resource.ResourceHandle;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.renderer.PostChain;
import net.minecraft.client.renderer.PostPass;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

final class PostEffectDepthInspectorTest {

    @Test
    void reflectionMetadataIsAvailableOnMc263() {
        assertTrue(PostEffectDepthInspector.isReflectionAvailable());
    }

    @Test
    void emptyAndNullAppliedPostEffectsBehaveCorrectly() {
        assertFalse(PostEffectDepthInspector.anyPostEffectReadsMainDepth(List.of()));
        assertFalse(PostEffectDepthInspector.anyPostEffectReadsMainDepth(List.of(), false));
        assertTrue(PostEffectDepthInspector.anyPostEffectReadsMainDepth(null));
    }

    @Test
    void individualPostPassInputsClassifyMainDepthReadersConservatively() {
        // Direct reader of minecraft:main depth buffer -> true
        PostPass.Input mainDepth = new PostPass.TargetInput(
                "DepthSampler", PostChain.MAIN_TARGET_ID, true, false);
        assertTrue(PostEffectDepthInspector.inputReadsMainDepth(mainDepth));

        // Color-only reader of minecraft:main -> false
        PostPass.Input mainColor = new PostPass.TargetInput(
                "InSampler", PostChain.MAIN_TARGET_ID, false, false);
        assertFalse(PostEffectDepthInspector.inputReadsMainDepth(mainColor));

        // Depth reader of a non-main internal target -> false
        PostPass.Input otherDepth = new PostPass.TargetInput(
                "AuxDepth", Identifier.withDefaultNamespace("swap"), true, false);
        assertFalse(PostEffectDepthInspector.inputReadsMainDepth(otherDepth));

        // Static texture input -> false
        PostPass.Input texInput = new PostPass.TextureInput("NoiseSampler", null, 64, 64, true);
        assertFalse(PostEffectDepthInspector.inputReadsMainDepth(texInput));

        // Null or unknown custom PostPass.Input -> conservatively true
        assertTrue(PostEffectDepthInspector.inputReadsMainDepth(null));
        PostPass.Input customModInput = new PostPass.Input() {
            @Override
            public void addToPass(FramePass pass, Map<Identifier, ResourceHandle<RenderTarget>> targets) {}

            @Override
            public GpuTextureView texture(Map<Identifier, ResourceHandle<RenderTarget>> targets) {
                return null;
            }

            @Override
            public String samplerName() {
                return "CustomSampler";
            }

            @Override
            public boolean bilinear() {
                return false;
            }
        };
        assertTrue(PostEffectDepthInspector.inputReadsMainDepth(customModInput));
    }

    @Test
    void fullPostChainInspectionDetectsMainDepthReadersAndFallsBackWhenReflectionUnavailable() throws Exception {
        PostPass colorOnlyPass = fakePostPass(List.of(
                new PostPass.TargetInput("InSampler", PostChain.MAIN_TARGET_ID, false, false),
                new PostPass.TargetInput("AuxDepth", Identifier.withDefaultNamespace("aux"), true, false),
                new PostPass.TextureInput("Lut", null, 16, 16, false)));
        PostPass depthReadingPass = fakePostPass(List.of(
                new PostPass.TargetInput("InSampler", PostChain.MAIN_TARGET_ID, false, false),
                new PostPass.TargetInput("MainDepth", PostChain.MAIN_TARGET_ID, true, false)));

        PostChain colorChain = fakePostChain("test_color_only", List.of(colorOnlyPass));
        PostChain depthChain = fakePostChain("test_depth_reader", List.of(colorOnlyPass, depthReadingPass));

        assertFalse(PostEffectDepthInspector.anyPostEffectReadsMainDepth(List.of(colorChain)));
        assertTrue(PostEffectDepthInspector.anyPostEffectReadsMainDepth(List.of(depthChain)));
        assertTrue(PostEffectDepthInspector.anyPostEffectReadsMainDepth(List.of(colorChain, depthChain)));

        // Null entry inside list -> conservative true
        assertTrue(PostEffectDepthInspector.anyPostEffectReadsMainDepth(Collections.singletonList(null)));

        // Reflection-disabled fallback -> conservative true whenever appliedPostEffects is non-empty
        assertTrue(PostEffectDepthInspector.anyPostEffectReadsMainDepth(List.of(colorChain), false));
    }

    private static PostPass fakePostPass(List<PostPass.Input> inputs) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field unsafeField = unsafeClass.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Object unsafe = unsafeField.get(null);
        Method allocateInstance = unsafeClass.getMethod("allocateInstance", Class.class);
        PostPass pass = (PostPass) allocateInstance.invoke(unsafe, PostPass.class);
        Field inputsField = PostPass.class.getDeclaredField("inputs");
        inputsField.setAccessible(true);
        inputsField.set(pass, inputs);
        return pass;
    }

    private static PostChain fakePostChain(String name, List<PostPass> passes) throws Exception {
        Constructor<PostChain> ctor = PostChain.class.getDeclaredConstructor(
                Identifier.class,
                List.class,
                Map.class,
                Set.class,
                net.minecraft.client.renderer.Projection.class,
                net.minecraft.client.renderer.ProjectionMatrixBuffer.class);
        ctor.setAccessible(true);
        return ctor.newInstance(
                Identifier.fromNamespaceAndPath("borealium", name),
                passes,
                Map.of(),
                Set.of(PostChain.MAIN_TARGET_ID),
                null,
                null);
    }
}

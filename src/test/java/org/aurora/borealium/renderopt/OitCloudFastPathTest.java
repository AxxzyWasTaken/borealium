package org.aurora.borealium.renderopt;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.oit.OitStage;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

final class OitCloudFastPathTest {

    @Test
    void oitCompositeUsesCoeffSamplerNamesNotTransmittance() throws Exception {
        assertEquals("Coeff0", OitCloudFastPath.oitCoeffUniformName(0));
        assertEquals("Coeff1", OitCloudFastPath.oitCoeffUniformName(1));
        assertEquals("Coeff2", OitCloudFastPath.oitCoeffUniformName(2));
        assertEquals("Coeff3", OitCloudFastPath.oitCoeffUniformName(3));

        Path mixinPath = Path.of("src/main/java/org/aurora/borealium/mixin/renderopt/LevelRendererOitOptMixin.java");
        String source = Files.readString(mixinPath);
        assertFalse(
                source.contains("\"Transmittance\""),
                "LevelRendererOitOptMixin must bind Coeff0..CoeffN (not Transmittance0..N) for OIT_COMPOSITE");
        assertTrue(
                source.contains("OitCloudFastPath.oitCoeffUniformName("),
                "LevelRendererOitOptMixin should bind OIT_COMPOSITE transmittance targets via OitCloudFastPath.oitCoeffUniformName");
    }

    @Test
    void fastPathAFancyCloudPipelinesMatchVanillaCloudShadersAndReversedZState() {
        RenderPipeline vanillaClouds = RenderPipelines.CLOUDS;

        // Pass 1: depth-only pre-pass (WRITE_NONE, reversed-Z GREATER_THAN_OR_EQUAL, writeDepth=true)
        RenderPipeline depthPrepass = OitCloudFastPath.FANCY_CLOUDS_DEPTH_PREPASS;
        assertEquals(vanillaClouds.getShaders(), depthPrepass.getShaders());
        assertEquals(vanillaClouds.getBindGroupLayouts().size(), depthPrepass.getBindGroupLayouts().size());
        assertEquals(Set.copyOf(vanillaClouds.getBindGroupLayouts()), Set.copyOf(depthPrepass.getBindGroupLayouts()));
        assertEquals(PrimitiveTopology.QUADS, depthPrepass.getPrimitiveTopology());
        assertEquals(vanillaClouds.isCull(), depthPrepass.isCull());
        assertTrue(depthPrepass.isCull());

        assertEquals(1, depthPrepass.getColorTargetStates().size());
        ColorTargetState depthColorTarget = depthPrepass.getColorTargetStates().get(0);
        assertEquals(ColorTargetState.WRITE_NONE, depthColorTarget.writeMask());
        assertEquals(Optional.empty(), depthColorTarget.blendFunction());
        assertEquals(GpuFormat.RGBA8_UNORM, depthColorTarget.format());

        DepthStencilState depthPassDs = depthPrepass.getDepthStencilState();
        assertNotNull(depthPassDs);
        assertEquals(CompareOp.GREATER_THAN_OR_EQUAL, depthPassDs.depthTest());
        assertTrue(depthPassDs.writeDepth());

        // Pass 2: color pass (TRANSLUCENT, EQUAL, writeDepth=false)
        RenderPipeline colorPass = OitCloudFastPath.FANCY_CLOUDS_COLOR_PASS;
        assertEquals(vanillaClouds.getShaders(), colorPass.getShaders());
        assertEquals(vanillaClouds.getBindGroupLayouts().size(), colorPass.getBindGroupLayouts().size());
        assertEquals(Set.copyOf(vanillaClouds.getBindGroupLayouts()), Set.copyOf(colorPass.getBindGroupLayouts()));
        assertEquals(PrimitiveTopology.QUADS, colorPass.getPrimitiveTopology());
        assertEquals(vanillaClouds.isCull(), colorPass.isCull());
        assertTrue(colorPass.isCull());

        assertEquals(1, colorPass.getColorTargetStates().size());
        ColorTargetState colorTarget = colorPass.getColorTargetStates().get(0);
        assertEquals(ColorTargetState.WRITE_ALL, colorTarget.writeMask());
        assertEquals(Optional.of(BlendFunction.TRANSLUCENT), colorTarget.blendFunction());

        DepthStencilState colorPassDs = colorPass.getDepthStencilState();
        assertNotNull(colorPassDs);
        assertEquals(CompareOp.EQUAL, colorPassDs.depthTest());
        assertFalse(colorPassDs.writeDepth());
    }

    @Test
    void fastPathBVerifiesOitFlatCloudsNeverWritesDepthUnlikeFancyOitClouds() {
        assertTrue(OitCloudFastPath.isFlatCloudsDepthReadOnly());
        for (OitStage stage : OitStage.values()) {
            RenderPipeline flatStage = RenderPipelines.OIT_FLAT_CLOUDS.getPipeline(stage);
            assertNotNull(flatStage);
            DepthStencilState ds = flatStage.getDepthStencilState();
            assertNotNull(ds);
            assertFalse(ds.writeDepth(), "OIT_FLAT_CLOUDS must not write depth in stage " + stage);
            assertEquals(CompareOp.GREATER_THAN_OR_EQUAL, ds.depthTest());
        }

        // Contrast: OIT_CLOUDS DOES write depth during DEPTH_BOUNDS (which is why FANCY needs oitCloudDepth).
        DepthStencilState fancyDepthBoundsDs =
                RenderPipelines.OIT_CLOUDS.getPipeline(OitStage.DEPTH_BOUNDS).getDepthStencilState();
        assertNotNull(fancyDepthBoundsDs);
        assertTrue(fancyDepthBoundsDs.writeDepth());
    }

    @Test
    void killSwitchSystemPropertiesDefaultTrueAndRespectOverrides() {
        String[] keys = {
                "borealium.renderopt.hud3dDepthFusion",
                "borealium.renderopt.hud3dIntegrateSkip",
                "borealium.renderopt.oitFancyCloudsInMain",
                "borealium.renderopt.oitFastCloudsMainDepth"
        };
        String[] prev = new String[keys.length];
        for (int i = 0; i < keys.length; i++) {
            prev[i] = System.getProperty(keys[i]);
        }
        try {
            for (String key : keys) {
                System.clearProperty(key);
            }
            assertTrue(RenderOptConfig.isHud3dDepthFusionEnabled());
            assertTrue(RenderOptConfig.isHud3dIntegrateSkipEnabled());
            assertTrue(RenderOptConfig.isOitFancyCloudsInMainEnabled());
            assertTrue(RenderOptConfig.isOitFastCloudsMainDepthEnabled());

            for (String key : keys) {
                System.setProperty(key, "false");
            }
            assertFalse(RenderOptConfig.isHud3dDepthFusionEnabled());
            assertFalse(RenderOptConfig.isHud3dIntegrateSkipEnabled());
            assertFalse(RenderOptConfig.isOitFancyCloudsInMainEnabled());
            assertFalse(RenderOptConfig.isOitFastCloudsMainDepthEnabled());
        } finally {
            for (int i = 0; i < keys.length; i++) {
                if (prev[i] == null) {
                    System.clearProperty(keys[i]);
                } else {
                    System.setProperty(keys[i], prev[i]);
                }
            }
        }
    }
}

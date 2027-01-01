package org.aurora.borealium.compat;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

final class BorealiumMixinPluginTest {

    private static final String BASE = "org.aurora.borealium.mixin";

    @Test
    void unconditionallySkipsCutAndUnsafeMixinsEvenWithoutCompanionMods() {
        Set<String> noMods = Set.of();

        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".p2uma.SDLEventHandlerMixin", noMods::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".t6.VulkanHiZMixin", noMods::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".t6.LevelRendererHiZMixin", noMods::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".p2vk.GameRendererGuiDepthMixin", noMods::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".p2vk.GuiRendererDepthMixin", noMods::contains));
    }

    @Test
    void skipsP2HiZAndT8EntityMixinsWhenPolydiumIsLoaded() {
        Set<String> withPolydium = Set.of(BorealiumMixinPlugin.POLYDIUM_MOD_ID);
        Set<String> noMods = Set.of();

        // p2hiz.* skipped under polydium, allowed when absent
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".p2hiz.LevelRendererSoftwareHiZMixin", withPolydium::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".p2hiz.LevelRendererSoftwareHiZMixin", noMods::contains));

        // t4 MappedStagingBufferMixin skipped under polydium (Polydium owns staging uploads), allowed when absent
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".t4.MappedStagingBufferMixin", withPolydium::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".t4.MappedStagingBufferMixin", noMods::contains));

        // t8 entity & block-entity mixins skipped under polydium, allowed when absent
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".t8.EntityRendererMixin", withPolydium::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".t8.BlockEntityRenderDispatcherMixin", withPolydium::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".t8.EntityRendererMixin", noMods::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".t8.BlockEntityRenderDispatcherMixin", noMods::contains));

        // Polydium-safe mixins stay active under polydium
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".p2sched.ChunkBuilderClusterMixin", withPolydium::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".t7.DefaultChunkRendererMixin", withPolydium::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".t8.RenderSectionManagerMixin", withPolydium::contains));

        // Sodium-gated p2sched hardening mixins require sodium and stay active under polydium + sodium
        Set<String> withSodium = Set.of(BorealiumMixinPlugin.SODIUM_MOD_ID);
        Set<String> withPolydiumAndSodium = Set.of(BorealiumMixinPlugin.POLYDIUM_MOD_ID, BorealiumMixinPlugin.SODIUM_MOD_ID);
        for (String mixin : new String[] {
                BASE + ".p2sched.NativeBufferReferenceMixin",
                BASE + ".p2sched.VKIndirectDrawBatchDeleteMixin",
                BASE + ".p2sched.VKMultiDrawBatchDeleteMixin"
        }) {
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, noMods::contains));
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, withPolydium::contains));
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, withSodium::contains));
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, withPolydiumAndSodium::contains));
        }
    }

    @Test
    void skipsT8EntityMixinsWhenEntityCullingModIsLoaded() {
        Set<String> withEntityCulling = Set.of(BorealiumMixinPlugin.ENTITY_CULLING_MOD_ID);

        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".t8.EntityRendererMixin", withEntityCulling::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".t8.BlockEntityRenderDispatcherMixin", withEntityCulling::contains));
        // Unrelated t8/p2hiz mixins remain enabled under entityculling alone
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".t8.RenderSectionManagerMixin", withEntityCulling::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".p2hiz.LevelRendererSoftwareHiZMixin", withEntityCulling::contains));
    }

    @Test
    void preservesExistingCompanionCompatGuards() {
        Set<String> withParticleCore = Set.of(BorealiumMixinPlugin.PARTICLE_CORE_MOD_ID);
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".p2uma.SingleQuadParticleMixin", withParticleCore::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".t8.QuadParticleGroupMixin", withParticleCore::contains));

        Set<String> withSgVulkanite = Set.of(BorealiumMixinPlugin.SGVULKANITE_MOD_ID);
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".p2uma.SingleQuadParticleMixin", withSgVulkanite::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".t8.QuadParticleGroupMixin", withSgVulkanite::contains));

        Set<String> withBlindspot = Set.of(BorealiumMixinPlugin.BLINDSPOT_MOD_ID);
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(BASE + ".p2uma.RenderTypeFeatureRendererMixin", withBlindspot::contains));
    }

    @Test
    void skipsLinuxCentralProcessorMixinWhenC2meIsLoaded() {
        String lcpMixin = BASE + ".chunkload.LinuxCentralProcessorMixin";
        Set<String> withC2me = Set.of(BorealiumMixinPlugin.C2ME_MOD_ID);
        Set<String> noMods = Set.of();

        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(lcpMixin, withC2me::contains),
                "LinuxCentralProcessorMixin must be skipped when c2me is loaded to avoid early-load errors");

        // On Linux without c2me (and with OSHI not yet loaded in this test JVM), the mixin is eligible
        boolean isLinux = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("linux");
        assertEquals(isLinux, BorealiumMixinPlugin.shouldApplyMixin(lcpMixin, noMods::contains));
    }

    @Test
    void cpuOptMicroTaxMixinsStandDownUnderBadOptimizationsOrBlindspot() {
        String[] microTaxMixins = {
                BASE + ".cpuopt.LightmapCacheMixin",
                BASE + ".cpuopt.EntityRenderDispatcherCacheMixin",
                BASE + ".cpuopt.BlockEntityRenderDispatcherCacheMixin",
                BASE + ".cpuopt.PlayerSocialManagerCacheMixin",
                BASE + ".cpuopt.QuadrupedModelLimbMixin",
                BASE + ".cpuopt.DebugRendererFastPathMixin",
                BASE + ".cpuopt.ToastManagerFastPathMixin",
                BASE + ".cpuopt.UnclassifiedFutureMicroTaxMixin"
        };

        Set<String> noMods = Set.of();
        Set<String> withPolydiumAndSodium = Set.of(
                BorealiumMixinPlugin.POLYDIUM_MOD_ID,
                BorealiumMixinPlugin.SODIUM_MOD_ID,
                BorealiumMixinPlugin.FABRIC_FLUIDS_MOD_ID);
        Set<String> withBadOpt = Set.of(BorealiumMixinPlugin.BADOPTIMIZATIONS_MOD_ID);
        Set<String> withBlindspot = Set.of(BorealiumMixinPlugin.BLINDSPOT_MOD_ID);
        Set<String> withBoth = Set.of(
                BorealiumMixinPlugin.BADOPTIMIZATIONS_MOD_ID,
                BorealiumMixinPlugin.BLINDSPOT_MOD_ID);

        for (String mixin : microTaxMixins) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, noMods::contains),
                    mixin + " must apply in standalone Borealium");
            boolean redundantUnderPolydium = mixin.endsWith(".EntityRenderDispatcherCacheMixin")
                    || mixin.endsWith(".BlockEntityRenderDispatcherCacheMixin");
            assertEquals(!redundantUnderPolydium,
                    BorealiumMixinPlugin.shouldApplyMixin(mixin, withPolydiumAndSodium::contains),
                    mixin + " Polydium coexistence gate mismatch");
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, withBadOpt::contains),
                    mixin + " must stand down when badoptimizations is loaded");
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, withBlindspot::contains),
                    mixin + " must stand down when blindspot is loaded");
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, withBoth::contains),
                    mixin + " must stand down when both badoptimizations and blindspot are loaded");
        }
    }

    @Test
    void cpuOptSodiumAndFluidAllocCachesGateOnTargetsAndStayActiveWithBadOptOrBlindspot() {
        String blockRenderer = BASE + ".cpuopt.BlockRendererAllocCacheMixin";
        String fluidRenderer = BASE + ".cpuopt.FluidRendererImplAllocCacheMixin";
        String colorProviders = BASE + ".cpuopt.FabricColorProvidersAllocCacheMixin";
        String fluidRendering = BASE + ".cpuopt.FluidRenderingImplAllocCacheMixin";

        Set<String> noMods = Set.of();
        Set<String> sodiumOnly = Set.of(BorealiumMixinPlugin.SODIUM_MOD_ID);
        Set<String> fluidsOnly = Set.of(BorealiumMixinPlugin.FABRIC_FLUIDS_MOD_ID);
        Set<String> fullPackWithBadOptAndBlindspot = Set.of(
                BorealiumMixinPlugin.SODIUM_MOD_ID,
                BorealiumMixinPlugin.FABRIC_FLUIDS_MOD_ID,
                BorealiumMixinPlugin.POLYDIUM_MOD_ID,
                BorealiumMixinPlugin.BADOPTIMIZATIONS_MOD_ID,
                BorealiumMixinPlugin.BLINDSPOT_MOD_ID);

        // Absent dependencies -> gated off cleanly
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(blockRenderer, noMods::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(fluidRenderer, noMods::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(colorProviders, noMods::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(fluidRendering, noMods::contains));

        // Sodium only: BlockRenderer active, Fabric-fluid mixins off
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(blockRenderer, sodiumOnly::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(fluidRenderer, sodiumOnly::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(colorProviders, sodiumOnly::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(fluidRendering, sodiumOnly::contains));

        // Fabric fluids only: FluidRenderingImpl active, Sodium mixins off
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(blockRenderer, fluidsOnly::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(fluidRenderer, fluidsOnly::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(colorProviders, fluidsOnly::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(fluidRendering, fluidsOnly::contains));

        // Full modpack with badoptimizations + blindspot (no Polydium): all 4 alloc caches stay active
        Set<String> packWithoutPolydium = Set.of(
                BorealiumMixinPlugin.SODIUM_MOD_ID,
                BorealiumMixinPlugin.FABRIC_FLUIDS_MOD_ID,
                BorealiumMixinPlugin.BADOPTIMIZATIONS_MOD_ID,
                BorealiumMixinPlugin.BLINDSPOT_MOD_ID);
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(blockRenderer, packWithoutPolydium::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(fluidRenderer, packWithoutPolydium::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(colorProviders, packWithoutPolydium::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(fluidRendering, packWithoutPolydium::contains));

        // Full modpack WITH Polydium: BlockRenderer & FluidRendererImpl stand down (Polydium owns them),
        // while FabricColorProviders & FluidRenderingImpl stay active
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(blockRenderer, fullPackWithBadOptAndBlindspot::contains));
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(fluidRenderer, fullPackWithBadOptAndBlindspot::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(colorProviders, fullPackWithBadOptAndBlindspot::contains));
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(fluidRendering, fullPackWithBadOptAndBlindspot::contains));
    }

    @Test
    void leafDemotionMixinRequiresSodiumStandsDownForSodiumLeafCullingAndCoexistsWithOptiLeavesAndMoreCulling() {
        String leafMixin = BASE + ".t3.BlockRendererLeafDemotionMixin";
        Set<String> noMods = Set.of();
        Set<String> withSodium = Set.of(BorealiumMixinPlugin.SODIUM_MOD_ID);
        Set<String> withSodiumLeafCulling = Set.of(
                BorealiumMixinPlugin.SODIUM_MOD_ID,
                BorealiumMixinPlugin.SODIUM_LEAF_CULLING_MOD_ID
        );
        Set<String> withOptiLeavesAndMoreCulling = Set.of(
                BorealiumMixinPlugin.SODIUM_MOD_ID,
                ModCompatMatrix.MOD_OPTILEAVES,
                ModCompatMatrix.MOD_MORE_CULLING,
                BorealiumMixinPlugin.POLYDIUM_MOD_ID
        );

        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(leafMixin, noMods::contains),
                "BlockRendererLeafDemotionMixin requires sodium");
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(leafMixin, withSodium::contains),
                "BlockRendererLeafDemotionMixin must apply when sodium is loaded");
        assertFalse(BorealiumMixinPlugin.shouldApplyMixin(leafMixin, withSodiumLeafCulling::contains),
                "BlockRendererLeafDemotionMixin must stand down when sodiumleafculling is loaded");
        assertTrue(BorealiumMixinPlugin.shouldApplyMixin(leafMixin, withOptiLeavesAndMoreCulling::contains),
                "BlockRendererLeafDemotionMixin must coexist cleanly with optileaves, moreculling, and polydium");
    }

    @Test
    void gatesGpuDrivenMixinsOnSodiumAndStandsDownUnderPolydium() {
        Set<String> noMods = Set.of();
        Set<String> withSodium = Set.of(BorealiumMixinPlugin.SODIUM_MOD_ID);
        Set<String> withPolydium = Set.of(BorealiumMixinPlugin.POLYDIUM_MOD_ID);
        Set<String> withPolydiumAndSodium = Set.of(
                BorealiumMixinPlugin.POLYDIUM_MOD_ID,
                BorealiumMixinPlugin.SODIUM_MOD_ID
        );

        String[] vanillaGpuDriven = {
                BASE + ".gpudriven.VulkanCommandEncoderGpuDrivenMixin",
                BASE + ".gpudriven.VulkanRenderPassGpuDrivenMixin",
                BASE + ".gpudriven.FrontendRenderPassGpuDrivenMixin",
                BASE + ".gpudriven.VulkanGpuTextureGpuDrivenMixin",
                BASE + ".gpudriven.LevelRendererGpuDrivenMixin"
        };
        String[] sodiumGpuDriven = {
                BASE + ".gpudriven.BuiltSectionMeshPartsGpuDrivenMixin",
                BASE + ".gpudriven.ChunkRenderListGpuDrivenMixin",
                BASE + ".gpudriven.DefaultChunkRendererGpuDrivenMixin",
                BASE + ".gpudriven.RenderRegionGpuDrivenMixin",
                BASE + ".gpudriven.RenderRegionManagerGpuDrivenMixin",
                BASE + ".gpudriven.SectionRenderDataStorageGpuDrivenMixin",
                BASE + ".gpudriven.SodiumWorldRendererGpuDrivenMixin"
        };

        for (String mixin : vanillaGpuDriven) {
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, noMods::contains));
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, withSodium::contains));
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, withPolydium::contains));
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, withPolydiumAndSodium::contains));
        }

        for (String mixin : sodiumGpuDriven) {
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, noMods::contains));
            assertTrue(BorealiumMixinPlugin.shouldApplyMixin(mixin, withSodium::contains));
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, withPolydium::contains));
            assertFalse(BorealiumMixinPlugin.shouldApplyMixin(mixin, withPolydiumAndSodium::contains));
        }
    }

    @Test
    void verifyGpuDrivenMixinAppliedRequiresInterfacesAndWovenHookCallSites() {
        // 1. Interface-only mixin (FrontendRenderPassGpuDrivenMixin)
        String frontendMixin = BASE + ".gpudriven.FrontendRenderPassGpuDrivenMixin";
        ClassNode empty = new ClassNode();
        assertFalse(BorealiumMixinPlugin.verifyGpuDrivenMixinApplied(frontendMixin, empty));
        empty.interfaces = List.of("org/aurora/borealium/gpudriven/GpuDrivenRenderPassAccess");
        assertTrue(BorealiumMixinPlugin.verifyGpuDrivenMixinApplied(frontendMixin, empty));

        // 2. Mixin with interface + multiple require=0 hooks (VulkanCommandEncoderGpuDrivenMixin)
        String encoderMixin = BASE + ".gpudriven.VulkanCommandEncoderGpuDrivenMixin";
        ClassNode encoderNode = new ClassNode();
        encoderNode.name = "com/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder";
        encoderNode.interfaces = List.of("org/aurora/borealium/gpudriven/VulkanCommandEncoderGpuDrivenAccess");

        // Handler methods merged into the class without any call site (require=0 missed target) -> MUST fail!
        MethodNode uncalledHandler = new MethodNode(Opcodes.ACC_PRIVATE, "handler$zba000$gpudriven$snapshotActiveAttachments", "()V", null, null);
        encoderNode.methods.add(uncalledHandler);
        assertFalse(BorealiumMixinPlugin.verifyGpuDrivenMixinApplied(encoderMixin, encoderNode),
                "Merged handler with zero call sites must not pass verification");

        // Weave 3 of 4 required hooks -> still MUST fail!
        MethodNode targetSubmit = new MethodNode(Opcodes.ACC_PUBLIC, "submit", "()V", null, null);
        targetSubmit.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, encoderNode.name, "handler$zba000$gpudriven$recordSubmittedTimelineIndex", "()V", false));
        targetSubmit.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, encoderNode.name, "handler$zba000$gpudriven$snapshotActiveAttachments", "()V", false));
        targetSubmit.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, encoderNode.name, "handler$zba000$gpudriven$clearSnapshotOnSubmitRenderPass", "()V", false));
        encoderNode.methods.add(targetSubmit);
        assertFalse(BorealiumMixinPlugin.verifyGpuDrivenMixinApplied(encoderMixin, encoderNode),
                "Missing even one required hook call site must fail verification");

        // Add the 4th hook call site -> now passes!
        targetSubmit.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, encoderNode.name, "handler$zba000$gpudriven$clearSnapshotOnDestroy", "()V", false));
        assertTrue(BorealiumMixinPlugin.verifyGpuDrivenMixinApplied(encoderMixin, encoderNode));

        // 3. Mixin with normal-pass @Redirect + @Inject hooks (DefaultChunkRendererGpuDrivenMixin)
        String chunkRendererMixin = BASE + ".gpudriven.DefaultChunkRendererGpuDrivenMixin";
        ClassNode chunkRendererNode = new ClassNode();
        chunkRendererNode.name = "net/caffeinemc/mods/sodium/client/render/chunk/DefaultChunkRenderer";
        MethodNode prep = new MethodNode(Opcodes.ACC_PUBLIC, "prepare", "()V", null, null);
        prep.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, chunkRendererNode.name, "handler$zba000$gpudriven$prepareHead", "()V", false));
        prep.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, chunkRendererNode.name, "redirect$zba000$gpudriven$skipCpuOpaquePrepare", "()V", false));
        prep.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, chunkRendererNode.name, "handler$zba000$gpudriven$restoreOpaqueShouldDraw", "()V", false));
        prep.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, chunkRendererNode.name, "handler$zba000$gpudriven$renderIndirectCountPass", "()V", false));
        chunkRendererNode.methods.add(prep);
        assertFalse(BorealiumMixinPlugin.verifyGpuDrivenMixinApplied(chunkRendererMixin, chunkRendererNode));
        prep.instructions.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, chunkRendererNode.name, "handler$zba000$gpudriven$onDelete", "()V", false));
        assertTrue(BorealiumMixinPlugin.verifyGpuDrivenMixinApplied(chunkRendererMixin, chunkRendererNode));
    }
}

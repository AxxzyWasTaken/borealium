package org.aurora.borealium.renderopt;

import org.lwjgl.vulkan.KHRDynamicRenderingLocalRead;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;

import java.util.Arrays;

/**
 * Pure Vulkan {@code VK_KHR_dynamic_rendering_local_read} attachment-location,
 * input-attachment-index, transient image usage, and in-pass {@code BY_REGION_BIT}
 * barrier definitions for Borealium's merged {@code ACCUMULATE + OIT_COMPOSITE} pass.
 *
 * <p>Attachment layout of the single dynamic render pass:
 * <ul>
 *   <li>Color attachment 0: {@code mainColor} ({@code RGBA8_UNORM}, {@code VK_IMAGE_LAYOUT_GENERAL},
 *       {@code LOAD_OP_LOAD}, {@code STORE_OP_STORE}).</li>
 *   <li>Color attachment 1: {@code transientAccumulate} ({@code RGBA16_FLOAT},
 *       {@code VK_IMAGE_LAYOUT_RENDERING_LOCAL_READ_KHR}, {@code LOAD_OP_CLEAR (0,0,0,0)},
 *       {@code STORE_OP_DONT_CARE}, {@code COLOR_ATTACHMENT | INPUT_ATTACHMENT | TRANSIENT_ATTACHMENT}).</li>
 *   <li>Depth attachment: {@code mainDepth} ({@code D32_SFLOAT}, {@code VK_IMAGE_LAYOUT_GENERAL},
 *       {@code LOAD_OP_LOAD}, {@code STORE_OP_STORE}).</li>
 * </ul>
 *
 * <p>Sub-phase remapping:
 * <ul>
 *   <li><b>Sub-phase 1 ({@code ACCUMULATE}):</b>
 *       {@code colorAttachmentLocations = [VK_ATTACHMENT_UNUSED, 0]},
 *       {@code colorAttachmentInputIndices = [VK_ATTACHMENT_UNUSED, VK_ATTACHMENT_UNUSED]},
 *       {@code *pDepthInputAttachmentIndex = VK_ATTACHMENT_UNUSED},
 *       {@code *pStencilInputAttachmentIndex = VK_ATTACHMENT_UNUSED}.</li>
 *   <li><b>In-pass barrier:</b> {@code VkMemoryBarrier2} with {@code VK_DEPENDENCY_BY_REGION_BIT},
 *       {@code COLOR_ATTACHMENT_OUTPUT / COLOR_ATTACHMENT_WRITE -> FRAGMENT_SHADER / INPUT_ATTACHMENT_READ}.</li>
 *   <li><b>Sub-phase 2 ({@code OIT_COMPOSITE} local-read):</b>
 *       {@code colorAttachmentLocations = [0, VK_ATTACHMENT_UNUSED]},
 *       {@code colorAttachmentInputIndices = [VK_ATTACHMENT_UNUSED, 0]},
 *       {@code *pDepthInputAttachmentIndex = VK_ATTACHMENT_UNUSED},
 *       {@code *pStencilInputAttachmentIndex = VK_ATTACHMENT_UNUSED}.</li>
 * </ul>
 */
public final class TileLocalOitMapping {
    public static final int ATTACHMENT_INDEX_MAIN_COLOR = 0;
    public static final int ATTACHMENT_INDEX_TRANSIENT_ACCUMULATE = 1;
    public static final int COLOR_ATTACHMENT_COUNT = 2;

    public static final int UNUSED = VK10.VK_ATTACHMENT_UNUSED;

    /** {@code VK_IMAGE_LAYOUT_RENDERING_LOCAL_READ_KHR} (= {@code VK_IMAGE_LAYOUT_RENDERING_LOCAL_READ}). */
    public static final int LAYOUT_RENDERING_LOCAL_READ =
            KHRDynamicRenderingLocalRead.VK_IMAGE_LAYOUT_RENDERING_LOCAL_READ_KHR;

    /**
     * Strict VUID-clean usage flags for the dedicated transient accumulate image
     * ({@code VUID-VkImageCreateInfo-usage-00963}: only {@code COLOR_ATTACHMENT},
     * {@code INPUT_ATTACHMENT}, and {@code TRANSIENT_ATTACHMENT} are set; zero
     * {@code SAMPLED_BIT} or {@code TRANSFER_*_BIT}).
     */
    public static final int TRANSIENT_IMAGE_USAGE =
            VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                    | VK10.VK_IMAGE_USAGE_INPUT_ATTACHMENT_BIT
                    | VK10.VK_IMAGE_USAGE_TRANSIENT_ATTACHMENT_BIT;

    /** Mask of image usage flags permitted alongside {@code VK_IMAGE_USAGE_TRANSIENT_ATTACHMENT_BIT}. */
    private static final int VALID_TRANSIENT_COEXIST_USAGE_MASK =
            VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                    | VK10.VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT
                    | VK10.VK_IMAGE_USAGE_INPUT_ATTACHMENT_BIT
                    | VK10.VK_IMAGE_USAGE_TRANSIENT_ATTACHMENT_BIT;

    /**
     * Sub-phase dynamic attachment mapping matching both pipeline {@code pNext} structs and
     * {@code vkCmdSetRenderingAttachmentLocations} / {@code vkCmdSetRenderingInputAttachmentIndices}.
     */
    public record SubphaseMapping(
            String name,
            int[] colorAttachmentLocations,
            int[] colorAttachmentInputIndices,
            int depthInputAttachmentIndex,
            int stencilInputAttachmentIndex) {

        public SubphaseMapping {
            colorAttachmentLocations = colorAttachmentLocations.clone();
            colorAttachmentInputIndices = colorAttachmentInputIndices.clone();
        }

        public int colorAttachmentCount() {
            return colorAttachmentLocations.length;
        }

        public int locationAt(int attachmentIndex) {
            return colorAttachmentLocations[attachmentIndex];
        }

        public int inputIndexAt(int attachmentIndex) {
            return colorAttachmentInputIndices[attachmentIndex];
        }

        public int[] colorAttachmentLocationsCopy() {
            return colorAttachmentLocations.clone();
        }

        public int[] colorAttachmentInputIndicesCopy() {
            return colorAttachmentInputIndices.clone();
        }

        /**
         * Validates Vulkan {@code VK_KHR_dynamic_rendering_local_read} VUID constraints:
         * matching array lengths, no duplicate active output locations, and no duplicate
         * active input attachment indices across color/depth/stencil.
         */
        public boolean isSpecValid() {
            if (colorAttachmentLocations.length != colorAttachmentInputIndices.length
                    || colorAttachmentLocations.length == 0) {
                return false;
            }
            // No duplicate non-UNUSED color output locations
            for (int i = 0; i < colorAttachmentLocations.length; i++) {
                int loc = colorAttachmentLocations[i];
                if (loc == UNUSED) {
                    continue;
                }
                if (loc < 0) {
                    return false;
                }
                for (int j = i + 1; j < colorAttachmentLocations.length; j++) {
                    if (colorAttachmentLocations[j] == loc) {
                        return false;
                    }
                }
            }
            // No duplicate non-UNUSED input attachment indices across color + depth + stencil
            int[] allInput = Arrays.copyOf(colorAttachmentInputIndices, colorAttachmentInputIndices.length + 2);
            allInput[colorAttachmentInputIndices.length] = depthInputAttachmentIndex;
            allInput[colorAttachmentInputIndices.length + 1] = stencilInputAttachmentIndex;
            for (int i = 0; i < allInput.length; i++) {
                int idx = allInput[i];
                if (idx == UNUSED) {
                    continue;
                }
                if (idx < 0) {
                    return false;
                }
                for (int j = i + 1; j < allInput.length; j++) {
                    if (allInput[j] == idx) {
                        return false;
                    }
                }
            }
            return true;
        }
    }

    /** Memory barrier specification for Synchronization2. */
    public record BarrierSpec(
            long srcStageMask,
            long srcAccessMask,
            long dstStageMask,
            long dstAccessMask,
            int dependencyFlags) {

        public boolean isByRegion() {
            return (dependencyFlags & VK10.VK_DEPENDENCY_BY_REGION_BIT) != 0;
        }
    }

    /** Sub-phase 1 ({@code ACCUMULATE}): shader {@code location(0)} writes attachment 1 ({@code transientAccumulate}). */
    public static final SubphaseMapping ACCUMULATE_MAPPING = new SubphaseMapping(
            "OIT_ACCUMULATE",
            new int[] { UNUSED, 0 },
            new int[] { UNUSED, UNUSED },
            UNUSED,
            UNUSED
    );

    /** Sub-phase 2 ({@code OIT_COMPOSITE}): shader {@code location(0)} writes attachment 0 ({@code mainColor}) and {@code subpassInput(0)} reads attachment 1. */
    public static final SubphaseMapping COMPOSITE_MAPPING = new SubphaseMapping(
            "OIT_COMPOSITE_LOCAL_READ",
            new int[] { 0, UNUSED },
            new int[] { UNUSED, 0 },
            UNUSED,
            UNUSED
    );

    /**
     * Exact in-pass tile-local barrier between {@code ACCUMULATE} and {@code OIT_COMPOSITE}.
     * Paired with the {@code discard}-free, depth-write-free composite shader, this keeps the
     * render pass unsplit in Honeykrisp ({@code test-hk-barrier.c:498}) with 100% on-chip
     * AGX3B tile SRAM reads.
     */
    public static final BarrierSpec IN_PASS_LOCAL_READ_BARRIER = new BarrierSpec(
            VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT,
            VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT,
            VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT,
            VK13.VK_ACCESS_2_INPUT_ATTACHMENT_READ_BIT,
            VK10.VK_DEPENDENCY_BY_REGION_BIT
    );

    /**
     * Pre-pass layout transition for the dedicated transient accumulate image:
     * {@code UNDEFINED -> RENDERING_LOCAL_READ_KHR}. Synchronizes WAW against prior frame's
     * {@code COLOR_ATTACHMENT_WRITE} ({@code srcAccessMask = COLOR_ATTACHMENT_WRITE_BIT}) and
     * WAR against prior frame's {@code FRAGMENT_SHADER} input-attachment read, before this
     * frame's {@code LOAD_OP_CLEAR} and blended {@code ACCUMULATE} writes
     * ({@code dstAccessMask = COLOR_ATTACHMENT_READ_BIT | COLOR_ATTACHMENT_WRITE_BIT}).
     */
    public static final BarrierSpec PRE_PASS_TRANSIENT_BARRIER = new BarrierSpec(
            VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT
                    | VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT,
            VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT,
            VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT,
            VK13.VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT
                    | VK13.VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT,
            0
    );

    private TileLocalOitMapping() {}

    /**
     * Validates {@code VUID-VkImageCreateInfo-usage-00963}: when
     * {@code VK_IMAGE_USAGE_TRANSIENT_ATTACHMENT_BIT} is set, only attachment usage flags are
     * allowed (never {@code SAMPLED_BIT}, {@code STORAGE_BIT}, or {@code TRANSFER_*_BIT}).
     */
    public static boolean isValidTransientImageUsage(int usageFlags) {
        boolean hasTransient = (usageFlags & VK10.VK_IMAGE_USAGE_TRANSIENT_ATTACHMENT_BIT) != 0;
        boolean hasColorAndInput = (usageFlags & VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT) != 0
                && (usageFlags & VK10.VK_IMAGE_USAGE_INPUT_ATTACHMENT_BIT) != 0;
        boolean hasOnlyAllowedBits = (usageFlags & ~VALID_TRANSIENT_COEXIST_USAGE_MASK) == 0;
        return hasTransient && hasColorAndInput && hasOnlyAllowedBits;
    }

    /**
     * Checks whether a sampled image handle inside an active tile-local OIT pass aliases either
     * bound color attachment (non-local feedback read), which must trigger immediate bailout.
     */
    public static boolean isForbiddenSelfSampleInPass(
            long sampledVkImage,
            long mainColorVkImage,
            long transientAccumVkImage) {
        if (sampledVkImage == 0L) {
            return false;
        }
        return sampledVkImage == mainColorVkImage || sampledVkImage == transientAccumVkImage;
    }
}

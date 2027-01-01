package org.aurora.borealium.mixin.gpudriven;

import com.mojang.renderpearl.api.device.DeviceFeatures;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import org.aurora.borealium.gpudriven.GpuDrivenRenderPassAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Collection;
import java.util.List;

/**
 * Validates and forwards {@code drawIndexedIndirectCount} through RenderPearl's
 * {@link FrontendRenderPass} using the exact same draw-state invariants as
 * {@link FrontendRenderPass#drawIndexedIndirect}.
 */
@Mixin(value = FrontendRenderPass.class, remap = false)
public abstract class FrontendRenderPassGpuDrivenMixin implements GpuDrivenRenderPassAccess {
    @Shadow
    @Final
    private RenderPassBackend backend;

    @Shadow
    @Final
    private DeviceFeatures deviceFeatures;

    @Shadow
    private boolean isClosed;

    @Shadow
    private void validateDraw(Collection<String> ignored, boolean isIndirect, boolean isIndexed) {
        throw new AssertionError();
    }

    @Override
    public void borealium$drawIndexedIndirectCount(
            long indirectBuffer,
            long indirectOffset,
            long countBuffer,
            long countOffset,
            int maxDrawCount,
            int stride
    ) {
        if (this.isClosed) {
            throw new IllegalStateException("Can't use a closed render pass");
        }
        if (maxDrawCount <= 0 || indirectBuffer == 0L || countBuffer == 0L) {
            return;
        }
        if (!this.deviceFeatures.drawIndirect()) {
            throw new UnsupportedOperationException("device does not support drawIndirect");
        }
        if (maxDrawCount > 1 && !this.deviceFeatures.multiDrawIndirect()) {
            throw new UnsupportedOperationException(
                    "drawCount must be one when device does not support multiDrawIndirect");
        }
        if ((indirectOffset & 3L) != 0L
                || (countOffset & 3L) != 0L
                || stride < 20
                || (stride & 3) != 0) {
            throw new IllegalArgumentException("Invalid drawIndexedIndirectCount offsets or stride");
        }
        this.validateDraw(List.of(), false, true);
        if (this.backend instanceof GpuDrivenRenderPassAccess vkPass) {
            vkPass.borealium$drawIndexedIndirectCount(
                    indirectBuffer,
                    indirectOffset,
                    countBuffer,
                    countOffset,
                    maxDrawCount,
                    stride
            );
        }
    }
}

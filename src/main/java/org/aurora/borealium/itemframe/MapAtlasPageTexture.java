package org.aurora.borealium.itemframe;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import net.minecraft.client.renderer.texture.AbstractTexture;

/**
 * Lightweight GPU-only map atlas page backed directly by a single RenderPearl {@link GpuTexture}
 * (no 16 MiB CPU-side {@link NativeImage} shadow buffer).
 *
 * <p>Individual {@code 128 x 128} maps upload directly into their assigned tile via UMA-friendly
 * partial sub-rect {@code CommandEncoder.writeToTexture(gpuTex, mapPixels, 0, 0, dstX, dstY)}.</p>
 */
public final class MapAtlasPageTexture extends AbstractTexture {
    private final int pageIndex;
    private final int pageSize;

    public MapAtlasPageTexture(int pageIndex, int pageSize) {
        this.pageIndex = pageIndex;
        this.pageSize = pageSize;
        GpuDevice device = RenderSystem.getDevice();
        this.texture = device.createTexture(
                "borealium_map_atlas_page_" + pageIndex,
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
                GpuFormat.RGBA8_UNORM,
                pageSize,
                pageSize,
                1,
                1
        );
        this.sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        this.textureView = device.createTextureView(this.texture);
    }

    public int pageIndex() {
        return pageIndex;
    }

    public int pageSize() {
        return pageSize;
    }

    public boolean isValid() {
        return this.texture != null && !this.texture.isClosed() && this.textureView != null;
    }

    /**
     * Uploads a single {@code 128 x 128} map {@link NativeImage} into tile {@code (dstX, dstY)}
     * of this GPU page without touching any other tile in the atlas.
     */
    public boolean uploadTile(NativeImage mapPixels, int dstX, int dstY) {
        if (!isValid() || mapPixels == null) {
            return false;
        }
        int w = mapPixels.getWidth();
        int h = mapPixels.getHeight();
        if (w != MapAtlasLayout.MAP_PIXEL_SIZE || h != MapAtlasLayout.MAP_PIXEL_SIZE) {
            return false;
        }
        if (dstX < 0 || dstY < 0 || dstX + w > pageSize || dstY + h > pageSize) {
            return false;
        }
        RenderSystem.getDevice()
                .createCommandEncoder()
                .writeToTexture(this.texture, mapPixels, 0, 0, dstX, dstY);
        return true;
    }
}

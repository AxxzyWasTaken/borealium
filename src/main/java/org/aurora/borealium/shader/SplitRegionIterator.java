package org.aurora.borealium.shader;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;

import java.util.Arrays;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * Reusable zero-allocation iterator yielding settled regions first (under {@code NO_FADE}),
 * then performing at most ONE {@code renderPass.setPipeline(FADE_BAYER)} transition before
 * yielding actively fading regions.
 *
 * <p>Lives in {@code org.aurora.borealium.shader} (outside the mixin package) because Sponge Mixin
 * forbids loading non-{@code @Mixin} classes from declared mixin packages.
 */
public final class SplitRegionIterator implements Iterator<ChunkRenderList> {
    private ChunkRenderList[] settled;
    private int settledCount;
    private ChunkRenderList[] fading;
    private int fadingCount;
    private int index;
    private RenderPass renderPass;
    private RenderPipeline fadingPipeline;
    private boolean switchedToFading;

    public void reset(
        ChunkRenderList[] settled,
        int settledCount,
        ChunkRenderList[] fading,
        int fadingCount,
        RenderPass renderPass,
        RenderPipeline fadingPipeline
    ) {
        this.settled = settled;
        this.settledCount = settledCount;
        this.fading = fading;
        this.fadingCount = fadingCount;
        this.index = 0;
        this.renderPass = renderPass;
        this.fadingPipeline = fadingPipeline;
        this.switchedToFading = false;
    }

    public void clearReferences() {
        if (this.settled != null && this.settledCount > 0) {
            Arrays.fill(this.settled, 0, this.settledCount, null);
        }
        if (this.fading != null && this.fadingCount > 0) {
            Arrays.fill(this.fading, 0, this.fadingCount, null);
        }
        this.settledCount = 0;
        this.fadingCount = 0;
        this.index = 0;
        this.renderPass = null;
        this.fadingPipeline = null;
        this.switchedToFading = false;
    }

    @Override
    public boolean hasNext() {
        return this.index < this.settledCount + this.fadingCount;
    }

    @Override
    public ChunkRenderList next() {
        int idx = this.index;
        if (idx < this.settledCount) {
            this.index = idx + 1;
            return this.settled[idx];
        }
        int fadeIdx = idx - this.settledCount;
        if (fadeIdx >= this.fadingCount) {
            throw new NoSuchElementException();
        }
        if (!this.switchedToFading) {
            this.switchedToFading = true;
            if (this.renderPass != null && this.fadingPipeline != null) {
                this.renderPass.setPipeline(RenderSystem.getCompiledPipeline(this.fadingPipeline));
            }
        }
        this.index = idx + 1;
        return this.fading[fadeIdx];
    }
}

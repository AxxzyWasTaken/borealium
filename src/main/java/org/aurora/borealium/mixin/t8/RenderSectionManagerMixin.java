package org.aurora.borealium.mixin.t8;

import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.caffeinemc.mods.sodium.api.texture.SpriteUtil;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderList;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.SortedRenderLists;
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion;
import net.caffeinemc.mods.sodium.client.render.viewport.Viewport;
import net.caffeinemc.mods.sodium.client.util.FogParameters;
import net.caffeinemc.mods.sodium.client.util.iterator.ByteIterator;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.compat.ModCompatMatrix;
import org.aurora.borealium.sched2.RenderBatchEpoch;
import org.aurora.borealium.world.AnimatedSpriteFilter;
import org.aurora.borealium.world.TranslucentSortGovernor;
import org.joml.Vector3dc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Arrays;
import java.util.Iterator;

/**
 * Integrates adaptive translucent BSP sort throttling ({@link TranslucentSortGovernor}) and
 * cached, deduplicated animated-sprite marking ({@link AnimatedSpriteFilter}) into Sodium's
 * {@link RenderSectionManager}.
 */
@Mixin(value = RenderSectionManager.class, remap = false)
public abstract class RenderSectionManagerMixin {

    @Shadow
    private SortedRenderLists renderLists;

    @Unique
    private final TranslucentSortGovernor borealium$sortGovernor = new TranslucentSortGovernor();

    @Unique
    private final TranslucentSortGovernor.SortConsumer borealium$sortScheduler = this::scheduleSort;

    @Unique
    private final ReferenceOpenHashSet<TextureAtlasSprite> borealium$spriteDedupScratch =
            new ReferenceOpenHashSet<>(32);

    @Unique
    private TextureAtlasSprite[] borealium$cachedVisibleSprites = new TextureAtlasSprite[32];

    @Unique
    private int borealium$cachedSpriteCount = 0;

    @Unique
    private SortedRenderLists borealium$cachedSpriteLists;

    @Unique
    private float borealium$cachedFogAlpha = Float.NaN;

    @Unique
    private float borealium$cachedFogCullDist = Float.NaN;

    @Unique
    private long borealium$cachedSpriteEpoch = Long.MIN_VALUE;

    @Unique
    private long borealium$lastSortEpoch = Long.MIN_VALUE;

    @Unique
    private boolean borealium$spriteCacheDirty = true;

    @Unique
    private FogParameters borealium$lastFog = FogParameters.NONE;

    @Unique
    private double borealium$camX;

    @Unique
    private double borealium$camY;

    @Unique
    private double borealium$camZ;

    @Unique
    private double borealium$cachedCamX = Double.NaN;

    @Unique
    private double borealium$cachedCamY = Double.NaN;

    @Unique
    private double borealium$cachedCamZ = Double.NaN;

    @Shadow
    public abstract void scheduleSort(long sectionPos, boolean isDirect);

    @Unique
    private static boolean borealium$isTrack8Active() {
        return (BorealiumServices.featureBits & BorealiumServices.BIT_ENTITY_PARTICLE_OPT) != 0;
    }

    @Inject(method = "prepareFrame", at = @At("RETURN"))
    private void borealium$onPrepareFrame(Vector3dc cameraPos, CallbackInfo ci) {
        long sortEpoch = RenderBatchEpoch.cullEpoch();
        if (sortEpoch != this.borealium$lastSortEpoch) {
            this.borealium$lastSortEpoch = sortEpoch;
            this.borealium$sortGovernor.clear();
            borealium$clearSpriteCache();
        }
        if (cameraPos == null) {
            return;
        }
        boolean active = borealium$isTrack8Active();
        if (!active && this.borealium$sortGovernor.pendingCount() == 0) {
            return;
        }
        this.borealium$camX = cameraPos.x();
        this.borealium$camY = cameraPos.y();
        this.borealium$camZ = cameraPos.z();
        this.borealium$sortGovernor.beginFrame(
                this.borealium$camX, this.borealium$camY, this.borealium$camZ);
        if (this.borealium$sortGovernor.pendingCount() > 0) {
            this.borealium$sortGovernor.flushPending(this.borealium$sortScheduler, active);
        }
    }

    @Inject(method = "finalizeRenderLists", at = @At("HEAD"))
    private void borealium$captureRenderVisibility(
            Camera camera,
            Viewport viewport,
            FogParameters fogParameters,
            boolean renderImmediately,
            CallbackInfo ci) {
        this.borealium$lastFog = (fogParameters != null) ? fogParameters : FogParameters.NONE;
        if (camera != null) {
            var pos = camera.position();
            this.borealium$camX = pos.x;
            this.borealium$camY = pos.y;
            this.borealium$camZ = pos.z;
        }
    }

    @Inject(method = "scheduleSort", at = @At("HEAD"), cancellable = true)
    private void borealium$throttleDistantTranslucentSort(
            long sectionPos, boolean isDirect, CallbackInfo ci) {
        if (this.borealium$sortGovernor.shouldDeferSort(
                sectionPos, isDirect, borealium$isTrack8Active())) {
            ci.cancel();
        }
    }

    @Inject(method = "tickVisibleRenders", at = @At("HEAD"), cancellable = true)
    private void borealium$tickVisibleRendersCached(CallbackInfo ci) {
        /* Stand down under Polydium to avoid duplicating MixinAnimatedSpriteMarksManager. */
        if (!borealium$isTrack8Active() || ModCompatMatrix.hasPolydiumSafe()) {
            if (this.borealium$cachedSpriteLists != null || this.borealium$cachedSpriteCount > 0) {
                borealium$clearSpriteCache();
            }
            return;
        }

        SortedRenderLists lists = this.renderLists;
        if (lists == null) {
            return;
        }
        if (lists == SortedRenderLists.empty()) {
            ci.cancel();
            return;
        }

        FogParameters fog = this.borealium$lastFog;
        float fogAlpha = fog.alpha();
        float fogCullDist = fog.cullDistance();
        long spriteEpoch = RenderBatchEpoch.spriteEpoch();
        boolean checkFog = fogAlpha >= AnimatedSpriteFilter.OPAQUE_FOG_ALPHA && fogCullDist > 0.0f;
        boolean fogCamMoved = false;
        if (checkFog) {
            if (Double.isNaN(this.borealium$cachedCamX)) {
                fogCamMoved = true;
            } else {
                double dx = this.borealium$camX - this.borealium$cachedCamX;
                double dy = this.borealium$camY - this.borealium$cachedCamY;
                double dz = this.borealium$camZ - this.borealium$cachedCamZ;
                fogCamMoved = (dx * dx + dy * dy + dz * dz) > 16.0;
            }
        }

        if (this.borealium$spriteCacheDirty
                || fogCamMoved
                || lists != this.borealium$cachedSpriteLists
                || spriteEpoch != this.borealium$cachedSpriteEpoch
                || Float.floatToRawIntBits(fogAlpha) != Float.floatToRawIntBits(this.borealium$cachedFogAlpha)
                || Float.floatToRawIntBits(fogCullDist) != Float.floatToRawIntBits(this.borealium$cachedFogCullDist)) {
            borealium$rebuildVisibleSpriteCache(lists, fogAlpha, fogCullDist);
            this.borealium$cachedSpriteLists = lists;
            this.borealium$cachedSpriteEpoch = spriteEpoch;
            this.borealium$cachedFogAlpha = fogAlpha;
            this.borealium$cachedFogCullDist = fogCullDist;
            this.borealium$cachedCamX = this.borealium$camX;
            this.borealium$cachedCamY = this.borealium$camY;
            this.borealium$cachedCamZ = this.borealium$camZ;
            this.borealium$spriteCacheDirty = false;
        }

        TextureAtlasSprite[] sprites = this.borealium$cachedVisibleSprites;
        int count = this.borealium$cachedSpriteCount;
        for (int i = 0; i < count; i++) {
            SpriteUtil.INSTANCE.markSpriteActive(sprites[i]);
        }
        ci.cancel();
    }

    @Unique
    private void borealium$rebuildVisibleSpriteCache(
            SortedRenderLists lists,
            float fogAlpha,
            float fogCullDist) {
        boolean recordMetrics = (BorealiumServices.featureBits & BorealiumServices.BIT_F3_TELEMETRY) != 0;
        long startNs = recordMetrics ? System.nanoTime() : 0L;
        ReferenceOpenHashSet<TextureAtlasSprite> seen = this.borealium$spriteDedupScratch;
        seen.clear();

        boolean checkFog = fogAlpha >= AnimatedSpriteFilter.OPAQUE_FOG_ALPHA && fogCullDist > 0.0f;
        double fogLimit = fogCullDist + AnimatedSpriteFilter.SECTION_BOUNDING_RADIUS;
        double fogLimitSq = fogLimit * fogLimit;
        double camX = this.borealium$camX;
        double camY = this.borealium$camY;
        double camZ = this.borealium$camZ;

        TextureAtlasSprite[] out = this.borealium$cachedVisibleSprites;
        int prevCount = this.borealium$cachedSpriteCount;
        int outCount = 0;

        for (Iterator<ChunkRenderList> listIt = lists.iterator(); listIt.hasNext(); ) {
            ChunkRenderList list = listIt.next();
            ByteIterator it = list.sectionsWithSpritesIterator();
            if (it == null) {
                continue;
            }
            RenderRegion region = list.getRegion();
            int originX = checkFog ? region.getOriginX() : 0;
            int originY = checkFog ? region.getOriginY() : 0;
            int originZ = checkFog ? region.getOriginZ() : 0;

            while (it.hasNext()) {
                int sectionIndex = it.nextByteAsInt();
                if (checkFog) {
                    int cx = AnimatedSpriteFilter.sectionCenterX(originX, sectionIndex);
                    int cy = AnimatedSpriteFilter.sectionCenterY(originY, sectionIndex);
                    int cz = AnimatedSpriteFilter.sectionCenterZ(originZ, sectionIndex);
                    double dx = (cx + 0.5) - camX;
                    double dy = (cy + 0.5) - camY;
                    double dz = (cz + 0.5) - camZ;
                    double distSq = dx * dx + dy * dy + dz * dz;
                    if (distSq > AnimatedSpriteFilter.NEAR_GRACE_DISTANCE_SQ && distSq > fogLimitSq) {
                        continue;
                    }
                }
                TextureAtlasSprite[] sprites = region.getAnimatedSprites(sectionIndex);
                if (sprites == null) {
                    continue;
                }
                for (TextureAtlasSprite sprite : sprites) {
                    if (sprite != null && seen.add(sprite)) {
                        if (outCount == out.length) {
                            out = Arrays.copyOf(out, out.length << 1);
                            this.borealium$cachedVisibleSprites = out;
                        }
                        out[outCount++] = sprite;
                    }
                }
            }
        }

        if (outCount < prevCount) {
            Arrays.fill(out, outCount, prevCount, null);
        }
        seen.clear();
        this.borealium$cachedSpriteCount = outCount;
        if (recordMetrics) {
            BorealiumMetrics.INSTANCE.lastEntityOptTimeNs.set(System.nanoTime() - startNs);
        }
    }

    @Unique
    private void borealium$clearSpriteCache() {
        if (this.borealium$cachedSpriteCount > 0) {
            Arrays.fill(this.borealium$cachedVisibleSprites, 0, this.borealium$cachedSpriteCount, null);
            this.borealium$cachedSpriteCount = 0;
        }
        this.borealium$spriteDedupScratch.clear();
        this.borealium$cachedSpriteLists = null;
        this.borealium$cachedFogAlpha = Float.NaN;
        this.borealium$cachedFogCullDist = Float.NaN;
        this.borealium$cachedCamX = Double.NaN;
        this.borealium$cachedCamY = Double.NaN;
        this.borealium$cachedCamZ = Double.NaN;
        this.borealium$cachedSpriteEpoch = Long.MIN_VALUE;
        this.borealium$spriteCacheDirty = true;
    }

    @Inject(method = "updateSectionInfo", at = @At("RETURN"), require = 0)
    private void borealium$onUpdateSectionInfo(
            RenderSection section, BuiltSectionInfo info, CallbackInfoReturnable<Integer> cir) {
        this.borealium$spriteCacheDirty = true;
    }

    @Inject(method = "onSectionRemoved", at = @At("HEAD"))
    private void borealium$onSectionRemoved(int x, int y, int z, CallbackInfo ci) {
        this.borealium$sortGovernor.onSectionRemoved(x, y, z);
        this.borealium$spriteCacheDirty = true;
    }

    @Inject(method = "destroy", at = @At("HEAD"))
    private void borealium$onDestroy(CallbackInfo ci) {
        this.borealium$sortGovernor.clear();
        borealium$clearSpriteCache();
        this.borealium$lastFog = FogParameters.NONE;
    }
}

package org.aurora.borealium.mixin.world;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.longs.LongCollection;
import it.unimi.dsi.fastutil.longs.LongConsumer;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectIterators;
import it.unimi.dsi.fastutil.objects.ObjectListIterator;
import net.minecraft.client.Camera;
import net.minecraft.client.SectionUpdateTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.RenderRegionCache;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.Position;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import org.aurora.borealium.api.BorealiumServices;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Deque;

/**
 * Eliminates per-frame Render-thread heap allocations and redundant syscalls in MC 26.3's
 * {@link LevelExtractor}:
 * <ul>
 *   <li>Skips {@code Util.getMillis()} ({@code System.nanoTime()}) in
 *       {@code drainTransientBlockQueue()} when {@code transientBlockQueue} is empty.</li>
 *   <li>Skips {@code Long2ObjectMap} entry-set iterator allocation in
 *       {@code extractBlockDestroyAnimation} when no blocks are breaking.</li>
 *   <li>Caches {@link SectionPos} across frames inside the same 16x16x16 section and skips
 *       redundant {@code SectionUpdateTracker#repositionCamera} calls when unchanged.</li>
 *   <li>Eliminates per-frame {@code new RenderRegionCache()} ({@code Long2ObjectOpenHashMap} +
 *       key/value arrays), {@code expectedChunks.forEach(...)}, and empty
 *       {@code visibleSections().iterator()} allocations when vanilla {@code visibleSections} is
 *       empty (every frame under Sodium).</li>
 * </ul>
 */
@Mixin(LevelExtractor.class)
public abstract class LevelExtractorFastPathMixin {

    @Shadow
    @Final
    private LevelRenderer levelRenderer;

    @Shadow
    private ClientLevel level;

    @Shadow
    @Final
    private Deque<?> transientBlockQueue;

    @Unique
    private int borealium$cachedSecX = Integer.MIN_VALUE;

    @Unique
    private int borealium$cachedSecY = Integer.MIN_VALUE;

    @Unique
    private int borealium$cachedSecZ = Integer.MIN_VALUE;

    @Unique
    private SectionPos borealium$cachedSectionPos;

    @Unique
    private SectionUpdateTracker borealium$lastRepositionTracker;

    @Unique
    private SectionPos borealium$lastRepositionPos;

    @Inject(method = "drainTransientBlockQueue()V", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$skipEmptyTransientBlockDrain(CallbackInfo ci) {
        if (BorealiumServices.isActive() && this.transientBlockQueue.isEmpty()) {
            ci.cancel();
        }
    }

    @Inject(
            method = "extractBlockDestroyAnimation(Lnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/state/level/LevelRenderState;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$skipEmptyBlockDestroyAnimation(
            Camera camera,
            LevelRenderState levelRenderState,
            CallbackInfo ci
    ) {
        if (BorealiumServices.isActive()
                && this.level != null
                && this.level.destructionProgress().isEmpty()
                && levelRenderState != null
                && levelRenderState.blockBreakingRenderStates.isEmpty()) {
            ci.cancel();
        }
    }

    @WrapOperation(
            method = "extract(Lnet/minecraft/client/DeltaTracker;Lnet/minecraft/client/Camera;F)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/core/SectionPos;of(Lnet/minecraft/core/Position;)Lnet/minecraft/core/SectionPos;"
            ),
            require = 0
    )
    private SectionPos borealium$cacheCameraSectionPos(Position pos, Operation<SectionPos> original) {
        if (!BorealiumServices.isActive() || pos == null) {
            return original.call(pos);
        }
        int sx = SectionPos.blockToSectionCoord(Mth.floor(pos.x()));
        int sy = SectionPos.blockToSectionCoord(Mth.floor(pos.y()));
        int sz = SectionPos.blockToSectionCoord(Mth.floor(pos.z()));
        SectionPos cached = this.borealium$cachedSectionPos;
        if (cached != null
                && sx == this.borealium$cachedSecX
                && sy == this.borealium$cachedSecY
                && sz == this.borealium$cachedSecZ) {
            return cached;
        }
        SectionPos created = original.call(pos);
        this.borealium$cachedSecX = sx;
        this.borealium$cachedSecY = sy;
        this.borealium$cachedSecZ = sz;
        this.borealium$cachedSectionPos = created;
        return created;
    }

    @WrapOperation(
            method = "extract(Lnet/minecraft/client/DeltaTracker;Lnet/minecraft/client/Camera;F)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/SectionUpdateTracker;repositionCamera(Lnet/minecraft/core/SectionPos;)V"
            ),
            require = 0
    )
    private void borealium$skipUnchangedRepositionCamera(
            SectionUpdateTracker tracker,
            SectionPos sectionPos,
            Operation<Void> original
    ) {
        if (BorealiumServices.isActive()
                && tracker == this.borealium$lastRepositionTracker
                && sectionPos != null
                && sectionPos == this.borealium$lastRepositionPos) {
            return;
        }
        this.borealium$lastRepositionTracker = tracker;
        this.borealium$lastRepositionPos = sectionPos;
        original.call(tracker, sectionPos);
    }

    @WrapOperation(
            method = "extract(Lnet/minecraft/client/DeltaTracker;Lnet/minecraft/client/Camera;F)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/longs/LongCollection;forEach(Lit/unimi/dsi/fastutil/longs/LongConsumer;)V"
            ),
            require = 0
    )
    private void borealium$skipEmptyExpectedChunksForEach(
            LongCollection expectedChunks,
            LongConsumer consumer,
            Operation<Void> original
    ) {
        if (BorealiumServices.isActive() && expectedChunks.isEmpty()) {
            return;
        }
        original.call(expectedChunks, consumer);
    }

    @WrapOperation(
            method = "extract(Lnet/minecraft/client/DeltaTracker;Lnet/minecraft/client/Camera;F)V",
            at = @At(
                    value = "NEW",
                    target = "()Lnet/minecraft/client/renderer/chunk/RenderRegionCache;"
            ),
            require = 0
    )
    private RenderRegionCache borealium$skipUnusedRenderRegionCache(Operation<RenderRegionCache> original) {
        if (BorealiumServices.isActive()
                && this.levelRenderer != null
                && this.levelRenderer.visibleSections().isEmpty()) {
            return null;
        }
        return original.call();
    }

    @SuppressWarnings("unchecked")
    @WrapOperation(
            method = "extract(Lnet/minecraft/client/DeltaTracker;Lnet/minecraft/client/Camera;F)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lit/unimi/dsi/fastutil/objects/ObjectArrayList;iterator()Lit/unimi/dsi/fastutil/objects/ObjectListIterator;"
            ),
            require = 0
    )
    private ObjectListIterator<?> borealium$skipEmptyVisibleSectionsIterator(
            ObjectArrayList<?> list,
            Operation<ObjectListIterator<?>> original
    ) {
        if (BorealiumServices.isActive() && list.isEmpty()) {
            return ObjectIterators.EMPTY_ITERATOR;
        }
        return original.call(list);
    }

    @Inject(method = "setLevel(Lnet/minecraft/client/multiplayer/ClientLevel;)V", at = @At("HEAD"), require = 0)
    private void borealium$clearSectionCacheOnSetLevel(ClientLevel level, CallbackInfo ci) {
        this.borealium$cachedSectionPos = null;
        this.borealium$lastRepositionTracker = null;
        this.borealium$lastRepositionPos = null;
    }
}

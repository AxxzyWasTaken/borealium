package org.aurora.borealium.mixin.world;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.toasts.Toast;
import net.minecraft.client.gui.components.toasts.ToastManager;
import net.minecraft.sounds.SoundEvent;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.cpuopt.ToastManagerCompat;
import org.aurora.borealium.world.BlindspotMicroTaxBridge;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Deque;
import java.util.List;
import java.util.Set;

/**
 * Re-enables the empty {@link ToastManager} fast path when {@code blindspot} is installed
 * (without {@code badoptimizations}). Blindspot 0.6.0 does not touch {@link ToastManager}, so
 * skipping per-frame {@code MutableBoolean} + predicate lambda + {@code ArrayList$Itr} allocations
 * stays safe and never duplicates {@code cpuopt.ToastManagerFastPathMixin}.
 */
@Mixin(ToastManager.class)
public abstract class ToastManagerBlindspotBridgeMixin {

    @Shadow
    @Final
    private Minecraft minecraft;

    @Shadow
    @Final
    private List<?> visibleToasts;

    @Shadow
    @Final
    private Deque<Toast> queued;

    @Shadow
    @Final
    private Set<SoundEvent> playedToastSounds;

    @Inject(method = "update()V", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$fastEmptyToastUpdateUnderBlindspot(CallbackInfo ci) {
        if (!BlindspotMicroTaxBridge.isActive()) {
            return;
        }
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0
                || !ToastManagerCompat.isAvailable()) {
            return;
        }
        if (!this.visibleToasts.isEmpty() || !this.queued.isEmpty()) {
            return;
        }
        if (!this.playedToastSounds.isEmpty()) {
            this.playedToastSounds.clear();
        }
        Object nowPlaying = ToastManagerCompat.getNowPlayingToast((ToastManager) (Object) this);
        if (nowPlaying != null) {
            ToastManagerCompat.updateToastInstance(nowPlaying);
        }
        ci.cancel();
    }

    @Inject(
            method = "extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$fastEmptyToastRenderStateUnderBlindspot(GuiGraphicsExtractor graphics, CallbackInfo ci) {
        if (!BlindspotMicroTaxBridge.isActive()) {
            return;
        }
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0
                || !ToastManagerCompat.isAvailable()) {
            return;
        }
        if (!this.visibleToasts.isEmpty()) {
            return;
        }
        Object nowPlaying = ToastManagerCompat.getNowPlayingToast((ToastManager) (Object) this);
        if (nowPlaying == null
                || this.minecraft == null
                || this.minecraft.options == null
                || !this.minecraft.options.musicToast().get().renderToast()) {
            ci.cancel();
        }
    }
}

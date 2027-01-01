package org.aurora.borealium.mixin.p2uma;

import com.mojang.blaze3d.platform.SDLEventHandler;
import org.aurora.borealium.uma2.UmaHardwareGate;
import org.lwjgl.sdl.SDL_Event;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.lang.ref.Cleaner;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Eliminates per-frame native {@code SDL_Event.malloc()}/{@code close()} overhead in
 * {@link SDLEventHandler#pollEvents()} by reusing a single pre-allocated native {@link SDL_Event}
 * struct with deterministic GC cleanup via {@link Cleaner} and re-entrancy protection.
 */
@Mixin(SDLEventHandler.class)
public abstract class SDLEventHandlerMixin {
    @Unique
    private static final Cleaner BOREALIUM_SDL_CLEANER = Cleaner.create();

    @Unique
    private SDL_Event borealium$reusableEvent;

    @Unique
    private boolean borealium$eventInUse;

    @Unique
    private SDL_Event borealium$getOrAllocReusableEvent() {
        SDL_Event ev = this.borealium$reusableEvent;
        if (ev == null) {
            ev = SDL_Event.calloc();
            this.borealium$reusableEvent = ev;
            final SDL_Event toFree = ev;
            final AtomicBoolean freed = new AtomicBoolean(false);
            BOREALIUM_SDL_CLEANER.register(this, () -> {
                if (freed.compareAndSet(false, true)) {
                    toFree.free();
                }
            });
        }
        return ev;
    }

    @Redirect(
            method = "pollEvents()V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/sdl/SDL_Event;malloc()Lorg/lwjgl/sdl/SDL_Event;")
    )
    private SDL_Event borealium$borrowReusableSdlEvent() {
        if (UmaHardwareGate.isPhase2UmaActive() && !this.borealium$eventInUse) {
            this.borealium$eventInUse = true;
            return borealium$getOrAllocReusableEvent();
        }
        // Defensive fallback when disabled or if an SDL event callback re-enters pollEvents() recursively.
        return SDL_Event.malloc();
    }

    @Redirect(
            method = "pollEvents()V",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/sdl/SDL_Event;close()V")
    )
    private void borealium$releaseReusableSdlEvent(SDL_Event event) {
        if (event == this.borealium$reusableEvent) {
            this.borealium$eventInUse = false;
            return;
        }
        event.close();
    }
}

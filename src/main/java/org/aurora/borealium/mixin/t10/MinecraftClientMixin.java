package org.aurora.borealium.mixin.t10;

import net.minecraft.client.Minecraft;
import net.minecraft.client.main.GameConfig;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.bench.BorealiumCommands;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public abstract class MinecraftClientMixin {
    @Inject(method = "<init>", at = @At("RETURN"))
    private void borealium$onClientInit(GameConfig gameConfig, CallbackInfo ci) {
        BorealiumCommands.register();
    }

    @Inject(method = "renderFrame", at = @At("HEAD"), require = 0)
    private void borealium$onRenderFrameHead(boolean advanceGameTime, CallbackInfo ci) {
        BorealiumServices.onFrameStart();
    }
}

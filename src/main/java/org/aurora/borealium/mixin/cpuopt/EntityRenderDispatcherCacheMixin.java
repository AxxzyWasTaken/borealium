package org.aurora.borealium.mixin.cpuopt;

import net.minecraft.client.entity.ClientMannequin;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.player.AvatarRenderer;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.PlayerModelType;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.cpuopt.AvatarRendererCache;
import org.aurora.borealium.cpuopt.LightmapRenderStateCache;
import org.aurora.borealium.cpuopt.RendererLookupCache;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;
import java.util.Objects;

/**
 * Replaces repeated interface-dispatched {@code Map.get} lookups in {@link EntityRenderDispatcher}
 * with lock-free open-addressed identity lookups and direct 2-field avatar lookups, rebuilding
 * automatically on {@link #onResourceManagerReload(ResourceManager)} (and invalidating
 * {@link LightmapRenderStateCache} on resource/shader reloads).
 *
 * <p>Automatically stands down in {@code BorealiumMixinPlugin} when {@code badoptimizations}
 * or {@code blindspot} is installed.</p>
 */
@Mixin(EntityRenderDispatcher.class)
public abstract class EntityRenderDispatcherCacheMixin {

    @Shadow
    private Map<EntityType<?>, EntityRenderer<?, ?>> renderers;

    @Shadow
    private Map<PlayerModelType, AvatarRenderer<AbstractClientPlayer>> playerRenderers;

    @Shadow
    private Map<PlayerModelType, AvatarRenderer<ClientMannequin>> mannequinRenderers;

    @Unique
    private final RendererLookupCache<EntityType<?>, EntityRenderer<?, ?>> borealium$entityCache =
            new RendererLookupCache<>();

    @Unique
    private final AvatarRendererCache<AvatarRenderer<AbstractClientPlayer>> borealium$playerCache =
            new AvatarRendererCache<>();

    @Unique
    private final AvatarRendererCache<AvatarRenderer<ClientMannequin>> borealium$mannequinCache =
            new AvatarRendererCache<>();

    @SuppressWarnings("unchecked")
    @Inject(
            method = "getRenderer(Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/client/renderer/entity/EntityRenderer;",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private <T extends Entity> void borealium$fastGetRendererForEntity(
            T entity,
            CallbackInfoReturnable<EntityRenderer<? super T, ?>> cir) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0) {
            return;
        }
        Objects.requireNonNull(entity);
        if (entity instanceof AbstractClientPlayer player) {
            cir.setReturnValue((EntityRenderer<? super T, ?>)
                    this.borealium$playerCache.get(this.playerRenderers, player.getSkin().model()));
            return;
        }
        if (entity instanceof ClientMannequin mannequin) {
            cir.setReturnValue((EntityRenderer<? super T, ?>)
                    this.borealium$mannequinCache.get(this.mannequinRenderers, mannequin.getSkin().model()));
            return;
        }
        cir.setReturnValue((EntityRenderer<? super T, ?>)
                this.borealium$entityCache.get(this.renderers, entity.getType()));
    }

    @Inject(
            method = "getRenderer(Lnet/minecraft/client/renderer/entity/state/AvatarRenderState;)Lnet/minecraft/client/renderer/entity/player/AvatarRenderer;",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void borealium$fastGetRendererForAvatarState(
            AvatarRenderState state,
            CallbackInfoReturnable<AvatarRenderer<?>> cir) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0
                || state == null || state.skin == null) {
            return;
        }
        cir.setReturnValue(this.borealium$playerCache.get(this.playerRenderers, state.skin.model()));
    }

    @SuppressWarnings("unchecked")
    @Inject(
            method = "getRenderer(Lnet/minecraft/client/renderer/entity/state/EntityRenderState;)Lnet/minecraft/client/renderer/entity/EntityRenderer;",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private <S extends EntityRenderState> void borealium$fastGetRendererForState(
            S state,
            CallbackInfoReturnable<EntityRenderer<?, ? super S>> cir) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0 || state == null) {
            return;
        }
        if (state instanceof AvatarRenderState avatarState) {
            if (avatarState.skin == null) {
                return;
            }
            cir.setReturnValue((EntityRenderer<?, ? super S>)
                    this.borealium$playerCache.get(this.playerRenderers, avatarState.skin.model()));
            return;
        }
        cir.setReturnValue((EntityRenderer<?, ? super S>)
                this.borealium$entityCache.get(this.renderers, state.entityType));
    }

    @Inject(
            method = "onResourceManagerReload(Lnet/minecraft/server/packs/resources/ResourceManager;)V",
            at = @At("TAIL"),
            require = 0
    )
    private void borealium$rebuildOnReload(ResourceManager resourceManager, CallbackInfo ci) {
        this.borealium$entityCache.rebuildFrom(this.renderers);
        this.borealium$playerCache.rebuildFrom(this.playerRenderers);
        this.borealium$mannequinCache.rebuildFrom(this.mannequinRenderers);
        LightmapRenderStateCache.onResourceReload();
    }
}

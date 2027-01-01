package org.aurora.borealium.mixin.cpuopt;

import com.mojang.authlib.services.FriendsService;
import com.mojang.authlib.services.response.FriendData;
import net.minecraft.client.gui.screens.social.PlayerSocialManager;
import net.minecraft.client.gui.screens.social.RemoteFriendListUpdateHandler;
import org.aurora.borealium.api.BorealiumServices;
import org.aurora.borealium.cpuopt.SocialFriendsCache;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Eliminates per-call {@code Stream} + {@code PlayerData} list allocations in
 * {@link PlayerSocialManager#getFriends()}, {@code getIncomingRequests()},
 * {@code getOutgoingRequests()}, and accelerates {@link PlayerSocialManager#isFriend(UUID)}
 * from O(N) allocating linear scan to O(1) {@code Set<UUID>} lookup.
 *
 * <p>Invalidated automatically whenever {@code RemoteFriendListUpdateHandler} updates,
 * whenever the underlying {@link FriendData} snapshot changes, or on any local social mutation.
 * Automatically stands down in {@code BorealiumMixinPlugin} when {@code badoptimizations} or
 * {@code blindspot} is installed.</p>
 */
@Mixin(PlayerSocialManager.class)
public abstract class PlayerSocialManagerCacheMixin {

    @Shadow
    @Final
    private RemoteFriendListUpdateHandler remoteFriendListUpdateHandler;

    @Unique
    private final SocialFriendsCache borealium$friendsCache = new SocialFriendsCache();

    @Inject(
            method = "<init>(Lnet/minecraft/client/Minecraft;Lcom/mojang/authlib/minecraft/UserApiService;Lcom/mojang/authlib/services/FriendsService;Lnet/minecraft/client/gui/screens/social/RemoteFriendListUpdateHandler;)V",
            at = @At("RETURN"),
            require = 0
    )
    private void borealium$registerFriendUpdateListener(CallbackInfo ci) {
        if (this.remoteFriendListUpdateHandler != null) {
            this.remoteFriendListUpdateHandler.addUpdateListener(this.borealium$friendsCache::invalidate);
        }
    }

    @Inject(method = "getFriends()Ljava/util/List;", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$getCachedFriends(CallbackInfoReturnable<List<PlayerSocialManager.PlayerData>> cir) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0
                || this.remoteFriendListUpdateHandler == null) {
            return;
        }
        FriendData data = this.remoteFriendListUpdateHandler.getLatestFriendData();
        cir.setReturnValue(this.borealium$friendsCache.getFriends(data));
    }

    @Inject(method = "getIncomingRequests()Ljava/util/List;", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$getCachedIncoming(CallbackInfoReturnable<List<PlayerSocialManager.PlayerData>> cir) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0
                || this.remoteFriendListUpdateHandler == null) {
            return;
        }
        FriendData data = this.remoteFriendListUpdateHandler.getLatestFriendData();
        cir.setReturnValue(this.borealium$friendsCache.getIncomingRequests(data));
    }

    @Inject(method = "getOutgoingRequests()Ljava/util/List;", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$getCachedOutgoing(CallbackInfoReturnable<List<PlayerSocialManager.PlayerData>> cir) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0
                || this.remoteFriendListUpdateHandler == null) {
            return;
        }
        FriendData data = this.remoteFriendListUpdateHandler.getLatestFriendData();
        cir.setReturnValue(this.borealium$friendsCache.getOutgoingRequests(data));
    }

    @Inject(method = "isFriend(Ljava/util/UUID;)Z", at = @At("HEAD"), cancellable = true, require = 0)
    private void borealium$fastIsFriend(UUID uuid, CallbackInfoReturnable<Boolean> cir) {
        if ((BorealiumServices.featureBits & BorealiumServices.BIT_ENABLED) == 0
                || this.remoteFriendListUpdateHandler == null) {
            return;
        }
        FriendData data = this.remoteFriendListUpdateHandler.getLatestFriendData();
        cir.setReturnValue(this.borealium$friendsCache.isFriend(data, uuid));
    }

    @Inject(
            method = {"hidePlayer(Ljava/util/UUID;)V", "showPlayer(Ljava/util/UUID;)V"},
            at = @At("HEAD"),
            require = 0
    )
    private void borealium$invalidateOnVisibilityChange(UUID uuid, CallbackInfo ci) {
        this.borealium$friendsCache.invalidate();
    }

    @Inject(method = {"startOnlineMode()V", "stopOnlineMode()V"}, at = @At("HEAD"), require = 0)
    private void borealium$invalidateOnOnlineModeChange(CallbackInfo ci) {
        this.borealium$friendsCache.invalidate();
    }

    @Inject(method = "setFriendListEnabled(Z)V", at = @At("HEAD"), require = 0)
    private void borealium$invalidateOnFriendListEnabled(boolean enabled, CallbackInfo ci) {
        this.borealium$friendsCache.invalidate();
    }

    @Inject(
            method = "sendFriendRequest(Ljava/lang/String;)Ljava/util/concurrent/CompletableFuture;",
            at = @At("HEAD"),
            require = 0
    )
    private void borealium$invalidateOnSendFriendRequest(
            String playerName,
            CallbackInfoReturnable<CompletableFuture<FriendsService.ResultCode>> cir) {
        this.borealium$friendsCache.invalidate();
    }

    @Inject(
            method = {
                    "removeFriend(Ljava/util/UUID;)Ljava/util/concurrent/CompletableFuture;",
                    "acceptIncomingFriendRequest(Ljava/util/UUID;)Ljava/util/concurrent/CompletableFuture;",
                    "declineIncomingFriendRequest(Ljava/util/UUID;)Ljava/util/concurrent/CompletableFuture;",
                    "revokeOutgoingFriendRequest(Ljava/util/UUID;)Ljava/util/concurrent/CompletableFuture;"
            },
            at = @At("HEAD"),
            require = 0
    )
    private void borealium$invalidateOnFriendAction(
            UUID uuid,
            CallbackInfoReturnable<CompletableFuture<FriendsService.ResultCode>> cir) {
        this.borealium$friendsCache.invalidate();
    }
}

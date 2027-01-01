package org.aurora.borealium.cpuopt;

import com.mojang.authlib.services.response.FriendData;
import com.mojang.authlib.services.response.FriendDto;
import net.minecraft.client.gui.screens.social.PlayerSocialManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Immutable snapshot cache for {@link PlayerSocialManager}'s friend and friend-request views.
 *
 * <p>Vanilla MC 26.3's {@code getFriends()}, {@code getIncomingRequests()}, and
 * {@code getOutgoingRequests()} allocate a {@code Stream}, new {@code PlayerData} records, and
 * a fresh {@code List} on every call, and {@code isFriend(UUID)} calls {@code getFriends()} and
 * linearly scans the list. This cache remaps each {@link FriendData} snapshot once into
 * unmodifiable {@code List<PlayerData>} views plus an O(1) {@code Set<UUID>} for {@code isFriend}.</p>
 *
 * <p>Thread-safe via a single {@code volatile Snapshot} reference; automatically invalidates
 * whenever {@code FriendData} or any backing list reference/size changes, and supports explicit
 * {@link #invalidate()} from remote update listeners and local social mutations.</p>
 */
public final class SocialFriendsCache {
    private static final Snapshot EMPTY_SNAPSHOT = new Snapshot(
            null, null, null, null, 0, 0, 0,
            List.of(), List.of(), List.of(), Set.of());

    private volatile Snapshot snapshot;

    public List<PlayerSocialManager.PlayerData> getFriends(FriendData data) {
        return getOrBuild(data).friends;
    }

    public List<PlayerSocialManager.PlayerData> getIncomingRequests(FriendData data) {
        return getOrBuild(data).incoming;
    }

    public List<PlayerSocialManager.PlayerData> getOutgoingRequests(FriendData data) {
        return getOrBuild(data).outgoing;
    }

    public boolean isFriend(FriendData data, UUID uuid) {
        if (uuid == null) {
            return false;
        }
        return getOrBuild(data).friendIds.contains(uuid);
    }

    public void invalidate() {
        this.snapshot = null;
    }

    private Snapshot getOrBuild(FriendData data) {
        if (data == null) {
            return EMPTY_SNAPSHOT;
        }
        List<FriendDto> srcFriends = data.friends();
        List<FriendDto> srcIncoming = data.incomingRequests();
        List<FriendDto> srcOutgoing = data.outgoingRequests();
        int fSize = srcFriends != null ? srcFriends.size() : 0;
        int inSize = srcIncoming != null ? srcIncoming.size() : 0;
        int outSize = srcOutgoing != null ? srcOutgoing.size() : 0;

        Snapshot snap = this.snapshot;
        if (snap != null
                && snap.sourceData == data
                && snap.sourceFriends == srcFriends && snap.friendsSize == fSize
                && snap.sourceIncoming == srcIncoming && snap.incomingSize == inSize
                && snap.sourceOutgoing == srcOutgoing && snap.outgoingSize == outSize) {
            return snap;
        }

        List<PlayerSocialManager.PlayerData> remappedFriends = remapList(srcFriends);
        List<PlayerSocialManager.PlayerData> remappedIncoming = remapList(srcIncoming);
        List<PlayerSocialManager.PlayerData> remappedOutgoing = remapList(srcOutgoing);
        Set<UUID> ids = buildFriendIdSet(remappedFriends);

        Snapshot built = new Snapshot(
                data,
                srcFriends, srcIncoming, srcOutgoing,
                fSize, inSize, outSize,
                remappedFriends, remappedIncoming, remappedOutgoing,
                ids);
        this.snapshot = built;
        return built;
    }

    private static List<PlayerSocialManager.PlayerData> remapList(List<FriendDto> source) {
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        int n = source.size();
        List<PlayerSocialManager.PlayerData> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            FriendDto dto = source.get(i);
            out.add(new PlayerSocialManager.PlayerData(dto.profileId(), dto.name()));
        }
        return Collections.unmodifiableList(out);
    }

    private static Set<UUID> buildFriendIdSet(List<PlayerSocialManager.PlayerData> friends) {
        if (friends.isEmpty()) {
            return Set.of();
        }
        Set<UUID> set = HashSet.newHashSet(friends.size());
        for (int i = 0, n = friends.size(); i < n; i++) {
            UUID id = friends.get(i).id();
            if (id != null) {
                set.add(id);
            }
        }
        return Collections.unmodifiableSet(set);
    }

    private static final class Snapshot {
        final FriendData sourceData;
        final List<FriendDto> sourceFriends;
        final List<FriendDto> sourceIncoming;
        final List<FriendDto> sourceOutgoing;
        final int friendsSize;
        final int incomingSize;
        final int outgoingSize;
        final List<PlayerSocialManager.PlayerData> friends;
        final List<PlayerSocialManager.PlayerData> incoming;
        final List<PlayerSocialManager.PlayerData> outgoing;
        final Set<UUID> friendIds;

        Snapshot(
                FriendData sourceData,
                List<FriendDto> sourceFriends,
                List<FriendDto> sourceIncoming,
                List<FriendDto> sourceOutgoing,
                int friendsSize,
                int incomingSize,
                int outgoingSize,
                List<PlayerSocialManager.PlayerData> friends,
                List<PlayerSocialManager.PlayerData> incoming,
                List<PlayerSocialManager.PlayerData> outgoing,
                Set<UUID> friendIds) {
            this.sourceData = sourceData;
            this.sourceFriends = sourceFriends;
            this.sourceIncoming = sourceIncoming;
            this.sourceOutgoing = sourceOutgoing;
            this.friendsSize = friendsSize;
            this.incomingSize = incomingSize;
            this.outgoingSize = outgoingSize;
            this.friends = friends;
            this.incoming = incoming;
            this.outgoing = outgoing;
            this.friendIds = friendIds;
        }
    }
}

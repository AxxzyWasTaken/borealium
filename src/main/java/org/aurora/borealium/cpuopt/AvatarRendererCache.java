package org.aurora.borealium.cpuopt;

import net.minecraft.world.entity.player.PlayerModelType;

import java.util.Map;

/**
 * Lock-free 2-field direct cache for {@code Map<PlayerModelType, R>}
 * ({@code playerRenderers} and {@code mannequinRenderers} in {@code EntityRenderDispatcher}).
 *
 * <p>Preserves exact vanilla fallback semantics: {@code SLIM} falls back to {@code WIDE} if
 * absent, and a {@code null} or non-standard {@code PlayerModelType} delegates to
 * {@code currentMap.get(model)} first (preserving exact NPE semantics on immutable JDK maps
 * like {@code Map.of(...)} before falling back to {@code WIDE}).</p>
 */
public final class AvatarRendererCache<R> {
    private volatile Snapshot<R> snapshot;

    public R get(Map<PlayerModelType, R> currentMap, PlayerModelType model) {
        if (currentMap == null) {
            return null;
        }
        Snapshot<R> snap = this.snapshot;
        if (snap == null
                || snap.sourceMap != currentMap
                || (snap.checkSize && snap.sourceSize != currentMap.size())) {
            snap = rebuild(currentMap);
        }
        if (model == PlayerModelType.WIDE) {
            return snap.wide;
        }
        if (model == PlayerModelType.SLIM) {
            return snap.slim != null ? snap.slim : snap.wide;
        }
        R direct = currentMap.get(model);
        return direct != null ? direct : snap.wide;
    }

    public void rebuildFrom(Map<PlayerModelType, R> currentMap) {
        if (currentMap == null) {
            this.snapshot = null;
            return;
        }
        rebuild(currentMap);
    }

    public void invalidate() {
        this.snapshot = null;
    }

    private Snapshot<R> rebuild(Map<PlayerModelType, R> map) {
        R wide = map.get(PlayerModelType.WIDE);
        R slim = map.get(PlayerModelType.SLIM);
        boolean checkSize = !RendererLookupCache.isKnownImmutableMap(map);
        Snapshot<R> built = new Snapshot<>(map, map.size(), checkSize, wide, slim);
        this.snapshot = built;
        return built;
    }

    private static final class Snapshot<R> {
        final Map<PlayerModelType, R> sourceMap;
        final int sourceSize;
        final boolean checkSize;
        final R wide;
        final R slim;

        Snapshot(Map<PlayerModelType, R> sourceMap, int sourceSize, boolean checkSize, R wide, R slim) {
            this.sourceMap = sourceMap;
            this.sourceSize = sourceSize;
            this.checkSize = checkSize;
            this.wide = wide;
            this.slim = slim;
        }
    }
}

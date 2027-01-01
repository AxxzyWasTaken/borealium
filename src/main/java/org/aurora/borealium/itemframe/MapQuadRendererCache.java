package org.aurora.borealium.itemframe;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.SubmitNodeCollector;

/**
 * Zero-allocation {@link SubmitNodeCollector.CustomGeometryRenderer} cache for map quads.
 *
 * <p>Vanilla {@code MapRenderer#render} allocates a fresh capturing lambda for every map on every
 * frame just to capture {@code int lightCoords}. Standard packed light values occupy only
 * {@code 16 x 16 = 256} combinations plus the constant glow-frame map light ({@code 15728850}),
 * so full-UV map quads hit a flat O(1) array with zero per-frame allocations, and atlas-tiled map
 * quads use a dedicated immutable {@link AtlasMapQuadRenderer}.</p>
 */
public final class MapQuadRendererCache {
    public static final int GLOW_MAP_LIGHT = 15728850;
    private static final float MAP_Z = -0.01F;
    private static final float MAP_EXTENT = 128.0F;

    private static final SubmitNodeCollector.CustomGeometryRenderer[] FULL_UV_BY_LIGHT_INDEX =
            new SubmitNodeCollector.CustomGeometryRenderer[256];
    private static final SubmitNodeCollector.CustomGeometryRenderer GLOW_MAP_FULL_UV =
            new FullUvMapQuadRenderer(GLOW_MAP_LIGHT);

    private MapQuadRendererCache() {}

    /**
     * Returns a cached full-UV ({@code [0..1] x [0..1]}) map quad renderer for {@code lightCoords}
     * with zero heap allocations for all 256 standard packed block/sky light values and the
     * glow-frame map light constant.
     */
    public static SubmitNodeCollector.CustomGeometryRenderer getFullUvRenderer(int lightCoords) {
        if (lightCoords == GLOW_MAP_LIGHT) {
            return GLOW_MAP_FULL_UV;
        }
        int block = (lightCoords >>> 4) & 0xF;
        int sky = (lightCoords >>> 20) & 0xF;
        if (((block << 4) | (sky << 20)) == lightCoords) {
            int idx = (sky << 4) | block;
            SubmitNodeCollector.CustomGeometryRenderer cached = FULL_UV_BY_LIGHT_INDEX[idx];
            if (cached == null) {
                cached = new FullUvMapQuadRenderer(lightCoords);
                FULL_UV_BY_LIGHT_INDEX[idx] = cached;
            }
            return cached;
        }
        return new FullUvMapQuadRenderer(lightCoords);
    }

    /**
     * Creates an immutable atlas sub-UV map quad renderer cached inside {@link MapAtlasTile}.
     */
    public static SubmitNodeCollector.CustomGeometryRenderer createAtlasQuadRenderer(
            float u0,
            float v0,
            float u1,
            float v1,
            int lightCoords
    ) {
        return new AtlasMapQuadRenderer(u0, v0, u1, v1, lightCoords);
    }

    static final class FullUvMapQuadRenderer implements SubmitNodeCollector.CustomGeometryRenderer {
        private final int lightCoords;

        FullUvMapQuadRenderer(int lightCoords) {
            this.lightCoords = lightCoords;
        }

        @Override
        public void render(PoseStack.Pose pose, VertexConsumer consumer) {
            int light = this.lightCoords;
            consumer.addVertex(pose, 0.0F, MAP_EXTENT, MAP_Z).setColor(-1).setUv(0.0F, 1.0F).setLight(light);
            consumer.addVertex(pose, MAP_EXTENT, MAP_EXTENT, MAP_Z).setColor(-1).setUv(1.0F, 1.0F).setLight(light);
            consumer.addVertex(pose, MAP_EXTENT, 0.0F, MAP_Z).setColor(-1).setUv(1.0F, 0.0F).setLight(light);
            consumer.addVertex(pose, 0.0F, 0.0F, MAP_Z).setColor(-1).setUv(0.0F, 0.0F).setLight(light);
        }
    }

    static final class AtlasMapQuadRenderer implements SubmitNodeCollector.CustomGeometryRenderer {
        private final float u0;
        private final float v0;
        private final float u1;
        private final float v1;
        private final int lightCoords;

        AtlasMapQuadRenderer(float u0, float v0, float u1, float v1, int lightCoords) {
            this.u0 = u0;
            this.v0 = v0;
            this.u1 = u1;
            this.v1 = v1;
            this.lightCoords = lightCoords;
        }

        @Override
        public void render(PoseStack.Pose pose, VertexConsumer consumer) {
            int light = this.lightCoords;
            consumer.addVertex(pose, 0.0F, MAP_EXTENT, MAP_Z).setColor(-1).setUv(u0, v1).setLight(light);
            consumer.addVertex(pose, MAP_EXTENT, MAP_EXTENT, MAP_Z).setColor(-1).setUv(u1, v1).setLight(light);
            consumer.addVertex(pose, MAP_EXTENT, 0.0F, MAP_Z).setColor(-1).setUv(u1, v0).setLight(light);
            consumer.addVertex(pose, 0.0F, 0.0F, MAP_Z).setColor(-1).setUv(u0, v0).setLight(light);
        }
    }
}

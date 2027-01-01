package org.aurora.borealium.world;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.AshParticle;
import net.minecraft.client.particle.BubbleColumnUpParticle;
import net.minecraft.client.particle.BubbleParticle;
import net.minecraft.client.particle.BubblePopParticle;
import net.minecraft.client.particle.CampfireSmokeParticle;
import net.minecraft.client.particle.DragonBreathParticle;
import net.minecraft.client.particle.DripParticle;
import net.minecraft.client.particle.DustColorTransitionParticle;
import net.minecraft.client.particle.FallingDustParticle;
import net.minecraft.client.particle.FireworkParticles;
import net.minecraft.client.particle.FlyTowardsPositionParticle;
import net.minecraft.client.particle.HugeExplosionParticle;
import net.minecraft.client.particle.LargeSmokeParticle;
import net.minecraft.client.particle.ShriekParticle;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.particle.SmokeParticle;
import net.minecraft.client.particle.SnowflakeParticle;
import net.minecraft.client.particle.SonicBoomParticle;
import net.minecraft.client.particle.SplashParticle;
import net.minecraft.client.particle.SulfurBubbleParticle;
import net.minecraft.client.particle.SuspendedParticle;
import net.minecraft.client.particle.TrialSpawnerDetectionParticle;
import net.minecraft.client.particle.VibrationSignalParticle;
import net.minecraft.client.particle.WaterCurrentDownParticle;
import net.minecraft.client.particle.WaterDropParticle;
import net.minecraft.client.particle.WhiteAshParticle;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.level.block.entity.BannerBlockEntity;
import net.minecraft.world.level.block.entity.BellBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.DecoratedPotBlockEntity;
import net.minecraft.world.level.block.entity.HangingSignBlockEntity;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.level.block.entity.ShelfBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SkullBlockEntity;
import org.aurora.borealium.api.BorealiumMetrics;
import org.aurora.borealium.api.BorealiumServices;

/**
 * Distance-scaled + FOV-aware sub-pixel angular-size culling governor for non-essential
 * ambient particles, tiny decorative block entities, and item frames.
 *
 * <p>Detects {@code entityculling} and {@code immediatelyfast} once at initialization so Borealium
 * strictly complements their occlusion and batching work with zero duplicated raytraces or hook
 * conflicts. All culling decisions run using pure squared-distance and cached projection-scale
 * multiplications (zero {@code sqrt} or division per particle or block entity).
 */
public final class ParticleLodGovernor {

    public enum ParticleCategory {
        /** Rain/water splashes, drips. Aggressive distant LOD. */
        AMBIENT_SPLASH_OR_DRIP(12.0 * 12.0, 40.0 * 40.0, 1.25f),
        /** Underwater bubbles and bubble pops. */
        AMBIENT_BUBBLE(10.0 * 10.0, 36.0 * 36.0, 1.25f),
        /** Small torch/furnace smoke, ash, spores, snowflakes, falling dust. */
        AMBIENT_SMOKE_OR_ASH(14.0 * 14.0, 48.0 * 48.0, 1.30f),
        /** Other tiny non-essential particles (quadSize &lt; 0.20). */
        SMALL_AMBIENT(16.0 * 16.0, 64.0 * 64.0, 0.85f),
        /** Gameplay, signal (campfire), explosion, firework, or large particles. */
        ESSENTIAL_OR_LARGE(Double.MAX_VALUE, Double.MAX_VALUE, 0.0f);

        final double safeDistSq;
        final double maxDistSq;
        final float minPixelSizeSq;

        ParticleCategory(double safeDistSq, double maxDistSq, float minPixelSize) {
            this.safeDistSq = safeDistSq;
            this.maxDistSq = maxDistSq;
            this.minPixelSizeSq = minPixelSize * minPixelSize;
        }
    }

    public enum TinyEntityCategory {
        /** Standard and hanging wooden signs (text unreadable beyond ~48 blocks / &lt; 6px). */
        SIGN(0.68f, 14.0 * 14.0, 48.0 * 48.0, 6.0f),
        /** Mob heads and player skulls. */
        SKULL(0.50f, 14.0 * 14.0, 44.0 * 44.0, 4.5f),
        /** Small decorative props (bells, decorated pots, lecterns, shelves). */
        SMALL_PROP(0.75f, 16.0 * 16.0, 52.0 * 52.0, 5.0f),
        /** Hanging wall banners (2-block tall landmark, larger world extent). */
        BANNER(1.10f, 20.0 * 20.0, 64.0 * 64.0, 5.0f),
        /** Regular non-map item frames. */
        ITEM_FRAME(0.75f, 14.0 * 14.0, 44.0 * 44.0, 5.5f),
        /** Map-bearing item frames (preserve map walls much further). */
        MAP_ITEM_FRAME(1.00f, 32.0 * 32.0, 96.0 * 96.0, 2.0f),
        /** Any non-tiny or critical block entity (beacons, pistons, chests, spawners, etc.). */
        EXEMPT(1.0f, Double.MAX_VALUE, Double.MAX_VALUE, 0.0f);

        final float worldExtent;
        final double safeDistSq;
        final double maxDistSq;
        final float minPixelSizeSq;

        TinyEntityCategory(float worldExtent, double safeDistSq, double maxDistSq, float minPixelSize) {
            this.worldExtent = worldExtent;
            this.safeDistSq = safeDistSq;
            this.maxDistSq = maxDistSq;
            this.minPixelSizeSq = minPixelSize * minPixelSize;
        }
    }

    private static final double ZOOM_FOV_THRESHOLD = 45.0;

    private static final ClassValue<ParticleCategory> PARTICLE_CLASS_CACHE = new ClassValue<>() {
        @Override
        protected ParticleCategory computeValue(Class<?> type) {
            if (type.getEnclosingClass() == FireworkParticles.class
                    || CampfireSmokeParticle.class.isAssignableFrom(type)
                    || LargeSmokeParticle.class.isAssignableFrom(type)
                    || HugeExplosionParticle.class.isAssignableFrom(type)
                    || DragonBreathParticle.class.isAssignableFrom(type)
                    || ShriekParticle.class.isAssignableFrom(type)
                    || VibrationSignalParticle.class.isAssignableFrom(type)
                    || FlyTowardsPositionParticle.class.isAssignableFrom(type)
                    || TrialSpawnerDetectionParticle.class.isAssignableFrom(type)
                    || SonicBoomParticle.class.isAssignableFrom(type)
                    || DustColorTransitionParticle.class.isAssignableFrom(type)) {
                return ParticleCategory.ESSENTIAL_OR_LARGE;
            }
            if (WaterDropParticle.class.isAssignableFrom(type)
                    || SplashParticle.class.isAssignableFrom(type)
                    || DripParticle.class.isAssignableFrom(type)) {
                return ParticleCategory.AMBIENT_SPLASH_OR_DRIP;
            }
            if (BubbleParticle.class.isAssignableFrom(type)
                    || BubblePopParticle.class.isAssignableFrom(type)
                    || BubbleColumnUpParticle.class.isAssignableFrom(type)
                    || SulfurBubbleParticle.class.isAssignableFrom(type)
                    || WaterCurrentDownParticle.class.isAssignableFrom(type)) {
                return ParticleCategory.AMBIENT_BUBBLE;
            }
            if (SmokeParticle.class.isAssignableFrom(type)
                    || AshParticle.class.isAssignableFrom(type)
                    || WhiteAshParticle.class.isAssignableFrom(type)
                    || SuspendedParticle.class.isAssignableFrom(type)
                    || SnowflakeParticle.class.isAssignableFrom(type)
                    || FallingDustParticle.class.isAssignableFrom(type)) {
                return ParticleCategory.AMBIENT_SMOKE_OR_ASH;
            }
            return null;
        }
    };

    private static final ClassValue<TinyEntityCategory> BLOCK_ENTITY_CLASS_CACHE = new ClassValue<>() {
        @Override
        protected TinyEntityCategory computeValue(Class<?> type) {
            if (SignBlockEntity.class.isAssignableFrom(type)
                    || HangingSignBlockEntity.class.isAssignableFrom(type)) {
                return TinyEntityCategory.SIGN;
            }
            if (BannerBlockEntity.class.isAssignableFrom(type)) {
                return TinyEntityCategory.BANNER;
            }
            if (SkullBlockEntity.class.isAssignableFrom(type)) {
                return TinyEntityCategory.SKULL;
            }
            if (BellBlockEntity.class.isAssignableFrom(type)
                    || DecoratedPotBlockEntity.class.isAssignableFrom(type)
                    || LecternBlockEntity.class.isAssignableFrom(type)
                    || ShelfBlockEntity.class.isAssignableFrom(type)) {
                return TinyEntityCategory.SMALL_PROP;
            }
            return TinyEntityCategory.EXEMPT;
        }
    };

    private static volatile boolean initialized;
    private static volatile boolean entityCullingLoaded;
    private static volatile boolean immediatelyFastLoaded;

    // 1-slot cached projection scale factor: screenHeightPx / (2 * tan(fov/2)), squared.
    private static volatile float cachedFov = -1.0f;
    private static volatile int cachedHeight = -1;
    private static volatile double cachedProjScaleSq = 1.0;

    private ParticleLodGovernor() {}

    public static void ensureInitialized() {
        if (!initialized) {
            initModCompatibility();
        }
    }

    public static void initModCompatibility() {
        boolean hasEntityCulling = false;
        boolean hasImmediatelyFast = false;
        try {
            FabricLoader loader = FabricLoader.getInstance();
            hasEntityCulling = loader.isModLoaded("entityculling");
            hasImmediatelyFast = loader.isModLoaded("immediatelyfast");
        } catch (Throwable ignored) {
            // Plain unit-test JVM without Fabric Loader active.
        }
        entityCullingLoaded = hasEntityCulling;
        immediatelyFastLoaded = hasImmediatelyFast;
        initialized = true;
    }

    static void setCompatibilityFlagsForTest(boolean entityCulling, boolean immediatelyFast) {
        entityCullingLoaded = entityCulling;
        immediatelyFastLoaded = immediatelyFast;
        initialized = true;
    }

    static void resetForTest() {
        initialized = false;
        entityCullingLoaded = false;
        immediatelyFastLoaded = false;
        cachedFov = -1.0f;
        cachedHeight = -1;
        cachedProjScaleSq = 1.0;
    }

    public static boolean isEntityCullingLoaded() {
        ensureInitialized();
        return entityCullingLoaded;
    }

    public static boolean isImmediatelyFastLoaded() {
        ensureInitialized();
        return immediatelyFastLoaded;
    }

    public static boolean isEnabled() {
        return (BorealiumServices.featureBits & BorealiumServices.BIT_ENTITY_PARTICLE_OPT) != 0;
    }

    public static int resolveScreenHeightPx() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.getWindow() != null) {
                int h = mc.getWindow().getHeight();
                if (h > 0) {
                    return h;
                }
            }
        } catch (Throwable ignored) {
            // Unit-test or headless environment.
        }
        return 1080;
    }

    public static float resolveCameraFov() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.gameRenderer != null) {
                Camera cam = mc.gameRenderer.mainCamera();
                if (cam != null) {
                    float fov = cam.getFov();
                    if (fov > 0.0f) {
                        return fov;
                    }
                }
            }
        } catch (Throwable ignored) {
            // Unit-test or headless environment.
        }
        return 70.0f;
    }

    public static double projectionScaleSq(float fovDeg, int screenHeightPx) {
        float clampedFov = Math.max(1.0f, Math.min(170.0f, fovDeg));
        int clampedH = Math.max(120, screenHeightPx);
        if (clampedFov == cachedFov && clampedH == cachedHeight) {
            return cachedProjScaleSq;
        }
        double halfRad = Math.toRadians(clampedFov) * 0.5;
        double scale = clampedH / (2.0 * Math.tan(halfRad));
        double scaleSq = scale * scale;
        cachedFov = clampedFov;
        cachedHeight = clampedH;
        cachedProjScaleSq = scaleSq;
        return scaleSq;
    }

    public static ParticleCategory classifyParticle(SingleQuadParticle particle, float quadSize) {
        if (quadSize >= 0.35f) {
            return ParticleCategory.ESSENTIAL_OR_LARGE;
        }
        ParticleCategory byClass = PARTICLE_CLASS_CACHE.get(particle.getClass());
        if (byClass != null) {
            return byClass;
        }
        return (quadSize < 0.20f)
                ? ParticleCategory.SMALL_AMBIENT
                : ParticleCategory.ESSENTIAL_OR_LARGE;
    }

    /**
     * Zero-lookup per-particle cull check using hoisted camera position, FOV, and projection scale.
     * Caller batches metric updates once per particle group.
     */
    public static boolean shouldCullSingleQuadParticleHoisted(
            SingleQuadParticle particle,
            float quadSize,
            double px,
            double py,
            double pz,
            double camX,
            double camY,
            double camZ,
            float fovDeg,
            double projScaleSq) {
        if (particle == null) {
            return false;
        }
        ParticleCategory cat = classifyParticle(particle, quadSize);
        if (cat == ParticleCategory.ESSENTIAL_OR_LARGE) {
            return false;
        }
        double dx = px - camX;
        double dy = py - camY;
        double dz = pz - camZ;
        double distSq = dx * dx + dy * dy + dz * dz;
        if (distSq <= cat.safeDistSq) {
            return false;
        }
        if (fovDeg >= ZOOM_FOV_THRESHOLD && distSq >= cat.maxDistSq) {
            return true;
        }
        float worldDiameter = Math.max(0.02f, quadSize * 2.0f);
        double worldArea = (double) worldDiameter * (double) worldDiameter;
        return (worldArea * projScaleSq) < (cat.minPixelSizeSq * distSq);
    }

    public static boolean shouldCullSingleQuadParticle(
            SingleQuadParticle particle,
            float quadSize,
            double px,
            double py,
            double pz,
            Camera camera) {
        if (!isEnabled() || particle == null || camera == null) {
            return false;
        }
        ensureInitialized();
        ParticleCategory cat = classifyParticle(particle, quadSize);
        if (cat == ParticleCategory.ESSENTIAL_OR_LARGE) {
            return false;
        }
        var camPos = camera.position();
        double dx = px - camPos.x;
        double dy = py - camPos.y;
        double dz = pz - camPos.z;
        double distSq = dx * dx + dy * dy + dz * dz;
        float worldDiameter = Math.max(0.02f, quadSize * 2.0f);
        return shouldCullParticleMath(
                cat, worldDiameter, distSq, camera.getFov(), resolveScreenHeightPx(), true);
    }

    /**
     * Pure-math particle cull check (also exercised directly by JUnit tests).
     */
    public static boolean shouldCullParticleMath(
            ParticleCategory cat,
            float worldDiameter,
            double distSq,
            float fovDeg,
            int screenHeightPx,
            boolean recordMetric) {
        if (cat == ParticleCategory.ESSENTIAL_OR_LARGE || distSq <= cat.safeDistSq) {
            return false;
        }

        // When zoomed in (e.g. spyglass), scale the distance ceiling by FOV expansion so distant zoomed
        // particles remain sharp and rely purely on angular size rather than a rigid world-space cap.
        boolean zoomed = fovDeg < ZOOM_FOV_THRESHOLD;
        if (!zoomed && distSq >= cat.maxDistSq) {
            if (recordMetric && (BorealiumServices.featureBits & BorealiumServices.BIT_F3_TELEMETRY) != 0) {
                BorealiumMetrics.INSTANCE.particlesCulled.incrementAndGet();
            }
            return true;
        }

        double projScaleSq = projectionScaleSq(fovDeg, screenHeightPx);
        double worldArea = (double) worldDiameter * (double) worldDiameter;
        boolean subPixel = (worldArea * projScaleSq) < (cat.minPixelSizeSq * distSq);
        if (subPixel && recordMetric && (BorealiumServices.featureBits & BorealiumServices.BIT_F3_TELEMETRY) != 0) {
            BorealiumMetrics.INSTANCE.particlesCulled.incrementAndGet();
        }
        return subPixel;
    }

    public static TinyEntityCategory classifyBlockEntity(BlockEntity be) {
        return (be == null) ? TinyEntityCategory.EXEMPT : BLOCK_ENTITY_CLASS_CACHE.get(be.getClass());
    }

    /**
     * Fast-path block-entity check that classifies the block entity via O(1) ClassValue BEFORE
     * querying Minecraft's camera FOV or window height (~95% of block entities exit immediately).
     */
    public static boolean shouldCullBlockEntityFast(
            BlockEntity be,
            double camX,
            double camY,
            double camZ) {
        if (be == null) {
            return false;
        }
        TinyEntityCategory cat = BLOCK_ENTITY_CLASS_CACHE.get(be.getClass());
        if (cat == TinyEntityCategory.EXEMPT) {
            return false;
        }
        var pos = be.getBlockPos();
        double dx = (pos.getX() + 0.5) - camX;
        double dy = (pos.getY() + 0.5) - camY;
        double dz = (pos.getZ() + 0.5) - camZ;
        double distSq = dx * dx + dy * dy + dz * dz;
        if (distSq <= cat.safeDistSq) {
            return false;
        }
        ensureInitialized();
        return shouldCullTinyEntityMath(cat, distSq, resolveCameraFov(), resolveScreenHeightPx(), true);
    }

    public static boolean shouldCullBlockEntity(
            BlockEntity be,
            double camX,
            double camY,
            double camZ,
            boolean renderOffScreen,
            boolean hasCrumblingOverlay,
            float fovDeg) {
        if (!isEnabled() || be == null || renderOffScreen || hasCrumblingOverlay) {
            return false;
        }
        ensureInitialized();
        TinyEntityCategory cat = classifyBlockEntity(be);
        if (cat == TinyEntityCategory.EXEMPT) {
            return false;
        }
        var pos = be.getBlockPos();
        double dx = (pos.getX() + 0.5) - camX;
        double dy = (pos.getY() + 0.5) - camY;
        double dz = (pos.getZ() + 0.5) - camZ;
        double distSq = dx * dx + dy * dy + dz * dz;
        return shouldCullTinyEntityMath(cat, distSq, fovDeg, resolveScreenHeightPx(), true);
    }

    public static boolean shouldCullItemFrame(
            ItemFrame frame,
            double camX,
            double camY,
            double camZ,
            float fovDeg) {
        if (!isEnabled() || frame == null || frame.hasCustomName()) {
            return false;
        }
        ensureInitialized();
        TinyEntityCategory cat = frame.hasFramedMap()
                ? TinyEntityCategory.MAP_ITEM_FRAME
                : TinyEntityCategory.ITEM_FRAME;
        double dx = frame.getX() - camX;
        double dy = frame.getY() - camY;
        double dz = frame.getZ() - camZ;
        double distSq = dx * dx + dy * dy + dz * dz;
        return shouldCullTinyEntityMath(cat, distSq, fovDeg, resolveScreenHeightPx(), true);
    }

    /**
     * Pure-math tiny block-entity / item-frame cull check (also exercised directly by JUnit tests).
     */
    public static boolean shouldCullTinyEntityMath(
            TinyEntityCategory cat,
            double distSq,
            float fovDeg,
            int screenHeightPx,
            boolean recordMetric) {
        if (cat == TinyEntityCategory.EXEMPT || distSq <= cat.safeDistSq) {
            return false;
        }

        boolean zoomed = fovDeg < ZOOM_FOV_THRESHOLD;
        // When EntityCulling is loaded, it handles occluded behind-wall checks; we still apply pure
        // open-air distance/sub-pixel LOD culling which EntityCulling does not perform.
        if (!zoomed && distSq >= cat.maxDistSq) {
            if (recordMetric && (BorealiumServices.featureBits & BorealiumServices.BIT_F3_TELEMETRY) != 0) {
                BorealiumMetrics.INSTANCE.entitiesCulled.incrementAndGet();
            }
            return true;
        }

        double projScaleSq = projectionScaleSq(fovDeg, screenHeightPx);
        double worldArea = (double) cat.worldExtent * (double) cat.worldExtent;
        boolean subPixel = (worldArea * projScaleSq) < (cat.minPixelSizeSq * distSq);
        if (subPixel && recordMetric && (BorealiumServices.featureBits & BorealiumServices.BIT_F3_TELEMETRY) != 0) {
            BorealiumMetrics.INSTANCE.entitiesCulled.incrementAndGet();
        }
        return subPixel;
    }

    /**
     * Compatibility guard note: when ImmediatelyFast is active, HUD/batching paths are left untouched;
     * distance/angular LOD continues reducing vertex extraction upstream safely.
     */
    public static boolean hasExternalEntityCulling() {
        return isEntityCullingLoaded();
    }

    public static boolean hasImmediatelyFastBatching() {
        return isImmediatelyFastLoaded();
    }
}

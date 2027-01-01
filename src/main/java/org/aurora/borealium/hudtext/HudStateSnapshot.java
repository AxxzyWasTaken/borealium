package org.aurora.borealium.hudtext;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.DebugScreenOverlay;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;

/**
 * Reusable zero-allocation scalar fingerprint of live gameplay HUD state used for
 * 0-frame-latency event-driven invalidation of the offscreen HUD cache.
 */
public final class HudStateSnapshot {
    public int fbWidth;
    public int fbHeight;
    public int guiScale;
    public boolean hudHidden;
    public int selectedSlot;
    public int inventoryTimesChanged;
    public int healthBits;
    public int absorptionBits;
    public int hurtTime;
    public int foodLevel;
    public int armorValue;
    public int airSupply;
    public int experienceLevel;
    public int experienceProgressBits;
    public int activeEffectCount;
    public int attackStrengthBits;
    public int vehicleIdentity;
    public int playerFlags;
    public int frozenTicks;
    public int gameModeOrdinal;
    public int cameraTypeOrdinal;
    public int debugFlags;
    public boolean tabListDown;
    public boolean cameraAnchoredHudActive;
    public int quantizedYaw;
    public int quantizedPitch;
    public long invalidationEpoch;

    public void captureFrom(Minecraft mc, int fbWidth, int fbHeight, int guiScale, long invalidationEpoch) {
        this.fbWidth = fbWidth;
        this.fbHeight = fbHeight;
        this.guiScale = guiScale;
        this.invalidationEpoch = invalidationEpoch;
        this.hudHidden = mc.gui != null && mc.gui.hud != null && mc.gui.hud.isHidden();

        DebugScreenOverlay debug = mc.getDebugOverlay();
        int dbg = 0;
        if (debug != null) {
            if (debug.showDebugScreen()) dbg |= 1;
            if (debug.showFpsCharts()) dbg |= 2;
            if (debug.showNetworkCharts()) dbg |= 4;
            if (debug.showProfilerChart()) dbg |= 8;
        }
        this.debugFlags = dbg;

        LocalPlayer player = mc.player;
        if (player != null) {
            Inventory inv = player.getInventory();
            this.selectedSlot = inv.getSelectedSlot();
            this.inventoryTimesChanged = inv.getTimesChanged();
            this.healthBits = Float.floatToRawIntBits(player.getHealth());
            this.absorptionBits = Float.floatToRawIntBits(player.getAbsorptionAmount());
            this.hurtTime = player.hurtTime;
            this.foodLevel = player.getFoodData().getFoodLevel();
            this.armorValue = player.getArmorValue();
            this.airSupply = player.getAirSupply();
            this.experienceLevel = player.experienceLevel;
            this.experienceProgressBits = Float.floatToRawIntBits(player.experienceProgress);
            this.activeEffectCount = player.getActiveEffectsMap().size();
            this.attackStrengthBits = Float.floatToRawIntBits(player.getAttackStrengthScale(0.0f));
            Entity vehicle = player.getVehicle();
            this.vehicleIdentity = vehicle != null ? System.identityHashCode(vehicle) : 0;
            int flags = 0;
            if (player.isSleeping()) flags |= 1;
            if (player.isScoping()) flags |= 2;
            if (player.isUnderWater()) flags |= 4;
            this.playerFlags = flags;
            this.frozenTicks = player.getTicksFrozen();

            boolean hasWaypoints = player.connection != null
                    && player.connection.getWaypointManager() != null
                    && player.connection.getWaypointManager().hasWaypoints();
            this.cameraAnchoredHudActive = hasWaypoints || (dbg & 1) != 0;
            if (this.cameraAnchoredHudActive) {
                this.quantizedYaw = Math.round(player.getYRot() * 4.0f);
                this.quantizedPitch = Math.round(player.getXRot() * 4.0f);
            } else {
                this.quantizedYaw = 0;
                this.quantizedPitch = 0;
            }
        } else {
            this.selectedSlot = -1;
            this.inventoryTimesChanged = 0;
            this.healthBits = 0;
            this.absorptionBits = 0;
            this.hurtTime = 0;
            this.foodLevel = 0;
            this.armorValue = 0;
            this.airSupply = 0;
            this.experienceLevel = 0;
            this.experienceProgressBits = 0;
            this.activeEffectCount = 0;
            this.attackStrengthBits = 0;
            this.vehicleIdentity = 0;
            this.playerFlags = 0;
            this.frozenTicks = 0;
            this.cameraAnchoredHudActive = false;
            this.quantizedYaw = 0;
            this.quantizedPitch = 0;
        }

        this.gameModeOrdinal = (mc.gameMode != null && mc.gameMode.getPlayerMode() != null)
                ? mc.gameMode.getPlayerMode().ordinal()
                : -1;
        this.cameraTypeOrdinal = (mc.options != null && mc.options.getCameraType() != null)
                ? mc.options.getCameraType().ordinal()
                : -1;
        this.tabListDown = mc.options != null && mc.options.keyPlayerList != null && mc.options.keyPlayerList.isDown();
    }

    public void copyFrom(HudStateSnapshot other) {
        this.fbWidth = other.fbWidth;
        this.fbHeight = other.fbHeight;
        this.guiScale = other.guiScale;
        this.hudHidden = other.hudHidden;
        this.selectedSlot = other.selectedSlot;
        this.inventoryTimesChanged = other.inventoryTimesChanged;
        this.healthBits = other.healthBits;
        this.absorptionBits = other.absorptionBits;
        this.hurtTime = other.hurtTime;
        this.foodLevel = other.foodLevel;
        this.armorValue = other.armorValue;
        this.airSupply = other.airSupply;
        this.experienceLevel = other.experienceLevel;
        this.experienceProgressBits = other.experienceProgressBits;
        this.activeEffectCount = other.activeEffectCount;
        this.attackStrengthBits = other.attackStrengthBits;
        this.vehicleIdentity = other.vehicleIdentity;
        this.playerFlags = other.playerFlags;
        this.frozenTicks = other.frozenTicks;
        this.gameModeOrdinal = other.gameModeOrdinal;
        this.cameraTypeOrdinal = other.cameraTypeOrdinal;
        this.debugFlags = other.debugFlags;
        this.tabListDown = other.tabListDown;
        this.cameraAnchoredHudActive = other.cameraAnchoredHudActive;
        this.quantizedYaw = other.quantizedYaw;
        this.quantizedPitch = other.quantizedPitch;
        this.invalidationEpoch = other.invalidationEpoch;
    }

    public boolean matches(HudStateSnapshot other) {
        return fbWidth == other.fbWidth
                && fbHeight == other.fbHeight
                && guiScale == other.guiScale
                && hudHidden == other.hudHidden
                && selectedSlot == other.selectedSlot
                && inventoryTimesChanged == other.inventoryTimesChanged
                && healthBits == other.healthBits
                && absorptionBits == other.absorptionBits
                && hurtTime == other.hurtTime
                && foodLevel == other.foodLevel
                && armorValue == other.armorValue
                && airSupply == other.airSupply
                && experienceLevel == other.experienceLevel
                && experienceProgressBits == other.experienceProgressBits
                && activeEffectCount == other.activeEffectCount
                && attackStrengthBits == other.attackStrengthBits
                && vehicleIdentity == other.vehicleIdentity
                && playerFlags == other.playerFlags
                && frozenTicks == other.frozenTicks
                && gameModeOrdinal == other.gameModeOrdinal
                && cameraTypeOrdinal == other.cameraTypeOrdinal
                && debugFlags == other.debugFlags
                && tabListDown == other.tabListDown
                && cameraAnchoredHudActive == other.cameraAnchoredHudActive
                && quantizedYaw == other.quantizedYaw
                && quantizedPitch == other.quantizedPitch
                && invalidationEpoch == other.invalidationEpoch;
    }
}

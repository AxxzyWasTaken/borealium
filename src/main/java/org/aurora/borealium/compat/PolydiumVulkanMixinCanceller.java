package org.aurora.borealium.compat;

import com.bawnorton.mixinsquared.api.MixinCanceller;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Optional MixinSquared {@link MixinCanceller} entrypoint registered under {@code "mixinsquared"}
 * in {@code fabric.mod.json}.
 *
 * <p>Fabric only instantiates {@code "mixinsquared"} entrypoints when MixinSquared itself is
 * loaded (bundled via Jar-in-Jar inside Polydium). No other Borealium runtime class references
 * this class directly, preserving zero hard dependency when neither Polydium nor MixinSquared
 * is installed.</p>
 */
public final class PolydiumVulkanMixinCanceller implements MixinCanceller {
    private final Predicate<String> modLoadedProbe;
    private final Function<String, Optional<String>> modVersionProbe;

    public PolydiumVulkanMixinCanceller() {
        this(PolydiumCoexistPolicy::isModLoadedSafe, PolydiumCoexistPolicy::getModVersionSafe);
        PolydiumCoexistPolicy.markCancellerRegistered();
    }

    PolydiumVulkanMixinCanceller(
            Predicate<String> modLoadedProbe,
            Function<String, Optional<String>> modVersionProbe
    ) {
        this.modLoadedProbe = modLoadedProbe != null ? modLoadedProbe : PolydiumCoexistPolicy::isModLoadedSafe;
        this.modVersionProbe = modVersionProbe != null ? modVersionProbe : PolydiumCoexistPolicy::getModVersionSafe;
    }

    @Override
    public boolean shouldCancel(List<String> targetClassNames, String mixinClassName) {
        if (PolydiumCoexistPolicy.shouldCancelMixin(mixinClassName, this.modLoadedProbe, this.modVersionProbe)) {
            PolydiumCoexistPolicy.recordCancelledMixin(mixinClassName);
            return true;
        }
        return false;
    }
}

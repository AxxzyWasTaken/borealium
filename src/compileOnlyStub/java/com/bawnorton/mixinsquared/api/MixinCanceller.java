package com.bawnorton.mixinsquared.api;

import java.util.List;

/**
 * Compile-only API stub for MixinSquared's {@code MixinCanceller} entrypoint interface.
 *
 * <p>This source set is added strictly to {@code compileOnly} / {@code testImplementation}
 * classpaths and is never packaged into Borealium's runtime JAR, ensuring zero hard dependency
 * on MixinSquared when Polydium is absent.</p>
 */
public interface MixinCanceller {
    boolean shouldCancel(List<String> targetClassNames, String mixinClassName);
}

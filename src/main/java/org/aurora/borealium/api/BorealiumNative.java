package org.aurora.borealium.api;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Loads bundled libborealium_native.so (linux-arm64 / linux-x64) cleanly with safe fallback.
 */
public final class BorealiumNative {
    private static volatile boolean attempted = false;
    private static volatile boolean available = false;

    private BorealiumNative() {}

    public static synchronized boolean ensureLoaded() {
        if (attempted) {
            BorealiumMetrics.INSTANCE.setNativeLoaded(available);
            return available;
        }
        attempted = true;
        String arch = System.getProperty("os.arch", "").toLowerCase();
        String dir = (arch.contains("aarch64") || arch.contains("arm64")) ? "linux-arm64" : "linux-x64";
        String resPath = "/natives/" + dir + "/libborealium_native.so";
        try (InputStream in = BorealiumNative.class.getResourceAsStream(resPath)) {
            if (in == null) {
                return false;
            }
            Path tmp = Files.createTempFile("libborealium_native-", ".so");
            tmp.toFile().deleteOnExit();
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            System.load(tmp.toAbsolutePath().toString());
            int abi = nativeAbiVersion();
            available = (abi == 1);
            BorealiumMetrics.INSTANCE.setNativeLoaded(available);
            return available;
        } catch (IOException | UnsatisfiedLinkError e) {
            available = false;
            return false;
        }
    }

    public static boolean isAvailable() {
        return available;
    }

    public static native int nativeAbiVersion();
}

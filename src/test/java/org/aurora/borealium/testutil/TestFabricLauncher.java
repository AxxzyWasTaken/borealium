package org.aurora.borealium.testutil;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.impl.launch.FabricLauncherBase;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.jar.Manifest;

/** Just enough of a Fabric launcher to run the real Mixin transformer on class bytes. */
public final class TestFabricLauncher extends FabricLauncherBase {
    private final ClassLoader classLoader;

    public TestFabricLauncher(ClassLoader classLoader) {
        this.classLoader = classLoader;
        if (FabricLauncherBase.getProperties() == null) {
            FabricLauncherBase.setProperties(new HashMap<>());
        }
    }

    public static void completeBootstrap() {
        if (!FabricLauncherBase.isMixinReady()) {
            FabricLauncherBase.finishMixinBootstrapping();
        }
    }

    @Override
    public void addToClassPath(Path path, String... allowedPrefixes) {}

    @Override
    public void setAllowedPrefixes(Path path, String... prefixes) {}

    @Override
    public void setValidParentClassPath(Collection<Path> paths) {}

    @Override
    public EnvType getEnvironmentType() {
        return EnvType.CLIENT;
    }

    @Override
    public boolean isClassLoaded(String name) {
        return false;
    }

    @Override
    public Class<?> loadIntoTarget(String name) throws ClassNotFoundException {
        return Class.forName(name, false, this.classLoader);
    }

    @Override
    public InputStream getResourceAsStream(String name) {
        return this.classLoader.getResourceAsStream(name);
    }

    @Override
    public ClassLoader getTargetClassLoader() {
        return this.classLoader;
    }

    @Override
    public byte[] getClassByteArray(String name, boolean runTransformers) throws IOException {
        return readClassBytes(this.classLoader, name);
    }

    @Override
    public Manifest getManifest(Path originPath) {
        return null;
    }

    @Override
    public String getEntrypoint() {
        return "client";
    }

    @Override
    public List<Path> getClassPath() {
        return List.of();
    }

    public static byte[] readClassBytes(ClassLoader cl, String className) throws IOException {
        String resource = className.replace('.', '/') + ".class";
        try (InputStream in = cl.getResourceAsStream(resource)) {
            return in != null ? in.readAllBytes() : null;
        }
    }
}

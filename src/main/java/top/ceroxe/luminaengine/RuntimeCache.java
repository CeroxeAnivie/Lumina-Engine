package top.ceroxe.luminaengine;

import java.nio.file.Path;
import java.util.Properties;

/** The native lighting and frame delivery backends must resolve the same runtime bundle. */
public final class RuntimeCache {
    private RuntimeCache() {}

    public static Path root(Properties properties, Path gameDirectory) {
        String shared = properties.getProperty("luminaengine.acceptanceRuntimeCache", "");
        if (Boolean.parseBoolean(properties.getProperty("luminaengine.acceptanceSuite")) && !shared.isBlank()) {
            Path path = Path.of(shared);
            if (!path.isAbsolute()) throw new IllegalArgumentException("Acceptance runtime cache must be an absolute path");
            return path.normalize();
        }
        return gameDirectory.resolve("luminaengine");
    }
}

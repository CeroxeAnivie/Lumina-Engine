package top.ceroxe.luminaengine;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Options;

/** Runs between the initial vanilla load and Minecraft's own first options save, never on reload. */
public final class FirstInstall {
    private FirstInstall() {}

    static Path settingsFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("luminaengine-render.properties");
    }

    static void importLegacySettings(Path settings) throws IOException {
        var legacy = settings.resolveSibling("mcvulkanrt-render.properties");
        if (!Files.notExists(settings) || !Files.isRegularFile(legacy)) return;
        var pending = Files.createTempFile(settings.getParent(), "luminaengine-settings-", ".tmp");
        try {
            Files.copy(legacy, pending, StandardCopyOption.REPLACE_EXISTING);
            // Do not replace a new file created by another launch, or remove the original.
            Files.move(pending, settings);
        } catch (FileAlreadyExistsException alreadyImported) {
            // The current settings take priority.
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    static boolean claim(Path settings, Path options) throws IOException {
        importLegacySettings(settings);
        // Older builds saved the HUD binding even if no mod setting was ever edited.
        if (!Files.notExists(settings)) return false;
        boolean previouslyInstalled = false;
        if (!Files.notExists(options)) {
            try (var lines = Files.lines(options)) {
                previouslyInstalled = lines.anyMatch(line -> line.startsWith("key_key.luminaengine.")
                        || line.startsWith("key_key.mcvulkanrt."));
            }
        }
        Files.createDirectories(settings.getParent());
        try {
            // An empty settings file is a valid, version-independent installation record.
            Files.createFile(settings);
        } catch (FileAlreadyExistsException alreadyInstalled) {
            return false;
        }
        return !previouslyInstalled;
    }

    public static void apply(Options options) {
        try {
            if (!claim(settingsFile(), options.getFile().toPath())) return;
        } catch (IOException | java.io.UncheckedIOException | SecurityException error) {
            LuminaEngineClient.LOG.warn("Cannot determine first installation; keeping existing display settings", error);
            return;
        }
        options.enableVsync().set(false);
        options.framerateLimit().set(Options.UNLIMITED_FRAMERATE_CUTOFF);
        LuminaEngineClient.LOG.info("First installation: VSync off, render FPS uncapped");
    }
}

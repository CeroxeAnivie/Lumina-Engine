package top.ceroxe.luminaengine;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.ceroxe.luminaengine.bridge.LiquidMedia;
import top.ceroxe.luminaengine.bridge.OpticalProfileReload;
import top.ceroxe.luminaengine.bridge.TerrainBridge;
import top.ceroxe.luminaengine.diagnostics.ClientDiagnostics;
import top.ceroxe.luminaengine.lighting.ClientBlockLights;
import top.ceroxe.luminaengine.lighting.ClientDynamicLights;
import top.ceroxe.luminaengine.renderer.TerrainRenderer;

public final class LuminaEngineClient implements ClientModInitializer {
    public static final Logger LOG = LoggerFactory.getLogger("Lumina Engine");
    @Override
    public void onInitializeClient() {
        var settings = FirstInstall.settingsFile();
        try {
            FirstInstall.importLegacySettings(settings);
        } catch (java.io.IOException | SecurityException failure) {
            LOG.warn("Could not import previous render settings: file={}", settings, failure);
        }
        RenderSettings.load(settings);
        RenderSettingsCommand.register();
        var cameraKeys = net.minecraft.client.KeyMapping.Category.register(
                net.minecraft.resources.Identifier.fromNamespaceAndPath("luminaengine", "camera"));
        ViewZoom.register(cameraKeys);
        top.ceroxe.luminaengine.ui.UiTheme.register();
        OpticalProfileReload.register();
        TerrainBridge.install(new TerrainRenderer());
        StatusHud.register(cameraKeys);
        ClientLifecycleEvents.CLIENT_STARTED.register(client -> {
            TerrainBridge.clientStarted();
            LOG.info("Client started: renderDistance={}, liquidMediaEnabled={}",
                    client.options.renderDistance().get(), LiquidMedia.enabled());
        });
        ClientBlockLights.register();
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> TerrainBridge.shutdown());
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(() -> {
            TerrainBridge.reset();
            ClientDynamicLights.reset();
            TerrainBridge.startupWarmup();
        }));
        ClientDiagnostics.register();
        LOG.info("Lumina Engine: native Minecraft controls with colored hardware-RT terrain direct light (Minecraft 26.2)");
    }
}

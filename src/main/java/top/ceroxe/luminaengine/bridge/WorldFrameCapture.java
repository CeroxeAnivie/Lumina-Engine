package top.ceroxe.luminaengine.bridge;

import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.nio.file.Path;
import net.minecraft.client.Minecraft;

/** One render-thread request captures final world and host display stages; ordinary play never reads pixels back. */
public final class WorldFrameCapture {
    private static final boolean PHOTON_ONLY = Boolean.getBoolean("luminaengine.capturePhotonOnly");
    static final boolean WATER = PHOTON_ONLY && Boolean.getBoolean("luminaengine.debugWaterPhotonPath");
    private static final boolean BANK_MOTION = Boolean.getBoolean("luminaengine.waterBankMotion") || Boolean.getBoolean("luminaengine.waterBankWalk");
    private static final int[] REGION = region(System.getProperty("luminaengine.photonRegion", ""), WATER);
    private static Path pending, active, awaitingDisplay;

    private WorldFrameCapture() {}

    private static int[] region(String value, boolean water) {
        if (value.isBlank() && !water) return new int[0];
        int[] r = java.util.Arrays.stream(value.split(",", -1)).map(String::trim).mapToInt(Integer::parseInt).toArray();
        if (r.length != 4 || r[0] < 0 || r[1] < 0 || r[2] < 1 || r[3] < 1 || water && (r[2] > 256 || r[3] > 256))
            throw new IllegalArgumentException("Expected photonRegion=x,y,width,height (water trace maximum 256x256)");
        return r;
    }

    private static int glY(GpuTexture texture) {
        if ((long) REGION[0] + REGION[2] > texture.getWidth(0) || (long) REGION[1] + REGION[3] > texture.getHeight(0))
            throw new IllegalArgumentException("Photon ROI outside capture target");
        return texture.getHeight(0) - REGION[1] - REGION[3];
    }

    public static void request(Path directory) { pending = directory; }
    static void begin() { active = pending; pending = null; awaitingDisplay = null; }
    public static void end() { active = null; }
    static boolean tracesWaterPath() { return WATER && active != null; }
    static boolean requested() { return active != null; }

    public static void display(GpuTextureView color) {
        if (awaitingDisplay == null) return;
        var directory = awaitingDisplay;
        awaitingDisplay = null;
        writeImage(directory, "14-display-input", color.texture());
    }

    static void scene(String stage) {
        if (active == null) return;
        var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        texture(stage, target.getColorTexture());
        if (!stage.equals("13-world-final") || PHOTON_ONLY) return;
        GpuTexture depth = target.getDepthTexture();
        if (depth != null) {
            if (REGION.length == 0) DielectricProbe.writePlane(active, stage + "-depth", depth, true);
            else if (!BANK_MOTION) DielectricProbe.writePlane(active, stage + "-depth", depth, true, REGION[0], glY(depth), REGION[2], REGION[3]);
        }
        if (!BANK_MOTION) awaitingDisplay = active;
    }

    static void texture(String stage, GpuTexture texture) {
        if (active == null || texture == null) return;
        if (!stage.equals("13-world-final")) {
            if (BANK_MOTION || PHOTON_ONLY && (REGION.length == 0 || !WATER)) return;
            if (REGION.length != 0) {
                var camera = TerrainBridge.cameraFrame();
                if (camera == null || texture.getWidth(0) != camera.width || texture.getHeight(0) != camera.height) return;
            }
        }
        writeImage(active, stage, texture);
    }

    private static void writeImage(Path directory, String stage, GpuTexture texture) {
        if (REGION.length == 0) DielectricProbe.writeImage(directory, stage, texture);
        else DielectricProbe.writeImage(directory, stage, texture, REGION[0], glY(texture), REGION[2], REGION[3]);
    }
}

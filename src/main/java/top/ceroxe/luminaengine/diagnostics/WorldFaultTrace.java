package top.ceroxe.luminaengine.diagnostics;

import net.minecraft.client.renderer.fog.FogData;

/** Opt-in breadcrumbs independent of JFR; link setup to the render submission by fog and camera. */
public final class WorldFaultTrace {
    private static final String LEVEL = System.getenv("RTR_WORLD_FAULT_TRACE");
    public static final boolean ENABLED = "1".equals(LEVEL) || "2".equals(LEVEL);
    private static long renderFrame, previousStart;
    private WorldFaultTrace() {}

    public static void beginFrame() {
        long now = System.nanoTime();
        renderFrame++;
        log("frame.begin", "intervalNs=" + (previousStart == 0 ? -1 : now - previousStart));
        previousStart = now;
    }

    public static void log(String phase, String data) {
        if (!ENABLED) return;
        System.err.println("WORLD_FAULT javaNs=" + System.nanoTime() + " thread=" + Thread.currentThread().threadId()
                + " frame=" + renderFrame + " stageFrame=" + StageTiming.frame() + " phase=" + phase + " " + data);
        System.err.flush();
    }

    public static String fog(FogData f) {
        return "fogId=" + System.identityHashCode(f) + " start=" + f.environmentalStart + " end=" + f.environmentalEnd
                + " startBits=0x" + Integer.toHexString(Float.floatToRawIntBits(f.environmentalStart))
                + " endBits=0x" + Integer.toHexString(Float.floatToRawIntBits(f.environmentalEnd))
                + " finite=" + (Float.isFinite(f.environmentalStart) && Float.isFinite(f.environmentalEnd))
                + " near=" + f.renderDistanceStart + " far=" + f.renderDistanceEnd + " sky=" + f.skyEnd + " cloud=" + f.cloudEnd
                + " rgba=" + f.color.x + "," + f.color.y + "," + f.color.z + "," + f.color.w;
    }
}

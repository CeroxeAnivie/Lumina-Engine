package top.ceroxe.luminaengine.manualprofile;

import java.nio.file.Files;
import java.nio.file.Path;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

/** One recording in the real client. A normal launch without a request has no active probes. */
public final class ManualRecording implements PreLaunchEntrypoint {
    public static boolean active;

    @Override public void onPreLaunch() {
        Path request = FabricLoader.getInstance().getGameDir().resolve("luminaengine/manual-profile.request");
        if (!Files.isRegularFile(request)) return;
        try {
            Path output = Path.of(Files.readString(request).strip()).toRealPath();
            Files.move(request, request.resolveSibling("manual-profile.started"));
            System.setProperty("luminaengine.componentTiming", "true");
            System.setProperty("luminaengine.glFrameTimeline", "true");
            System.setProperty("luminaengine.nativeSlowFrames", "true");
            System.setProperty("luminaengine.nativeSlowFrameDirectory", output.resolve("native").toString());
            System.setProperty("luminaengine.nativeSlowFrameMillis", "18");
            System.setProperty("luminaengine.nativeSlowFrameLimit", "4096");
            System.setProperty("luminaengine.nativeSampleStride", "120");
            Recording recording = new Recording(Configuration.getConfiguration("profile"));
            recording.setName("LuminaEngine-Manual");
            recording.setToDisk(true);
            recording.setMaxSize(0);
            recording.setDestination(output.resolve("manual.jfr"));
            recording.setDumpOnExit(true);
            recording.start();
            top.ceroxe.luminaengine.diagnostics.ComponentTiming.nameWindow("manual");
            active = true;
            Files.writeString(output.resolve("game.pid"), Long.toString(ProcessHandle.current().pid()));
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot start manual frame recording at " + request, failure);
        }
    }
}

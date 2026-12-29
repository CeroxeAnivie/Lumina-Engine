package top.ceroxe.luminaengine.bridge;

import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;
import top.ceroxe.luminaengine.diagnostics.ComponentTiming;
import top.ceroxe.luminaengine.diagnostics.StageTiming;

/** One measured DXGI delivery, correlated with the base frame on the monotonic JVM clock. */
@Name("luminaengine.FrameDeliveryTiming")
@StackTrace(false)
final class FrameDeliveryTiming extends Event {
    static final int FIELD_COUNT = 12;
    private static final EventType TYPE = EventType.getEventType(FrameDeliveryTiming.class);

    long cpuStart, deliveryFrame, frame, camera, sequence;
    int modeChange;
    boolean historyReset;
    @Timespan(Timespan.NANOSECONDS) long drainNs, optionsNs, constantsNs, slotNs, inputFenceNs;
    @Timespan(Timespan.NANOSECONDS) long glCopyNs, d3dSubmitNs, presentNs, stateNs;

    static boolean isRecording() {
        return (StageTiming.ENABLED || ComponentTiming.ENABLED && ComponentTiming.windowActive()) && TYPE.isEnabled();
    }

    FrameDeliveryTiming() {
        frame=StageTiming.frame();camera=StageTiming.camera();sequence=StageTiming.sequence();
        cpuStart = System.nanoTime();
        begin();
    }

    void finish(long[] stages) {
        end();
        deliveryFrame = stages[0];
        modeChange = (int) stages[1];
        historyReset = stages[2] != 0;
        drainNs = stages[3];
        optionsNs = stages[4];
        constantsNs = stages[5];
        slotNs = stages[6];
        inputFenceNs = stages[7];
        glCopyNs = stages[8];
        d3dSubmitNs = stages[9];
        presentNs = stages[10];
        stateNs = stages[11];
        commit();
    }
}

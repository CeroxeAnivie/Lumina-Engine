package top.ceroxe.luminaengine.diagnostics;

import java.util.concurrent.atomic.AtomicInteger;
import top.ceroxe.luminaengine.LuminaEngineClient;
import top.ceroxe.rt.renderer.api.LightingFrameLease;

/** Bounded packet-provenance trace for the API readback fixture. */
public final class LightingContractTrace {
    public static final boolean ENABLED=Boolean.getBoolean("luminaengine.debugLightingContract");
    private static final int MAX_RECORDS=128;
    private static final AtomicInteger ACCEPTED=new AtomicInteger(),REJECTED=new AtomicInteger();

    private LightingContractTrace(){ }

    public static void record(String stage,LightingFrameLease.Frame frame,boolean accepted,String reason){
        if(!ENABLED)return;
        // Failures still have their own allowance after a successful warm-up.
        var counter=accepted?ACCEPTED:REJECTED;
        if(counter.get()>=MAX_RECORDS||counter.getAndIncrement()>=MAX_RECORDS)return;
        LuminaEngineClient.LOG.info("LIGHTING_CONTRACT stage={} accepted={} reason={} sequence={} scene={} attributes={} allocationGeneration={} adapter={} grid={}x{} clock={} ready={} done={} encoding={} diffuse={} planes={}",
                stage,accepted,reason,frame.sequence(),Long.toUnsignedString(frame.sceneRevision()),
                Long.toUnsignedString(frame.attributeGeneration()),Long.toUnsignedString(frame.generation()),
                Long.toUnsignedString(frame.adapterLuid()),frame.width(),frame.height(),frame.clock(),
                Long.toUnsignedString(frame.readyValue()),Long.toUnsignedString(frame.completionValue()),
                 frame.encoding(),frame.diffuseOutput(),frame.planes().stream()
                         .map(plane->plane.signal()+":"+plane.format()+":"+plane.allocationBytes()).toList());
    }
}

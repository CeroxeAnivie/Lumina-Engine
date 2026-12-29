package top.ceroxe.luminaengine.diagnostics;

import jdk.jfr.*;
import java.util.concurrent.atomic.AtomicLong;

/** Opt-in detail events. No recording is created here. A stage measures host wall
 * time, not CPU utilisation. GPU results are separate, possibly much later events. */
public final class StageTiming {
    private StageTiming() {}
    public static final boolean ENABLED=Boolean.getBoolean("luminaengine.stageTiming");
    private static final boolean GL_ENABLED=ENABLED&&Boolean.getBoolean("luminaengine.stageGlTiming");
    private static final class Types {
        static final EventType HOST=EventType.getEventType(Host.class);
        static final EventType GPU=EventType.getEventType(Gpu.class);
        static final AtomicLong IDS=new AtomicLong();
    }
    @Name("luminaengine.Stage") @StackTrace(false) @Category("Lumina Engine")
    public static final class Host extends Event {
        public String stage,detail;
        public long id,frame,camera,sequence,startNs,endNs,units,enqueuedNs;
        public boolean gpuRequested;
    }
    @Name("luminaengine.GlStage") @StackTrace(false) @Category("Lumina Engine")
    public static final class Gpu extends Event {
        public String stage,status;
        public long id,frame,camera,sequence,gpuStart,gpuEnd;
        @Timespan(Timespan.NANOSECONDS) public long elapsedNs;
    }
    @Name("luminaengine.StageInterval") @StackTrace(false) @Category("Lumina Engine")
    public static final class Interval extends Event {
        public String window;
        public long frame,camera,sequence,startNs,endNs,group,index;
        public float yaw,pitch;
    }
    private static long group,index;
    public static void interval(String window,long end,long duration,float yaw,float pitch){
        if(!ENABLED)return;
        if(duration<=0){group++;index=0;return;}
        long position=index++;
        if(!recording())return;
        var event=new Interval();event.window=window;event.group=group;event.index=position;
        event.frame=frame;event.camera=camera;event.sequence=sequence;
        event.startNs=end-duration;event.endNs=end;event.yaw=yaw;event.pitch=pitch;event.commit();
    }
    // Only the render thread mutates the display association. Worker stages
    // always receive their identifiers explicitly, never from the latest frame.
    private static long frame,camera,sequence;
    private static volatile Thread renderThread;
    private static Span frameSpan,phase;
    public static void phase(String name){
        if(!ENABLED||frameSpan==null)return;
        if(phase!=null)phase.close();
        phase=name==null?null:render(name);
    }
    public static void beginFrame(){
        if(WorldFaultTrace.ENABLED)WorldFaultTrace.beginFrame();
        if(!ENABLED)return;
        renderThread=Thread.currentThread();frame++;camera=sequence=0;
        frameSpan=render("frame.runTickInclusive");
        phase("mc.preTick");
    }
    public static void endFrame(){
        if(WorldFaultTrace.ENABLED)WorldFaultTrace.log("frame.end","presented="+top.ceroxe.luminaengine.bridge.TerrainBridge.worldPresented());
        if(!ENABLED)return;
        if(frameSpan!=null){
            phase(null);
            frameSpan.event.camera=camera;frameSpan.event.sequence=sequence;
            frameSpan.close();frameSpan=null;
        }
        // A benchmark RETURN hook may follow ours; keep its identifiers until HEAD.
    }
    public static void camera(long value){if(ENABLED){camera=value;sequence=0;}}
    public static void sequence(long value){if(ENABLED)sequence=value;}
    public static long camera(){return camera;}
    public static long frame(){return frame;}
    public static long sequence(){return sequence;}
    public static boolean recording(){return ENABLED&&Types.HOST.isEnabled();}
    public static Span cpu(String stage,long camera,long sequence){
        return recording()?new Span(stage,camera,sequence,false):null;
    }
    public static Span render(String stage){return cpu(stage,camera,sequence);}
    public static Span gl(String stage){return gl(stage,camera,sequence);}
    public static Span gl(String stage,long camera,long sequence){
        return recording()?new Span(stage,camera,sequence,GL_ENABLED&&Types.GPU.isEnabled()):null;
    }
    private static final Steps OFF=new Steps(0,0);
    public static Steps steps(String first,long camera,long sequence){
        if(!recording())return OFF;
        var steps=new Steps(camera,sequence);steps.next(first);return steps;
    }
    /** Consecutive, non-overlapping CPU intervals. Always close on early returns. */
    public static final class Steps implements AutoCloseable {
        private final long camera,sequence;
        private Span active;
        private Steps(long camera,long sequence){this.camera=camera;this.sequence=sequence;}
        public void next(String name){
            if(this==OFF)return;
            if(active!=null)active.close();
            active=cpu(name,camera,sequence);
        }
        public void units(long value){if(active!=null)active.units(value);}
        public void enqueued(long value){if(active!=null)active.event.enqueuedNs=value;}
        public void close(){if(active!=null){active.close();active=null;}}
    }
    public static final class Span implements AutoCloseable {
        private final Host event=new Host();
        private final int query;
        private Span(String stage,long camera,long sequence,boolean gpu){
            event.stage=stage;event.camera=camera;event.sequence=sequence;event.id=Types.IDS.incrementAndGet();
            event.frame=Thread.currentThread()==renderThread?frame:0;
            event.gpuRequested=gpu;event.units=-1;
            query=gpu?GlStageQueries.begin(event):-1;
            event.startNs=System.nanoTime();event.begin();
        }
        public void detail(String detail){event.detail=detail;}
        public void units(long units){event.units=units;}
        public void close(){
            event.end();event.endNs=System.nanoTime();
            if(query>=0)GlStageQueries.end(query);
            event.commit();
        }
    }
    public static void afterFrame(){
        if(GL_ENABLED)GlStageQueries.collect();
    }
    public static void closeGl(){if(GL_ENABLED)GlStageQueries.close();}
}
